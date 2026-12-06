package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.item.DeviceRegistrar;
import dev.autoui.logistics.registry.RegistrarNetwork;
import dev.autoui.logistics.registry.RegistrarNetwork.Source;
import dev.autoui.logistics.registry.RegistrarRegistry.Device;
import dev.autoui.logistics.registry.RegistrarSnapshot;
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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class RegistrarPagingGameTests {
    private static final String KEY = "Registrar final key";
    private static final String REVOKED_KEY = "Registrar rotated key";
    private static final String STALE_EDIT = "Retired view edit";
    private static final int LOST_ROWS = 1104;

    // This negotiated, multi-tick view retains a live controller revision and the same dimension store.
    @GameTest(template = "line_test", batch = "autoui_registrar_session", timeoutTicks = 320)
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
                    fixture.sync();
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
                        helper.assertValueEqual(rows.size(), 1105, "the next complete sync rechecks the unlocked container");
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

    @GameTest(template = "line_test", timeoutTicks = 460)
    public static void relockingAnEarlyEncodedRowRetiresTheWholePublication(GameTestHelper helper) {
        relock(helper, Relock.ENCODING);
    }

    @GameTest(template = "line_test", timeoutTicks = 460)
    public static void relockingAQueuedRowsBarrelBeforeItsPagePreventsDisclosure(GameTestHelper helper) {
        relock(helper, Relock.QUEUED);
    }

    @GameTest(template = "line_test", timeoutTicks = 460)
    public static void anAcceptedViewIsRedactedAfterRelockingEvenWithoutAnotherPoll(GameTestHelper helper) {
        relock(helper, Relock.PUBLISHED);
    }

    @GameTest(template = "line_test", timeoutTicks = 160)
    public static void delayedSyncAndEditCannotRetargetTheHeldWandsNewHost(GameTestHelper helper) {
        var fixture = new PagingFixture(helper, 5, false, false, 0);
        var level = helper.getLevel();
        var nextPos = fixture.anchor.north(2);
        var next = FactoryControllerGameTests.place(level, nextPos, fixture.player);
        var other = fixture.data.findController(next.controllerId());
        fixture.channels(true);
        RegistrarSessions.open(fixture.player);
        helper.onEachTick(new Runnable() {
            private int phase;
            private UUID previous;
            private long redactedAt;

            @Override public void run() {
                if (fixture.closed) return;
                try {
                    if (helper.getTick() >= 145) helper.fail("Delayed wand host test did not settle");
                    var response = fixture.read();
                    switch (phase) {
                        case 0 -> {
                            if (response == null) return;
                            previous = response.view();
                            helper.assertFalse(RegistrarNetwork.NO_VIEW.equals(previous), "A issued the prior view");
                            HostBoundRegistrarGameTests.equip(fixture.player, InteractionHand.OFF_HAND);
                            HostBoundRegistrarGameTests.interact(fixture.player, nextPos, InteractionHand.MAIN_HAND, true);
                            fixture.sync(); // An in-flight request naming A must not bootstrap B.
                            phase++;
                        }
                        case 1 -> {
                            if (response == null) return;
                            helper.assertValueEqual(response.view(), RegistrarNetwork.NO_VIEW, "swapping the held item retires its old view");
                            redactedAt = helper.getTick();
                            phase++;
                        }
                        case 2 -> {
                            helper.assertTrue(response == null, "the delayed A poll did not populate B");
                            if (helper.getTick() - redactedAt < 12) return;
                            RegistrarSessions.request(fixture.player, new RegistrarNetwork.Request(
                                    RegistrarNetwork.Op.SYNC, other.active().id, "", 0, RegistrarNetwork.NO_VIEW,
                                    Source.WAND, other.controllerId, null));
                            phase++;
                        }
                        case 3 -> {
                            if (response == null) return;
                            var authority = RegistrarSnapshot.authority(response.state());
                            helper.assertValueEqual(authority.host(), other.controllerId, "only the fresh B poll can publish B");
                            RegistrarSessions.request(fixture.player, new RegistrarNetwork.Request(
                                    RegistrarNetwork.Op.TAG_CREATE, other.active().id, STALE_EDIT, 0, previous,
                                    Source.WAND, other.controllerId, null));
                            helper.assertFalse(other.registrar.scope(other.active().id).tags().contains(STALE_EDIT),
                                    "readdressing an old view token cannot edit B");
                            fixture.request(RegistrarNetwork.Op.TAG_CREATE, STALE_EDIT, previous);
                            helper.assertFalse(fixture.owner.registrar.scope(fixture.line).tags().contains(STALE_EDIT),
                                    "the old request cannot edit A after its wand was retired");
                            level.removeBlock(nextPos, false);
                            fixture.close();
                            helper.succeed();
                        }
                        default -> throw new IllegalStateException();
                    }
                } catch (RuntimeException failure) {
                    level.removeBlock(nextPos, false);
                    fixture.close();
                    throw failure;
                }
            }
        });
    }

    private enum Relock { ENCODING, QUEUED, PUBLISHED }

    private static void relock(GameTestHelper helper, Relock when) {
        var fixture = new PagingFixture(helper, when.ordinal() + 1, when == Relock.ENCODING, false);
        fixture.equipKey();
        fixture.lockWith(when == Relock.PUBLISHED ? null : REVOKED_KEY);
        fixture.channels(true);
        RegistrarSessions.open(fixture.player);
        helper.onEachTick(new Runnable() {
            private int stage;
            private long maintenance, lockedAt, libraryRevision;
            private UUID oldToken, graphRevision, openIntent;

            @Override public void run() {
                if (fixture.closed) return;
                try {
                    tick(fixture.read());
                    if (!fixture.closed && helper.getTick() >= 440) helper.fail("Registrar did not finish lock recovery");
                } catch (RuntimeException failure) {
                    fixture.close();
                    throw failure;
                }
            }

            private void tick(RegistrarNetwork.Response reply) {
                switch (stage) {
                    case 0 -> {
                        if (reply == null) return;
                        helper.assertTrue(!RegistrarNetwork.NO_VIEW.equals(reply.view()), "baseline must issue a view token");
                        helper.assertValueEqual(rows(reply), LOST_ROWS + (when == Relock.PUBLISHED ? 1 : 0), "baseline row count");
                        helper.assertTrue(reply.open() && reply.openIntent() != null, "baseline is a real registrar open");
                        oldToken = reply.view();
                        openIntent = reply.openIntent();
                        if (when == Relock.PUBLISHED) {
                            lock();
                        } else {
                            // The accepted view did not include this row, so only the in-flight guard can catch its revocation.
                            fixture.lockWith(null);
                            maintenance = fixture.maintenance();
                            fixture.sync();
                            stage = 1;
                        }
                    }
                    case 1 -> {
                        helper.assertTrue(reply == null, "the second publication must still be incomplete");
                        var queued = PagedNetwork.queued(fixture.player, PagedWire.Kind.WAND, fixture.line,
                                fixture.owner.active().graphRevision);
                        if (when == Relock.ENCODING) {
                            // One unit starts the writer; the first device is the row in question.
                            if (fixture.maintenance() < maintenance + 2) return;
                            helper.assertTrue(!queued && fixture.rawPages.isEmpty(), "the first row is encoded before enqueue");
                        } else {
                            if (!(queued && fixture.rawPages.stream().anyMatch(page -> page.index() == 0 && page.total() > 2))) return;
                            helper.assertTrue(!fixture.disclosedInLastRead(), "only the safe prefix has been sent");
                            fixture.traffic(false);
                        }
                        lock();
                    }
                    case 2 -> {
                        if (when == Relock.QUEUED && helper.getTick() - lockedAt == 4) fixture.traffic(true);
                        helper.assertTrue(!fixture.disclosedInLastRead(), "an outbound page disclosed the relocked row or its position");
                        if (reply == null) {
                            if (helper.getTick() - lockedAt > 120) helper.fail("The stale accepted or pending view was not redacted");
                            return;
                        }
                        helper.assertValueEqual(reply.view(), RegistrarNetwork.NO_VIEW, "a stale batch must not complete");
                        helper.assertValueEqual(fixture.owner.active().graphRevision, graphRevision, "relock did not edit the graph");
                        helper.assertValueEqual(fixture.owner.registrar.revision(), libraryRevision, "relock did not edit the library");
                        var heldKey = fixture.player.getMainHandItem().get(DataComponents.CUSTOM_NAME);
                        helper.assertTrue(heldKey != null && heldKey.getString().equals(KEY), "the held key never changed");
                        stage = 3;
                    }
                    case 3 -> {
                        helper.assertTrue(!fixture.disclosedInLastRead(), "a retry disclosed the row while the barrel was still locked");
                        if (reply == null) return;
                        helper.assertTrue(!RegistrarNetwork.NO_VIEW.equals(reply.view()) && !oldToken.equals(reply.view()),
                                "the redacted batch was replaced with a fresh view token");
                        helper.assertValueEqual(rows(reply), LOST_ROWS, "the retry must complete with every still-visible row");
                        helper.assertValueEqual(reply.openIntent(), openIntent, "rebuilding kept the original open intent");
                        fixture.request(RegistrarNetwork.Op.TAG_CREATE, STALE_EDIT, oldToken);
                        helper.assertTrue(!fixture.owner.registrar.scope(fixture.line).tags().contains(STALE_EDIT),
                                "the retired token must not authorize even an unrelated edit");
                        fixture.lockWith(null);
                        stage = 4;
                    }
                    case 4 -> {
                        if (helper.getTick() % 10 == 0) fixture.sync();
                        if (reply == null || rows(reply) != LOST_ROWS + 1) return;
                        helper.assertTrue(!reply.view().equals(oldToken), "the recovered view has a fresh edit token");
                        fixture.close();
                        helper.succeed();
                    }
                    default -> throw new IllegalStateException("Unexpected relock test stage");
                }
            }

            private void lock() {
                fixture.lockWith(REVOKED_KEY);
                graphRevision = fixture.owner.active().graphRevision;
                libraryRevision = fixture.owner.registrar.revision();
                lockedAt = helper.getTick();
                stage = 2;
            }
        });
    }

    private static int rows(RegistrarNetwork.Response reply) {
        return reply.state().getList("devices", Tag.TAG_COMPOUND).size();
    }

    private static final class PagingFixture implements AutoCloseable {
        final GameTestHelper helper;
        final ServerPlayer player;
        final EmbeddedChannel channel;
        final PagedWire.Inbox inbox = new PagedWire.Inbox();
        final BlockPos anchor;
        final ChunkPos chunk;
        final LiveLineData data;
        final LiveLineData.PlayerLines owner;
        final String line;
        final Device last;
        final ArrayList<PagedWire.Page> rawPages = new ArrayList<>();
        boolean unlocked, sawUpgrade, closed;
        String feedback = "";
        int polls;

        PagingFixture(GameTestHelper helper) {
            this(helper, 0, false, true);
        }

        PagingFixture(GameTestHelper helper, int lane, boolean targetFirst, boolean sharedPosition) {
            this(helper, lane, targetFirst, sharedPosition, LOST_ROWS);
        }

        PagingFixture(GameTestHelper helper, int lane, boolean targetFirst, boolean sharedPosition, int lostRows) {
            this.helper = helper;
            anchor = new BlockPos(2_112_055 + 32 * lane, 110, 2_112_055);
            chunk = new ChunkPos(anchor);
            var level = helper.getLevel();
            player = helper.makeMockServerPlayerInLevel();
            channel = (EmbeddedChannel) player.connection.getConnection().channel();
            player.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(DeviceRegistrar.ITEM.get()));
            level.setChunkForced(chunk.x, chunk.z, true);
            level.getChunk(anchor);
            var controller = FactoryController.BLOCK.get();
            level.setBlockAndUpdate(anchor, controller.defaultBlockState());
            controller.setPlacedBy(level, anchor, controller.defaultBlockState(), player, new ItemStack(controller));
            HostBoundRegistrarGameTests.interact(player, anchor, InteractionHand.MAIN_HAND, true);
            data = LiveLineData.get(level);
            var binding = DeviceRegistrar.binding(player.getOffhandItem());
            helper.assertTrue(binding != null && binding.pos().equals(anchor), "paging fixture uses a real bound wand");
            owner = data.findController(binding.hostId());
            line = owner.active().id;
            var pos = anchor.east();
            level.setBlockAndUpdate(pos, Blocks.BARREL.defaultBlockState());
            var barrel = ResourceLocation.withDefaultNamespace("barrel");
            last = new Device(UUID.randomUUID(), line, pos, Direction.NORTH, barrel, false, Map.of());
            lockWith(KEY);
            if (targetFirst) owner.registrar.put(last);
            for (int i = 0; i < lostRows; i++) {
                owner.registrar.put(new Device(UUID.randomUUID(), line, sharedPosition ? pos : anchor.west(),
                        Direction.NORTH, barrel, true, Map.of()));
            }
            if (!targetFirst) owner.registrar.put(last);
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

        void traffic(boolean writable) {
            channel.unsafe().outboundBuffer().setUserDefinedWritability(1, writable);
        }

        RegistrarNetwork.Response read() {
            rawPages.clear();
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
                        case PagedWire.Page page when page.kind() == PagedWire.Kind.WAND -> {
                            rawPages.add(page);
                            yield inbox.accept(page, helper.getTick());
                        }
                        case PagedWire.Control control when control.page().kind() == PagedWire.Kind.WAND ->
                                inbox.acceptControl(control, helper.getTick()) == PagedWire.Inbox.ControlAcceptance.ACCEPT
                                        ? List.of(control.page()) : null;
                        default -> null;
                    };
                    if (pages != null) {
                        result = RegistrarNetwork.decodePages(pages, player.registryAccess());
                    }
                } finally {
                    ReferenceCountUtil.release(packet);
                }
            }
            return result;
        }

        boolean disclosedInLastRead() {
            boolean[] found = {false};
            for (var page : rawPages) {
                PagedWire.readRecords(List.of(page), player.registryAccess(), buf -> {
                    int kind = buf.readUnsignedByte();
                    if (kind == 0) {
                        buf.readBoolean();
                        buf.readUUID();
                        if (buf.readBoolean()) buf.readUUID();
                    }
                    var row = buf.readNbt();
                    if (kind == 2 && (row.getString("id").equals(last.id().toString())
                            || row.getLong("pos") == last.pos().asLong())) found[0] = true;
                });
            }
            return found[0];
        }

        long maintenance() {
            // Host-selection work is billed to the same owner but cannot have encoded this row.
            var context = GraphWorkQueue.context(helper.getLevel(), owner.ownerId, owner.controllerId, line);
            return FactoryScheduler.workBudget(helper.getLevel().getServer()).snapshot(context)
                    .total().maintenance().units();
        }

        void sync() {
            request(RegistrarNetwork.Op.SYNC, "", RegistrarNetwork.NO_VIEW);
        }

        void request(RegistrarNetwork.Op op, String value, UUID view) {
            RegistrarSessions.request(player, new RegistrarNetwork.Request(op, line, value, 0, view,
                    Source.WAND, owner.controllerId, null));
        }

        void equipKey() {
            var key = new ItemStack(Items.STICK);
            key.set(DataComponents.CUSTOM_NAME, Component.literal(KEY));
            player.setItemInHand(InteractionHand.MAIN_HAND, key);
        }

        void lockWith(String key) {
            ((BarrelBlockEntity) helper.getLevel().getBlockEntity(last.pos())).lockKey = key == null ? LockCode.NO_LOCK : new LockCode(key);
        }

        void unlock() {
            equipKey();
            lockWith(null);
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
        }
    }
}
