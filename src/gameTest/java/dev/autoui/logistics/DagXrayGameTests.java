package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.LockCode;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.energy.EnergyStorage;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.HashMap;
import java.util.Map;

import static dev.autoui.logistics.DagNetwork.Op.*;
import static dev.autoui.logistics.EdgeDiagnostic.State.*;
import static dev.autoui.logistics.FactoryControllerGameTests.add;
import static dev.autoui.logistics.FactoryControllerGameTests.connect;
import static dev.autoui.logistics.FactoryControllerGameTests.edit;
import static net.minecraft.core.Direction.NORTH;
import static net.minecraft.core.Direction.SOUTH;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
@EventBusSubscriber(modid = AutoUi.ID)
public final class DagXrayGameTests {
    private static final Map<BlockPos, EnergyStorage> RECEIVERS = new HashMap<>();

    @SubscribeEvent
    public static void energyCapability(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.EnergyStorage.BLOCK,
                (level, pos, state, entity, face) -> face == NORTH ? RECEIVERS.get(pos) : null, Blocks.COPPER_BLOCK);
    }

    @GameTest(template = "line_test", timeoutTicks = 140)
    public static void mixedMediaCountsRealDeliveriesAndAnIdleStoppedLineAgesOut(GameTestHelper helper) {
        var f = new FactoryControllerGameTests.Fixture(helper);
        try {
            var line = f.configure();
            f.start(line);
            helper.assertTrue(view(f, line).xray().isEmpty(), "running with no attempts does not claim a measured zero");
            turn(f, line);
            f.assertStock(24, 4096);
            helper.assertValueEqual(f.to.fluid().getFluidAmount(), 1000, "actual fluid in the receiver");
            var flowing = view(f, line).xray();
            helper.assertValueEqual(flowing.get(0), new EdgeDiagnostic(FLOWING, 8, null), "item sample");
            helper.assertValueEqual(flowing.get(1), new EdgeDiagnostic(FLOWING, 4096, null), "FE sample");
            helper.assertValueEqual(flowing.get(2), new EdgeDiagnostic(FLOWING, 1000, null), "fluid sample");
            LiveLineService.stop(f.data, line);
            var stopped = view(f, line).xray().get(0);
            helper.assertValueEqual(stopped.state(), GATED_OFF, "stop is reflected before the next turn");
            helper.assertValueEqual(stopped.windowUnits(), 8L, "window still describes past deliveries");
            f.start(line);
            var restarted = view(f, line).xray().get(0);
            helper.assertTrue(restarted.state() == null, "restart does not reuse pre-stop evidence as a current state");
            helper.assertValueEqual(restarted.windowUnits(), 8L, "restart does not falsify the measured history");
            LiveLineService.stop(f.data, line);
            helper.runAfterDelay(EdgeDiagnostic.WINDOW_TICKS + 1, () -> {
                try (f) {
                    var expired = view(f, line).xray().get(0);
                    helper.assertValueEqual(expired.state(), GATED_OFF, "still stopped");
                    helper.assertValueEqual(expired.windowUnits(), 0L, "world time expires unrefreshed stock");
                    f.assertStock(24, 4096);
                    helper.succeed();
                }
            });
        } catch (RuntimeException | Error failure) {
            f.close();
            throw failure;
        }
    }

    @GameTest(template = "line_test")
    public static void partialReceiveAndFullRefundOnlyCountCommittedEnergy(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var line = f.owned.active();
            var target = f.anchor.above(2);
            int[] receives = {0};
            var receiver = new EnergyStorage(20_000) {
                @Override public int receiveEnergy(int maxReceive, boolean simulate) {
                    receives[0]++;
                    return super.receiveEnergy(simulate ? maxReceive : Math.min(maxReceive, 20 - getEnergyStored()), simulate);
                }
            };
            RECEIVERS.put(target, receiver);
            f.level.setBlockAndUpdate(target, Blocks.COPPER_BLOCK.defaultBlockState());
            try {
                helper.assertValueEqual(add(f.owner, line, f.source, NORTH, MediaType.ENERGY), "ok", "FE source");
                helper.assertValueEqual(add(f.owner, line, target, NORTH, MediaType.ENERGY), "ok", "FE receiver");
                helper.assertValueEqual(connect(f.owner, line, 0, 1, MediaType.ENERGY, NORTH, NORTH).diagnostic(), "ok", "FE edge");
                f.start(line);
                turn(f, line);
                helper.assertValueEqual(view(f, line).xray().get(0).windowUnits(), 20L, "the first 4076-unit refund is not delivery");
                turn(f, line);
                int calls = receives[0];
                var after = view(f, line).xray().get(0);
                helper.assertValueEqual(after.state(), BACKPRESSURED, "a full refund delivers nothing");
                helper.assertValueEqual(after.windowUnits(), 20L, "same tick, no second delivery");
                helper.assertValueEqual(receiver.getEnergyStored(), 20, "matches receiver stock");
                helper.assertValueEqual(f.from.energy().getEnergyStored(), 17_980, "conserved through both refunds");
                helper.assertValueEqual(receives[0], calls, "snapshot does not simulate or commit another transfer");
                helper.succeed();
            } finally {
                RECEIVERS.remove(target);
                f.level.removeBlock(target, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void fullThresholdGatedEmptyAndDeniedBranchesStayDistinct(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var line = f.owned.active();
            var branch = f.anchor.above(2);
            var relay = f.anchor.above(4);
            f.level.setBlockAndUpdate(branch, Blocks.BARREL.defaultBlockState());
            f.level.setBlockAndUpdate(relay, StockRelay.BLOCK.get().defaultBlockState());
            try {
                f.bindItems(line, f.source, f.target);
                helper.assertValueEqual(add(f.owner, line, f.source, SOUTH), "ok", "separate branch source face");
                helper.assertValueEqual(add(f.owner, line, branch, NORTH), "ok", "branch receiver");
                helper.assertValueEqual(add(f.owner, line, relay, NORTH), "ok", "relay");
                helper.assertValueEqual(connect(f.owner, line, 0, 2, MediaType.ITEM, SOUTH, NORTH).diagnostic(), "ok", "branch edge");
                helper.assertValueEqual(edit(f.owner, line, BIND_RELAY, 1, 3).diagnostic(), "ok", "gated branch");
                fill(f, f.target);
                f.start(line);
                turn(f, line);
                var loaded = view(f, line).xray();
                helper.assertValueEqual(loaded.get(0).state(), BACKPRESSURED, "full receiver refuses the offered stock");
                helper.assertValueEqual(loaded.get(1).state(), GATED_OFF, "relay gate is not a full receiver");
                helper.assertValueEqual(loaded.get(1).cause().node(), 3, "the unpowered relay is the root of its own branch");

                var threshold = new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.ABSOLUTE, 1);
                var policy = new Request(line.id, SET_POLICY, 0, -1, MediaType.ITEM, -1, -1,
                        EdgeRole.NORMAL, 0, threshold);
                helper.assertValueEqual(LiveLineService.applyGraph(f.owner, policy).diagnostic(), "ok", "set threshold");
                f.start(line);
                turn(f, line);
                var idle = view(f, line).xray().get(0);
                helper.assertValueEqual(idle.state(), THRESHOLD_IDLE, "threshold suppresses the attempt intentionally");
                helper.assertValueEqual(idle.windowUnits(), 0L, "refusal and gating deliver nothing");

                container(f, f.source).clearContent();
                for (int i = 0; i < 8; i++) turn(f, line);
                var empty = view(f, line).xray().get(0);
                helper.assertValueEqual(empty.state(), STARVED, "the empty source was scanned");
                helper.assertValueEqual(empty.cause().node(), 0, "trace starts at the source");

                container(f, f.source).lockKey = new LockCode("xray_test_key");
                turn(f, line);
                var fault = view(f, line).xray().get(0);
                helper.assertValueEqual(fault.state(), FAULTED, "denied access is not a stock shortage");
                helper.assertValueEqual(fault.cause().node(), 0, "the actually failing source is located");
            } finally {
                f.level.removeBlock(branch, false);
                f.level.removeBlock(relay, false);
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void peerRootDisappearsOnPermissionChangeWithoutAnotherTransfer(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var buffer = f.anchor.east();
            f.level.setBlockAndUpdate(buffer, Blocks.BARREL.defaultBlockState());
            try {
                var upstream = f.owned.active();
                f.bindItems(upstream, f.source, buffer);
                helper.assertValueEqual(edit(f.owner, upstream, TOGGLE_HANDOFF, 1, -1).diagnostic(), "ok", "mark upstream");
                helper.assertTrue(f.owned.create(), "create downstream line");
                var downstream = f.owned.active();
                f.bindItems(downstream, buffer, f.target);
                helper.assertValueEqual(edit(f.owner, downstream, TOGGLE_HANDOFF, 0, -1).diagnostic(), "ok", "mark downstream");
                f.start(upstream);
                f.start(downstream);
                fill(f, buffer);
                fill(f, f.target);
                turn(f, downstream);
                turn(f, upstream);
                LiveLineService.selectLine(f.data, f.owned, upstream.id);

                var visible = view(f, upstream).xray().get(0);
                helper.assertValueEqual(visible.cause().handoff().pos(), f.target, "authorized downstream headroom is the root");
                container(f, f.target).lockKey = new LockCode("xray_peer_key");
                var hidden = view(f, upstream).xray().get(0);
                helper.assertValueEqual(hidden.state(), BACKPRESSURED, "local observation is unchanged");
                helper.assertTrue(hidden.cause().handoff() == null, "no peer coordinates or telemetry after permission is revoked");
                helper.assertValueEqual(hidden.cause().node(), 1, "fall back to the local shared buffer");
                helper.succeed();
            } finally {
                f.level.removeBlock(buffer, false);
            }
        }
    }

    private static void turn(FactoryControllerGameTests.Fixture f, Line line) {
        DagDispatch.run(ControllerAccess.graph(f.owner, f.anchor), f.data, line);
    }

    private static DagNetwork.Reply view(FactoryControllerGameTests.Fixture f, Line line) {
        return LiveLineService.applyGraph(f.owner, new Request(line.id, READ, -1, -1));
    }

    private static BaseContainerBlockEntity container(FactoryControllerGameTests.Fixture f, BlockPos at) {
        return (BaseContainerBlockEntity) f.level.getBlockEntity(at);
    }

    private static void fill(FactoryControllerGameTests.Fixture f, BlockPos at) {
        var box = container(f, at);
        for (int i = 0; i < box.getContainerSize(); i++) box.setItem(i, new ItemStack(Items.COBBLESTONE, 64));
    }
}
