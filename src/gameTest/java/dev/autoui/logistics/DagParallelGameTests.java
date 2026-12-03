package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.dag.ThresholdRule;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.LockCode;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.energy.EnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.templates.FluidTank;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static dev.autoui.logistics.dag.MediaType.*;
import static dev.autoui.logistics.dag.ParallelDispatchMode.ROUND_ROBIN;
import static net.minecraft.core.Direction.NORTH;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class DagParallelGameTests {
    private record Ports(ItemStackHandler items, FluidTank fluid, EnergyStorage energy) {}
    private static final Map<BlockPos, Ports> PORTS = new HashMap<>();

    @SubscribeEvent
    public static void capabilities(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.ItemHandler.BLOCK, (level, pos, state, entity, side) ->
                side == NORTH && PORTS.containsKey(pos) ? PORTS.get(pos).items() : null, Blocks.GOLD_BLOCK);
        event.registerBlock(Capabilities.FluidHandler.BLOCK, (level, pos, state, entity, side) ->
                side == NORTH && PORTS.containsKey(pos) ? PORTS.get(pos).fluid() : null, Blocks.GOLD_BLOCK);
        event.registerBlock(Capabilities.EnergyStorage.BLOCK, (level, pos, state, entity, side) ->
                side == NORTH && PORTS.containsKey(pos) ? PORTS.get(pos).energy() : null, Blocks.GOLD_BLOCK);
    }

    @GameTest(template = "line_test")
    public static void threeBarrelsDistributeAndCollectWithADeletedAndLockedMember(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var primary = f.base.source;
            var a = primary.above(2);
            var b = primary.above(3);
            var c = primary.above(4);
            for (var barrel : List.of(a, b, c)) f.base.level.setBlockAndUpdate(barrel, Blocks.BARREL.defaultBlockState());
            f.box(primary).setItem(0, new ItemStack(Items.IRON_INGOT, 12));
            f.box(f.base.target).lockKey = new LockCode("hold collection");
            f.install(ITEM, List.of(edge(0, 0, 1, ITEM), edge(1, 1, 2, ITEM)),
                    Map.of(0, primary, 1, a, 2, f.base.target), Map.of(1, Map.of(1, b, 2, c)));
            f.start();
            for (int turn = 0; turn < 3; turn++) f.turn();
            for (var barrel : List.of(a, b, c)) {
                helper.assertValueEqual(f.count(barrel), 4, "round robin delivered one half-turn to each real barrel");
            }
            helper.assertValueEqual(f.count(primary), 0, "source paid the three bounded turns");

            f.base.level.removeBlock(primary, false); // Empty input; only the outgoing edge can now start.
            f.box(a).lockKey = new LockCode("disabled member");
            f.box(f.base.target).lockKey = LockCode.NO_LOCK;
            helper.assertTrue(LiveLineService.readiness(f.scope(), f.line).runnable(), "healthy output members can start");
            f.turn();
            helper.assertValueEqual(f.count(b), 0, "locked main did not starve member one");
            f.base.level.removeBlock(b, false); // Empty member; no loose material leaves the fixture.
            f.turn();
            helper.assertValueEqual(f.count(c), 0, "member two still delivers with one locked and one missing");
            helper.assertValueEqual(f.count(f.base.target), 8, "healthy members collected");
            f.turn();
            helper.assertValueEqual(f.line.dag.memberStatus(1, 0), "inaccessible", "locked primary diagnosed");
            helper.assertValueEqual(f.line.dag.memberStatus(1, 1), "missing", "removed member diagnosed");
            helper.assertValueEqual(f.line.dag.memberStatus(1, 2), "healthy", "healthy sibling diagnosed");
            f.box(a).lockKey = LockCode.NO_LOCK;
            f.turn();
            helper.assertValueEqual(f.count(f.base.target), 12, "all original items collected exactly once");
            helper.assertValueEqual(f.count(a) + f.count(c) + f.line.pendingCount(), 0, "no unaccounted items remain");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void heldItemsKeepTheirLogicalEdgeAfterTheSourceDisappears(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var refusesCommit = new ItemStackHandler(1) {
                @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                    return simulate ? super.insertItem(slot, stack, true) : stack;
                }
            };
            var good = new ItemStackHandler(1);
            var first = f.port(2, new Ports(refusesCommit, null, null));
            var second = f.port(3, new Ports(good, null, null));
            f.box(f.base.source).setItem(0, new ItemStack(Items.IRON_INGOT, 4));
            var explicit = new DagGraph.Edge(0, 0, 1, List.of("minecraft:iron_ingot"), true, -1, ITEM, NORTH.ordinal(), NORTH.ordinal());
            f.install(ITEM, List.of(explicit, edge(1, 0, 2, ITEM)),
                    Map.of(0, f.base.source, 1, first, 2, f.base.target), Map.of(1, Map.of(1, second)));
            f.start();
            f.turn();
            helper.assertValueEqual(f.line.pendingCount(), 4, "uncommitted items are held on the explicit edge");
            f.base.level.removeBlock(f.base.source, false);
            helper.assertTrue(LiveLineService.readiness(f.scope(), f.line).runnable(), "escrow needs only its destination");
            f.turn();
            helper.assertValueEqual(good.getStackInSlot(0).getCount(), 4, "sibling target accepted the already owned items");
            helper.assertValueEqual(f.line.pendingCount() + f.count(f.base.target), 0, "escrow neither duplicated nor spilled");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void parallelFluidRespectsExactRoutesAndPerMemberThresholds(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var lava = tank(2000, new FluidStack(Fluids.LAVA, 2000));
            var water = tank(2000, new FluidStack(Fluids.WATER, 2000));
            var full = tank(2000, new FluidStack(Fluids.WATER, 1000));
            var needsTopUp = tank(2000, new FluidStack(Fluids.WATER, 500));
            var s0 = f.port(2, new Ports(null, lava, null));
            var s1 = f.port(3, new Ports(null, water, null));
            var t0 = f.port(4, new Ports(null, full, null));
            var t1 = f.port(5, new Ports(null, needsTopUp, null));
            var rule = new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.PERCENT, 50);
            var edge = new DagGraph.Edge(0, 0, 1, List.of("minecraft:water"), true, -1,
                    FLUID, NORTH.ordinal(), NORTH.ordinal(), EdgeRole.NORMAL, 0, rule);
            f.install(FLUID, List.of(edge), Map.of(0, s0, 1, t0), Map.of(0, Map.of(1, s1), 1, Map.of(1, t1)));
            f.start();
            f.turn();
            helper.assertValueEqual(needsTopUp.getFluidAmount(), 1000, "only the sibling's measured 500 mB deficit fills");
            helper.assertValueEqual(water.getFluidAmount() + full.getFluidAmount() + needsTopUp.getFluidAmount(), 3500,
                    "water is conserved across members");
            helper.assertValueEqual(lava.getFluidAmount(), 2000, "filtered source is not drained");
            f.turn();
            helper.assertValueEqual(f.line.dag.edge(0).state, "threshold_met", "satisfied targets wait without failing");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void powerSkipsThrowingAndEmptySourcesAndFullTargets(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var bad = new EnergyStorage(12000) {
                @Override public int extractEnergy(int amount, boolean simulate) { throw new IllegalStateException("broken capability"); }
            };
            var stock = new EnergyStorage(12000, 12000, 12000, 9000);
            var full = new EnergyStorage(3000, 3000, 3000, 3000);
            var open = new EnergyStorage(12000);
            var s0 = f.port(2, new Ports(null, null, bad));
            var s1 = f.port(3, new Ports(null, null, new EnergyStorage(12000)));
            var s2 = f.port(4, new Ports(null, null, stock));
            var t0 = f.port(5, new Ports(null, null, full));
            var t1 = f.port(6, new Ports(null, null, open));
            f.install(ENERGY, List.of(edge(0, 0, 1, ENERGY)), Map.of(0, s0, 1, t0),
                    Map.of(0, Map.of(1, s1, 2, s2), 1, Map.of(1, t1)));
            f.start();
            f.turn();
            helper.assertValueEqual(f.line.dag.memberStatus(0, 0), "fault", "throwing source is diagnosed separately");
            helper.assertValueEqual(open.getEnergyStored(), 4096, "full target did not starve a healthy receiver");
            helper.assertValueEqual(stock.getEnergyStored() + open.getEnergyStored() + full.getEnergyStored(), 12000,
                    "one line budget conserved across the array");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void anUnrecoverablePowerWriteStopsTheArrayBeforeTryingAnotherReceiver(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var from = new EnergyStorage(12000, 0, 12000, 8000);
            var shortWrite = new EnergyStorage(12000) {
                @Override public int receiveEnergy(int amount, boolean simulate) {
                    return super.receiveEnergy(simulate ? amount : Math.min(100, amount), simulate);
                }
            };
            var healthy = new EnergyStorage(12000);
            var s0 = f.port(2, new Ports(null, null, from));
            var t0 = f.port(3, new Ports(null, null, shortWrite));
            var t1 = f.port(4, new Ports(null, null, healthy));
            f.install(ENERGY, List.of(edge(0, 0, 1, ENERGY)), Map.of(0, s0, 1, t0), Map.of(1, Map.of(1, t1)));
            f.start();
            f.turn();
            f.turn();
            helper.assertFalse(f.line.running || f.line.desiredRunning, "unrecovered loss stops the line");
            helper.assertValueEqual(healthy.getEnergyStored(), 0, "no blind retry on the other receiver");
            helper.assertValueEqual(shortWrite.getEnergyStored(), 100, "only the measured write is credited");
            helper.assertValueEqual(f.line.dag.edge(0).lost, 3996, "unknown units are recorded once");
            helper.assertValueEqual(from.getEnergyStored() + shortWrite.getEnergyStored() + f.line.dag.edge(0).lost, 8000,
                    "extraction is fully accounted for");
            helper.succeed();
        }
    }

    private static FluidTank tank(int capacity, FluidStack stack) {
        var tank = new FluidTank(capacity);
        tank.setFluid(stack);
        return tank;
    }

    private static DagGraph.Edge edge(int id, int from, int to, MediaType type) {
        return new DagGraph.Edge(id, from, to, List.of(), true, -1, type, NORTH.ordinal(), NORTH.ordinal());
    }

    private static final class Fixture implements AutoCloseable {
        final FactoryControllerGameTests.Fixture base;
        final LiveLineData.Line line;

        Fixture(GameTestHelper helper) {
            base = new FactoryControllerGameTests.Fixture(helper);
            line = base.owned.active();
        }

        BlockPos port(int y, Ports ports) {
            var pos = base.anchor.above(y);
            base.level.setBlockAndUpdate(pos, Blocks.GOLD_BLOCK.defaultBlockState());
            PORTS.put(pos, ports);
            return pos;
        }

        void install(MediaType type, List<DagGraph.Edge> edges, Map<Integer, BlockPos> primary,
                     Map<Integer, Map<Integer, BlockPos>> extra) {
            var nodes = primary.keySet().stream().sorted().toList();
            var ports = nodes.stream().map(id -> new DagGraph.Port(id, type, NORTH.ordinal())).toList();
            var policies = new HashMap<Integer, NodePolicy>();
            var devices = new HashMap<Integer, DagLineState.Device>();
            var members = new HashMap<Integer, Map<Integer, DagLineState.Device>>();
            primary.forEach((id, pos) -> devices.put(id, binding(pos)));
            extra.forEach((id, positions) -> {
                policies.put(id, new NodePolicy(false, ROUND_ROBIN, positions.keySet().stream().sorted().toList()));
                var bindings = new HashMap<Integer, DagLineState.Device>();
                positions.forEach((member, pos) -> bindings.put(member, binding(pos)));
                members.put(id, bindings);
            });
            var graph = new DagGraph(nodes, edges, ports, policies, ExecutionProfile.DEFAULT);
            LiveLineService.replaceGraph(base.data, line, new DagLineState(graph, devices, members));
        }

        private DagLineState.Device binding(BlockPos pos) {
            return new DagLineState.Device(pos, BuiltInRegistries.BLOCK.getKey(base.level.getBlockState(pos).getBlock()), NORTH, NORTH);
        }

        BaseContainerBlockEntity box(BlockPos pos) { return (BaseContainerBlockEntity) base.level.getBlockEntity(pos); }
        int count(BlockPos pos) { return box(pos).countItem(Items.IRON_INGOT); }
        ControllerAccess.ProbeScope scope() { return ControllerAccess.graph(base.owner, base.anchor); }
        void start() { base.helper.assertTrue(LiveLineService.start(scope(), base.data, line).runnable(), "line starts"); }
        void turn() { DagDispatch.run(scope(), base.data, line); }

        @Override public void close() {
            for (int y = 2; y <= 6; y++) {
                var above = base.anchor.above(y);
                PORTS.remove(above);
                base.level.removeBlock(above, false);
            }
            for (int y = 2; y <= 4; y++) base.level.removeBlock(base.source.above(y), false);
            base.close();
        }
    }
}
