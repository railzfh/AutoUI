package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.item.DeviceRegistrar;
import dev.autoui.item.FactoryUpgrades;
import dev.autoui.logistics.ControllerUpgradeNetwork.Request;
import dev.autoui.logistics.ControllerUpgradeNetwork.View;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.network.registration.ChannelAttributes;
import net.neoforged.neoforge.network.registration.NetworkChannel;
import net.neoforged.neoforge.network.registration.NetworkPayloadSetup;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static dev.autoui.logistics.ControllerUpgrades.Action.*;
import static dev.autoui.logistics.ControllerUpgrades.Result.*;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class ControllerUpgradePanelGameTests {
    @GameTest(template = "line_test", batch = "autoui_quote_reload")
    public static void priceChangeBetweenClickAndReceiptNeverDebitsTheNewPrice(GameTestHelper helper) {
        var level = helper.getLevel();
        var anchor = helper.absolutePos(new BlockPos(2, 1, 2));
        net.neoforged.neoforge.common.ModConfigSpec.IntValue price = FactoryServerConfig.SPEC.getValues().get("speedCost.level0");
        int original = price.getAsInt();
        try (var owner = new Actor(helper)) {
            var controller = FactoryControllerGameTests.place(level, anchor, owner.player);
            var token = owner.open(anchor).host().token();
            price.set(1);
            FactoryServerConfig.refresh();
            owner.player.getInventory().setItem(0, new ItemStack(FactoryUpgrades.CHIP.get(), 12));
            var quote = owner.send(Request.read(token, UUID.randomUUID())).summary();
            helper.assertValueEqual(quote.speed().cost(), 1, "the player saw a one-chip price");
            price.set(8);
            FactoryServerConfig.refresh();
            resetRateWindow(owner);
            var response = owner.send(new Request(token, UUID.randomUUID(), quote.revision(), quote.quoteRevision(), UPGRADE_SPEED));
            helper.assertValueEqual(response.result(), STALE, "old quote returns a refresh, not a purchase");
            helper.assertValueEqual(response.summary().speed().cost(), 8, "new price displayed before the next click");
            helper.assertValueEqual(owner.player.getInventory().getItem(0).getCount(), 12, "no chips taken");
            helper.assertValueEqual(controller.upgrades().levels().speed(), 0, "no level granted");
            resetRateWindow(owner);
            var current = response.summary();
            var paid = owner.send(new Request(token, UUID.randomUUID(), current.revision(), current.quoteRevision(), UPGRADE_SPEED));
            helper.assertValueEqual(paid.result(), APPLIED, "the new quote can be accepted");
            helper.assertValueEqual(paid.summary().chips(), 4, "paid exactly the new quoted price once");
            helper.succeed();
        } finally {
            price.set(original);
            FactoryServerConfig.refresh();
            level.removeBlock(anchor, false);
        }
    }

    @GameTest(template = "line_test")
    public static void upgradePacketsUsePhysicalHostSessionRevisionAndActorInventory(GameTestHelper helper) {
        var level = helper.getLevel();
        var anchor = helper.absolutePos(new BlockPos(2, 1, 2));
        try (var owner = new Actor(helper); var viewer = new Actor(helper)) {
            var controller = FactoryControllerGameTests.place(level, anchor, owner.player);
            var opened = owner.open(anchor);
            var token = opened.host().token();
            var balance = FactoryBalance.current();
            int cost = balance.speedCost(0);
            owner.player.getInventory().setItem(0, new ItemStack(FactoryUpgrades.CHIP.get(), cost + 1));
            owner.player.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(FactoryUpgrades.CHIP.get(), 5));
            var view = owner.send(Request.read(token, UUID.randomUUID()));
            helper.assertValueEqual(view.role(), ControllerRole.OWNER, "physical console authorizes an owner read");
            helper.assertValueEqual(view.summary().chips(), cost + 1, "only the actor's transaction slots count");
            helper.assertValueEqual(view.summary().speed().effective(), balance.speedTicks(0), "effective server value");
            helper.assertValueEqual(view.summary().speed().next(), balance.speedTicks(1), "next server value");
            helper.assertValueEqual(view.summary().speed().cost(), cost, "next server cost");
            long revision = view.summary().revision();

            ControllerAccess.grant(owner.player, controller.controllerId(), viewer.player.getUUID(), ControllerRole.VIEWER);
            var viewerToken = viewer.open(anchor).host().token();
            var inspection = viewer.send(Request.read(viewerToken, UUID.randomUUID()));
            helper.assertValueEqual(inspection.role(), ControllerRole.VIEWER, "viewer can inspect progression");
            helper.assertValueEqual(inspection.summary().chips(), 0, "viewer cannot see the owner's inventory");
            resetRateWindow(owner);
            var dimension = level.dimension().equals(Level.NETHER) ? Level.OVERWORLD : Level.NETHER;
            var wrong = new HostToken(token.hostId(), token.sessionId(), dimension.location());
            var foreign = owner.send(new Request(wrong, UUID.randomUUID(), revision, view.summary().quoteRevision(), UPGRADE_SPEED));
            helper.assertTrue(foreign.result() == STALE && foreign.summary() == null, "wrong dimension cannot disclose or spend");
            for (var staleToken : new HostToken[] {new HostToken(token.hostId(), UUID.randomUUID(), token.dimension()),
                    new HostToken(UUID.randomUUID(), token.sessionId(), token.dimension())}) {
                resetRateWindow(owner);
                var staleSession = owner.send(new Request(staleToken, UUID.randomUUID(), revision, view.summary().quoteRevision(), UPGRADE_SPEED));
                helper.assertTrue(staleSession.result() == STALE && staleSession.summary() == null,
                        "wrong host or session cannot disclose or spend");
            }
            var denied = viewer.send(new Request(viewerToken, UUID.randomUUID(), revision, view.summary().quoteRevision(), UPGRADE_SPEED));
            helper.assertTrue(denied.result() == DENIED && denied.role() == ControllerRole.VIEWER, "viewer callback rejects writes");
            helper.assertValueEqual(owner.player.getInventory().getItem(0).getCount(), cost + 1, "refused requests spend nothing");

            resetRateWindow(owner);
            var applied = owner.send(new Request(token, UUID.randomUUID(), revision, view.summary().quoteRevision(), UPGRADE_SPEED));
            helper.assertTrue(applied.result() == APPLIED && applied.summary().speed().level() == 1, "owner buys through the real handler");
            helper.assertValueEqual(applied.summary().chips(), 1, "receipt includes the actor's post-transaction chips");
            resetRateWindow(owner);
            var stale = owner.send(new Request(token, UUID.randomUUID(), revision, view.summary().quoteRevision(), UPGRADE_SPEED));
            helper.assertTrue(stale.result() == STALE && stale.summary().revision() == applied.summary().revision(),
                    "an old revision cannot buy again and receives a fresh authorized view");
            helper.assertValueEqual(owner.player.getInventory().getItem(0).getCount(), 1, "stale purchase did not debit again");
            helper.succeed();
        } finally {
            level.removeBlock(anchor, false);
        }
    }

    @GameTest(template = "line_test")
    public static void rangeMutationNotifiesOtherAuthorizedWandHoldersWithoutOpeningTheirConsole(GameTestHelper helper) {
        var level = helper.getLevel();
        var anchor = helper.absolutePos(new BlockPos(2, 1, 2));
        try (var owner = new Actor(helper); var viewer = new Actor(helper); var stranger = new Actor(helper)) {
            var controller = FactoryControllerGameTests.place(level, anchor, owner.player);
            var token = owner.open(anchor).host().token();
            ControllerAccess.grant(owner.player, controller.controllerId(), viewer.player.getUUID(), ControllerRole.VIEWER);
            var host = ControllerAccess.hostAt(level, anchor);
            for (var actor : new Actor[] {owner, viewer, stranger}) {
                var wand = HostBoundRegistrarGameTests.equip(actor.player, InteractionHand.OFF_HAND);
                wand.set(DeviceRegistrar.HOST.get(), host);
            }
            owner.player.getInventory().setItem(0, new ItemStack(FactoryUpgrades.T2.get()));
            var before = owner.send(Request.read(token, UUID.randomUUID()));
            var install = owner.send(new Request(token, UUID.randomUUID(), before.summary().revision(), before.summary().quoteRevision(), INSTALL_T2));
            helper.assertTrue(install.result() == APPLIED, "controller installs its actual card through the callback");
            var ownerNotice = owner.take(WandRangeNetwork.View.class);
            var viewerNotice = viewer.take(WandRangeNetwork.View.class);
            helper.assertTrue(viewerNotice != null && viewerNotice.equals(ownerNotice), "second viewer receives identical physical range");
            helper.assertValueEqual(viewerNotice.radius(), FactoryBalance.current().radius(2), "the receipt uses effective T2 range");
            var redacted = stranger.take(WandRangeNetwork.View.class);
            helper.assertTrue(redacted == null || redacted.radius() == 0, "a copied binding alone cannot disclose a range");
            helper.assertTrue(ControllerSessions.get(viewer.player) == null, "viewer never opened the console");
            helper.assertTrue(viewer.take(PagedWire.Page.class) == null, "range update does not page an unrelated graph");

            resetRateWindow(owner);
            var remove = owner.send(new Request(token, UUID.randomUUID(), install.summary().revision(), install.summary().quoteRevision(), REMOVE_CARD));
            helper.assertTrue(remove.result() == APPLIED, "the same slot can return its card");
            helper.assertValueEqual(viewer.take(WandRangeNetwork.View.class).radius(), FactoryBalance.current().radius(0),
                    "second viewer also sees the empty-slot cube without reopening");
            helper.assertTrue(owner.player.getInventory().getItem(0).is(FactoryUpgrades.T2.get()), "actual card returned to actor");
            helper.succeed();
        } finally {
            level.removeBlock(anchor, false);
        }
    }

    @GameTest(template = "line_test")
    public static void stoppedControllerWithAnEmptyPowerBufferReportsEnabledAndCapacity(GameTestHelper helper) {
        var level = helper.getLevel();
        var anchor = helper.absolutePos(new BlockPos(2, 1, 2));
        boolean original = FactoryServerConfig.POWER_ENABLED.getAsBoolean();
        try (var owner = new Actor(helper)) {
            FactoryServerConfig.POWER_ENABLED.set(true);
            FactoryServerConfig.refresh();
            FactoryControllerGameTests.place(level, anchor, owner.player);
            var token = owner.open(anchor).host().token();
            helper.assertFalse(ControllerAccess.activeGraph(owner.player).line().running, "line is stopped");
            var view = owner.send(Request.read(token, UUID.randomUUID()));
            helper.assertValueEqual(view.summary().power(),
                    new ControllerUpgradeNetwork.Power(true, 0, FactoryBalance.current().capacityFe()),
                    "stopped line does not hide an enabled but empty controller buffer");
            helper.succeed();
        } finally {
            FactoryServerConfig.POWER_ENABLED.set(original);
            FactoryServerConfig.refresh();
            level.removeBlock(anchor, false);
        }
    }

    private static void resetRateWindow(Actor actor) {
        // Assertions share one test tick. Reset only the rate window, not the actor or console session.
        LineRequestLimits.clear(actor.player);
    }

    private static final class Actor implements AutoCloseable {
        final ServerPlayer player;
        final EmbeddedChannel channel;
        final Map<Class<?>, CustomPacketPayload> replies = new HashMap<>();

        Actor(GameTestHelper helper) {
            player = helper.makeMockServerPlayerInLevel();
            var connection = player.connection.getConnection();
            channel = (EmbeddedChannel) connection.channel();
            var negotiated = new HashMap<ResourceLocation, NetworkChannel>();
            for (var type : new CustomPacketPayload.Type<?>[] {
                    LiveLineNetwork.OpenConsolePayload.ID, Request.ID, View.ID, WandRangeNetwork.View.ID
            }) {
                negotiated.put(type.id(), new NetworkChannel(type.id(), LiveLineNetwork.PROTOCOL));
            }
            ChannelAttributes.setPayloadSetup(connection, new NetworkPayloadSetup(Map.of(ConnectionProtocol.PLAY, negotiated)));
        }

        LiveLineNetwork.OpenConsolePayload open(BlockPos pos) {
            player.setPos(pos.getX() + 0.5, pos.getY() + 1.0, pos.getZ() + 0.5);
            var level = player.serverLevel();
            level.getBlockState(pos).useWithoutItem(level, player, new BlockHitResult(Vec3.atCenterOf(pos), Direction.NORTH, pos, false));
            return take(LiveLineNetwork.OpenConsolePayload.class);
        }

        View send(Request request) {
            var packet = new RegistryFriendlyByteBuf(Unpooled.buffer(), player.registryAccess());
            try {
                ServerboundCustomPayloadPacket.STREAM_CODEC.encode(packet, new ServerboundCustomPayloadPacket(request));
                NetworkRegistry.handleModdedPayload(player.connection, ServerboundCustomPayloadPacket.STREAM_CODEC.decode(packet));
            } finally {
                packet.release();
            }
            return take(View.class);
        }

        <T> T take(Class<T> type) {
            channel.flushOutbound();
            for (Object packet; (packet = channel.readOutbound()) != null;) {
                try {
                    if (packet instanceof ClientboundCustomPayloadPacket custom) {
                        var payload = custom.payload();
                        replies.put(payload.getClass(), payload);
                    }
                } finally {
                    ReferenceCountUtil.release(packet);
                }
            }
            return type.cast(replies.remove(type));
        }

        @Override public void close() {
            player.serverLevel().getServer().getPlayerList().remove(player);
            channel.finishAndReleaseAll();
        }
    }
}
