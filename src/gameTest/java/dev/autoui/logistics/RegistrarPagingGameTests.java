package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.item.DeviceRegistrar;
import dev.autoui.logistics.registry.RegistrarNetwork;
import dev.autoui.logistics.registry.RegistrarRegistry.Device;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.Tag;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.LockCode;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.network.registration.ChannelAttributes;
import net.neoforged.neoforge.network.registration.NetworkChannel;
import net.neoforged.neoforge.network.registration.NetworkPayloadSetup;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class RegistrarPagingGameTests {
    @GameTest(template = "line_test", timeoutTicks = 320)
    public static void negotiatedRegistrarCoalescesPollsAndRechecksTheLastDevicesLock(GameTestHelper helper) {
        var fixture = new PagingFixture(helper);
        try {
            fixture.channels(false);
            RegistrarSessions.open(fixture.player);
            var legacy = fixture.read();
            helper.assertTrue(legacy != null && RegistrarNetwork.NO_VIEW.equals(legacy.view()),
                    "the alpha.1 peer receives no partial library or edit token");
            helper.assertTrue(fixture.sawUpgrade, "the legacy client receives explicit upgrade feedback");

            fixture.channels(true);
            RegistrarSessions.open(fixture.player);
        } catch (RuntimeException failure) {
            fixture.close();
            throw failure;
        }
        helper.onEachTick(() -> {
            if (fixture.closed) return;
            try {
                if (helper.getTick() % 10 == 0) {
                    RegistrarSessions.request(fixture.player, new RegistrarNetwork.Request(
                            RegistrarNetwork.Op.SYNC, fixture.line, "", 0, RegistrarNetwork.NO_VIEW));
                    fixture.polls++;
                }
                var reply = fixture.read();
                if (reply != null) {
                    var rows = reply.state().getList("devices", Tag.TAG_COMPOUND);
                    helper.assertTrue(!RegistrarNetwork.NO_VIEW.equals(reply.view()), "the capable client receives an edit token (feedback: "
                            + fixture.feedback + ", controller loaded: " + (FactoryController.loaded(helper.getLevel(), fixture.anchor) != null) + ")");
                    if (!fixture.unlocked) {
                        helper.assertTrue(fixture.polls >= 2, "the bounded projection survived repeated polling without restarting");
                        helper.assertTrue(reply.open() && reply.openIntent() != null, "the delayed publication retained the open intent");
                        helper.assertValueEqual(rows.size(), 1104, "the locked final active row is not disclosed");
                        helper.assertValueEqual(rows.getCompound(1103).getString("status"), "LOST", "tombstones still appear");
                        fixture.unlock();
                    } else {
                        helper.assertValueEqual(rows.size(), 1105, "the next complete sync rechecks the changed key");
                        helper.assertValueEqual(rows.getCompound(1104).getString("id"), fixture.last.id().toString(),
                                "the authorized final row preserves its UUID");
                        helper.assertValueEqual(rows.getCompound(1104).getString("status"), "ACTIVE", "the final row is not a placeholder");
                        fixture.close();
                        helper.succeed();
                    }
                }
                if (!fixture.closed && helper.getTick() >= 300) helper.fail("The registrar projection did not complete both full syncs");
            } catch (RuntimeException failure) {
                fixture.close();
                throw failure;
            }
        });
    }

    private static final class PagingFixture implements AutoCloseable {
        final GameTestHelper helper;
        final ServerPlayer player;
        final EmbeddedChannel channel;
        final PagedWire.Inbox inbox = new PagedWire.Inbox();
        final BlockPos anchor = new BlockPos(2_112_055, 110, 2_112_055);
        final ChunkPos chunk = new ChunkPos(anchor);
        final LiveLineData data;
        final LiveLineData.PlayerLines owner;
        final String line;
        final Device last;
        boolean unlocked, sawUpgrade, closed;
        String feedback = "";
        int polls;

        PagingFixture(GameTestHelper helper) {
            this.helper = helper;
            var level = helper.getLevel();
            player = helper.makeMockServerPlayerInLevel();
            channel = (EmbeddedChannel) player.connection.getConnection().channel();
            player.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(DeviceRegistrar.ITEM.get()));
            level.setChunkForced(chunk.x, chunk.z, true);
            level.getChunk(anchor);
            var controller = FactoryController.BLOCK.get();
            level.setBlockAndUpdate(anchor, controller.defaultBlockState());
            controller.setPlacedBy(level, anchor, controller.defaultBlockState(), player, new ItemStack(controller));
            data = LiveLineData.get(level);
            owner = data.editLines(player.getUUID());
            owner.controllerPos = anchor;
            line = owner.active().id;
            var pos = anchor.east();
            level.setBlockAndUpdate(pos, Blocks.BARREL.defaultBlockState());
            ((BarrelBlockEntity) level.getBlockEntity(pos)).lockKey = new LockCode("Registrar final key");
            var barrel = ResourceLocation.withDefaultNamespace("barrel");
            for (int i = 1; i <= 1104; i++) {
                owner.registrar.put(new Device(UUID.randomUUID(), line, pos, Direction.NORTH, barrel, true, Map.of()));
            }
            last = new Device(UUID.randomUUID(), line, pos, Direction.NORTH, barrel, false, Map.of());
            owner.registrar.put(last);
        }

        void channels(boolean expanded) {
            var channels = new HashMap<ResourceLocation, NetworkChannel>();
            var types = expanded
                    ? List.of(PagedWire.Page.ID, PagedWire.Control.ID, RegistrarNetwork.Request.ID, RegistrarNetwork.ExpandedRequest.ID)
                    : List.of(PagedWire.Page.ID, PagedWire.Control.ID, RegistrarNetwork.Request.ID);
            for (var type : types) channels.put(type.id(), new NetworkChannel(type.id(), LiveLineNetwork.PROTOCOL));
            ChannelAttributes.setPayloadSetup(player.connection.getConnection(),
                    new NetworkPayloadSetup(Map.of(ConnectionProtocol.PLAY, channels)));
        }

        RegistrarNetwork.Response read() {
            channel.flushOutbound();
            RegistrarNetwork.Response result = null;
            for (Object packet; (packet = channel.readOutbound()) != null;) {
                try {
                    if (packet instanceof ClientboundSystemChatPacket chat
                            && chat.content().getContents() instanceof TranslatableContents text
                            && RegistrarNetwork.isFeedback(chat.content())) {
                        feedback = text.getKey();
                        if (feedback.equals("autoui.registrar.feedback.registry_upgrade")) sawUpgrade = true;
                    }
                    if (!(packet instanceof ClientboundCustomPayloadPacket custom)) continue;
                    List<PagedWire.Page> pages = switch (custom.payload()) {
                        case PagedWire.Page page when page.kind() == PagedWire.Kind.REGISTRAR -> inbox.accept(page, helper.getTick());
                        case PagedWire.Control control when control.page().kind() == PagedWire.Kind.REGISTRAR ->
                                inbox.acceptControl(control, helper.getTick()) == PagedWire.Inbox.ControlAcceptance.ACCEPT
                                        ? List.of(control.page()) : null;
                        default -> null;
                    };
                    if (pages != null) {
                        RegistrarNetwork.receive(pages, player.registryAccess());
                        result = RegistrarNetwork.received();
                    }
                } finally {
                    ReferenceCountUtil.release(packet);
                }
            }
            return result;
        }

        void unlock() {
            var key = new ItemStack(Items.STICK);
            key.set(DataComponents.CUSTOM_NAME, Component.literal("Registrar final key"));
            player.setItemInHand(InteractionHand.MAIN_HAND, key);
            unlocked = true;
        }

        @Override public void close() {
            if (closed) return;
            closed = true;
            for (var row : List.copyOf(owner.registrar.devices())) owner.registrar.remove(row.id());
            helper.getLevel().removeBlock(last.pos(), false);
            helper.getLevel().removeBlock(anchor, false);
            helper.getLevel().setChunkForced(chunk.x, chunk.z, false);
            data.setDirty();
            helper.getLevel().getServer().getPlayerList().remove(player);
            channel.finishAndReleaseAll();
            RegistrarNetwork.clear();
        }
    }
}
