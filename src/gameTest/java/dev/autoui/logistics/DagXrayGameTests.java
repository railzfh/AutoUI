package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.DagNetwork.JumpRequest;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.dag.ThresholdRule;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.LockCode;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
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
import java.util.List;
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
            f.assertDelivery(0, 18_000);
            helper.assertValueEqual(f.to.fluid().getFluidAmount(), 4000, "actual fluid in the receiver");
            var flowing = view(f, line).xray();
            helper.assertValueEqual(flowing.get(0), new EdgeDiagnostic(FLOWING, 32, null), "item sample");
            helper.assertValueEqual(flowing.get(1), new EdgeDiagnostic(FLOWING, 18_000, null), "FE sample");
            helper.assertValueEqual(flowing.get(2), new EdgeDiagnostic(FLOWING, 4000, null), "fluid sample");
            LiveLineService.stop(f.data, line);
            var stopped = view(f, line).xray().get(0);
            helper.assertValueEqual(stopped.state(), GATED_OFF, "stop is reflected before the next turn");
            helper.assertValueEqual(stopped.windowUnits(), 32L, "window still describes past deliveries");
            f.start(line);
            var restarted = view(f, line).xray().get(0);
            helper.assertTrue(restarted.state() == null, "restart does not reuse pre-stop evidence as a current state");
            helper.assertValueEqual(restarted.windowUnits(), 32L, "restart does not falsify the measured history");
            LiveLineService.stop(f.data, line);
            helper.runAfterDelay(EdgeDiagnostic.WINDOW_TICKS + 1, () -> {
                try (f) {
                    var expired = view(f, line).xray().get(0);
                    helper.assertValueEqual(expired.state(), GATED_OFF, "still stopped");
                    helper.assertValueEqual(expired.windowUnits(), 0L, "world time expires unrefreshed stock");
                    f.assertDelivery(0, 18_000);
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
                helper.assertValueEqual(view(f, line).xray().get(0).windowUnits(), 20L, "refunded stock is not counted as delivery");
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
                scanBlockedChest(f, line);
                var loaded = view(f, line).xray();
                helper.assertValueEqual(loaded.get(0).state(), BACKPRESSURED, "full receiver refuses the offered stock");
                helper.assertValueEqual(loaded.get(1).state(), GATED_OFF, "relay gate is not a full receiver");
                helper.assertValueEqual(loaded.get(1).cause().node(), 3, "the unpowered relay is the root of its own branch");

                var threshold = new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.ABSOLUTE, 1);
                var policy = new Request(line.id, SET_POLICY, 0, -1, MediaType.ITEM, -1, -1,
                        EdgeRole.NORMAL, 0, threshold);
                helper.assertValueEqual(GraphGameTestEdits.apply(f.owner, policy).diagnostic(), "ok", "set threshold");
                f.start(line);
                turn(f, line);
                var idle = view(f, line).xray().get(0);
                helper.assertValueEqual(idle.state(), THRESHOLD_IDLE, "threshold suppresses the attempt intentionally");
                helper.assertValueEqual(idle.windowUnits(), 0L, "refusal and gating deliver nothing");

                container(f, f.source).clearContent();
                // Immediate/manual dispatch bypasses pacing. Observe real base rounds until two
                // completed inventory sweeps, regardless of the source slot cursor at setup.
                var periodicScope = ControllerAccess.graph(f.owner, f.anchor);
                for (int i = 0; i < 32 && line.dag.backoffMultiplier(0) == 1; i++) {
                    DagDispatch.run(periodicScope, f.data, line, line.dag.backoff.nextTick(line.profile.intervalTicks()));
                }
                var empty = view(f, line).xray().get(0);
                helper.assertValueEqual(empty.state(), STARVED, "the empty source was scanned");
                helper.assertValueEqual(empty.cause().node(), 0, "trace starts at the source");
                helper.assertValueEqual(empty.backoffMultiplier(), 2, "the live snapshot exposes the current idle tier");
                var saved = f.data.save(new CompoundTag(), f.level.registryAccess());
                var restored = LiveLineData.load(saved, f.level.registryAccess()).find(f.hostId, line.id);
                helper.assertValueEqual(restored.dag.backoffMultiplier(0), 1, "the SavedData does not restore a runtime tier");

                container(f, f.source).lockKey = new LockCode("xray_test_key");
                DagDispatch.run(periodicScope, f.data, line, line.dag.backoff.nextTick(line.profile.intervalTicks()));
                helper.assertValueEqual(view(f, line).xray().get(0).state(), STARVED, "a sleeping edge does not probe permission");
                line.dag.resetBackoff();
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
                var downstream = f.createLine();
                f.bindItems(downstream, buffer, f.target);
                helper.assertValueEqual(edit(f.owner, downstream, TOGGLE_HANDOFF, 0, -1).diagnostic(), "ok", "mark downstream");
                f.start(upstream);
                f.start(downstream);
                fill(f, buffer);
                fill(f, f.target);
                scanBlockedChest(f, downstream);
                scanBlockedChest(f, upstream);
                helper.assertTrue(ControllerAccess.selectLine(f.owner, upstream.id), "select upstream line");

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

    @GameTest(template = "line_test")
    public static void anUncertainWriteLocatesTheActualNonPrimaryReceiverAndRechecksVisibility(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var primary = f.anchor.above(3);
            var member = f.anchor.above(4);
            var full = new EnergyStorage(8000, 8000, 8000, 8000);
            var faulty = new EnergyStorage(8000) {
                @Override public int receiveEnergy(int amount, boolean simulate) {
                    if (!simulate) throw new IllegalStateException("Receiver cannot report the chosen write");
                    return super.receiveEnergy(amount, true);
                }
            };
            RECEIVERS.put(primary, full);
            RECEIVERS.put(member, faulty);
            for (var pos : List.of(primary, member)) f.level.setBlockAndUpdate(pos, Blocks.COPPER_BLOCK.defaultBlockState());
            try {
                var upstream = f.owned.active();
                f.bindMedia(upstream, MediaType.ENERGY);
                helper.assertValueEqual(edit(f.owner, upstream, TOGGLE_HANDOFF, 1, -1).diagnostic(), "ok", "producer gateway");
                var downstream = f.createLine();
                helper.assertValueEqual(add(f.owner, downstream, f.target, NORTH, MediaType.ENERGY), "ok", "shared input");
                helper.assertValueEqual(add(f.owner, downstream, primary, NORTH, MediaType.ENERGY), "ok", "primary receiver");
                helper.assertValueEqual(connect(f.owner, downstream, 0, 1, MediaType.ENERGY, NORTH, NORTH)
                        .diagnostic(), "ok", "consumer edge");
                helper.assertValueEqual(edit(f.owner, downstream, TOGGLE_HANDOFF, 0, -1).diagnostic(), "ok", "consumer gateway");
                var dag = downstream.dag;
                var policies = new HashMap<>(dag.graph.policies());
                policies.put(1, new NodePolicy(false, ParallelDispatchMode.ROUND_ROBIN, List.of(7)));
                var graph = new DagGraph(dag.graph.nodes(), dag.graph.edges(), dag.graph.ports(), policies, downstream.profile);
                var device = new DagLineState.Device(member, dag.devices.get(1).block(), NORTH, NORTH);
                LiveLineService.replaceGraph(f.data, downstream, new DagLineState(graph, dag.devices, Map.of(1, Map.of(7, device))));
                f.start(upstream);
                f.start(downstream);
                f.to.energy().receiveEnergy(20_000, false);
                turn(f, downstream);
                helper.assertFalse(downstream.running || downstream.desiredRunning, "uncertain write stops the line");
                helper.assertValueEqual(downstream.dag.edge(0).lost, 8000, "only the receiver's simulated acceptance was charged");
                helper.assertValueEqual(f.to.energy().getEnergyStored(), 12_000, "the uncertain write was not blindly refunded");
                helper.assertValueEqual(downstream.dag.edge(0).moved, 0, "unknown delivery is not counted as throughput");
                var local = view(f, downstream).xray().get(0).cause();
                helper.assertValueEqual(local.node(), 1, "receiver's logical node");
                helper.assertValueEqual(local.member(), 7, "the local locator uses the extra receiver");
                var saved = new CompoundTag();
                DagLineStore.write(saved, downstream.dag, f.level.registryAccess());
                LiveLineService.replaceGraph(f.data, downstream, DagLineStore.read(saved, f.level.registryAccess()));
                helper.assertValueEqual(view(f, downstream).xray().get(0).cause().member(), 7,
                        "saved recovery fault retains its binding without retaining telemetry");

                f.to.energy().receiveEnergy(20_000, false);
                turn(f, upstream);
                helper.assertTrue(ControllerAccess.selectLine(f.owner, upstream.id), "select upstream line");
                var root = view(f, upstream).xray().get(0).cause();
                helper.assertValueEqual(root.handoff().pos(), member, "the actual receiver, not the full primary");
                helper.assertValueEqual(root.member(), 7, "the peer forwards the same member ID");

                var denied = new ServerPlayer(f.level.getServer(), f.level, f.owner.getGameProfile(), ClientInformation.createDefault()) {
                    @Override public boolean mayInteract(Level level, BlockPos pos) {
                        return !member.equals(pos) && super.mayInteract(level, pos);
                    }
                };
                helper.assertTrue(FactoryControllerGameTests.open(denied, f.anchor)
                        && ControllerAccess.selectLine(denied, upstream.id), "restricted connection opens the same host and line");
                var hidden = GraphGameTestEdits.apply(denied, new Request(upstream.id, READ, -1, -1)).xray().get(0).cause();
                helper.assertTrue(hidden.handoff() == null, "the same owner can no longer receive that peer root");
                var jumped = CanvasEditService.jump(denied, new JumpRequest(GraphGameTestEdits.token(denied),
                        java.util.UUID.randomUUID(), upstream.id, 1, downstream.id, 0));
                helper.assertValueEqual(jumped.diagnostic(), "ok", "the independent gateway can still be opened");
                helper.assertValueEqual(jumped.xray().get(0).cause().member(), -1, "revoked access suppresses the location");
                helper.succeed();
            } finally {
                for (var pos : List.of(primary, member)) {
                    RECEIVERS.remove(pos);
                    f.level.removeBlock(pos, false);
                }
            }
        }
    }

    private static void turn(FactoryControllerGameTests.Fixture f, Line line) {
        DagDispatch.run(ControllerAccess.graph(f.owner, f.anchor), f.data, line);
    }

    private static void scanBlockedChest(FactoryControllerGameTests.Fixture f, Line line) {
        for (int probe = 0; probe < 16 && !"blocked".equals(line.dag.edge(0).state); probe++) turn(f, line);
        f.helper.assertValueEqual(line.dag.edge(0).state, "blocked", "completed the bounded chest scan");
    }

    private static DagNetwork.Reply view(FactoryControllerGameTests.Fixture f, Line line) {
        return GraphGameTestEdits.apply(f.owner, new Request(line.id, READ, -1, -1));
    }

    private static BaseContainerBlockEntity container(FactoryControllerGameTests.Fixture f, BlockPos at) {
        return (BaseContainerBlockEntity) f.level.getBlockEntity(at);
    }

    private static void fill(FactoryControllerGameTests.Fixture f, BlockPos at) {
        var box = container(f, at);
        for (int i = 0; i < box.getContainerSize(); i++) box.setItem(i, new ItemStack(Items.COBBLESTONE, 64));
    }
}
