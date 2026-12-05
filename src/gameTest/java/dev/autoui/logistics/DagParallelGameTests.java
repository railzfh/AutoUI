package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.compat.mekanism.ChemicalCapabilities;
import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.chemical.ChemicalStack;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.registry.RegistrarRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.LockCode;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.energy.EnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler.FluidAction;
import net.neoforged.neoforge.fluids.capability.templates.FluidTank;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.autoui.logistics.LiveLineNetwork.BlockingReason.OUT_OF_RANGE;
import static dev.autoui.logistics.dag.MediaType.*;
import static dev.autoui.logistics.dag.ParallelDispatchMode.PRIORITY_FILL;
import static dev.autoui.logistics.dag.ParallelDispatchMode.ROUND_ROBIN;
import static net.minecraft.core.Direction.NORTH;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class DagParallelGameTests {
    private static final ExecutionProfile SMALL_TURN = new ExecutionProfile(32, 48, 8,
            ExecutionProfile.DEFAULT.allowedMedia(), true, true, 8, 8, 1000, 4096, 20, 64, 128);

    private record Ports(IItemHandler items, FluidTank fluid, EnergyStorage energy) {}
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
    public static void retainedWideArrayTransfersViaStableMemberSixtyThree(GameTestHelper helper) {
        try (var f = new Fixture(helper, ExecutionProfile.controller(20, 1, 64, 16))) {
            var source = new ItemStackHandler();
            source.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 7));
            var sink = new ItemStackHandler();
            var center = f.base.anchor.above(2);
            var members = new HashMap<Integer, BlockPos>();
            var target = f.port(center.north(2), new Ports(sink, null, null));
            var primary = f.port(center, new Ports(new ItemStackHandler(), null, null));
            for (int i = 1; i <= 63; i++) {
                var pos = center.above(i / 8).south(1 + i % 8);
                members.put(i, f.port(pos, new Ports(i == 63 ? source : new ItemStackHandler(), null, null)));
            }
            f.install(ITEM, List.of(edge(7, 0, 1, ITEM)), Map.of(0, primary, 1, target),
                    Map.of(0, members), PRIORITY_FILL);
            var dag = f.line.dag;
            var registered = UUID.randomUUID();
            var last = dag.device(0, 63);
            f.base.owned.registrar.put(new RegistrarRegistry.Device(registered, f.line.id, last.pos(),
                    NORTH, last.block(), false, Map.of()));
            var bindings = new HashMap<>(dag.members.get(0));
            bindings.put(63, new DagLineState.Device(last.pos(), last.block(), registered, NORTH, false, false));
            LiveLineService.replaceGraph(f.base.data, f.line, new DagLineState(dag.graph, dag.devices, Map.of(0, bindings)));
            var saved = new CompoundTag();
            DagLineStore.write(saved, f.line.dag, f.base.level.registryAccess());
            f.base.owned.updateProfile(ExecutionProfile.DEFAULT);
            var loaded = DagLineStore.read(saved, f.base.level.registryAccess());
            LiveLineService.replaceGraph(f.base.data, f.line, loaded);
            helper.assertValueEqual(loaded.registeredSlot(registered), new RegistrarGraphEdits.Slot(0, 63), "stable member lookup");
            var snapshot = DagLineView.snapshot(f.base.owner, f.base.owned);
            var blueprint = WorkflowBlueprint.fromSnapshot("Wide array", snapshot);
            helper.assertValueEqual(WorkflowBlueprint.decode(blueprint.toJson()).blueprint().graph()
                    .policy(0).members().getLast(), 63, "portable export retains the last binding");
            f.start();
            f.turn();
            helper.assertValueEqual(sink.getStackInSlot(0).getCount(), 7, "real delivery from member 63 despite a lower enrollment limit");
            helper.assertTrue(source.getStackInSlot(0).isEmpty(), "exact source extraction");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void shrinkPausesRetainedTurnAndDoubleChestEscrowResumesWithinRestoredRange(GameTestHelper helper) {
        var wider = ExecutionProfile.controller(20, 1, 16, 32);
        try (var f = new Fixture(helper, wider)) {
            var inner = f.base.anchor.east(16).above(2);
            var outer = inner.east();
            var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, NORTH);
            f.base.level.setBlockAndUpdate(inner, chest.setValue(ChestBlock.TYPE, ChestType.LEFT));
            f.base.level.setBlockAndUpdate(outer, chest.setValue(ChestBlock.TYPE, ChestType.RIGHT));
            try {
                var edge = edge(7, 0, 1, ITEM);
                var source = f.port(2, new Ports(new ItemStackHandler(), null, null));
                f.install(ITEM, List.of(edge), Map.of(0, source, 1, inner), Map.of());
                f.start();
                var dag = f.line.dag;
                var revision = f.line.graphRevision;
                var before = f.scope();
                dag.edge(7).pending = new ItemStack(Items.IRON_INGOT, 9);
                helper.assertFalse(DagDispatch.resume(before, f.base.data, f.line, 20,
                        WorkBudgetGovernor.Work.UNLIMITED, 0, null), "retains an unfinished turn before the change");
                f.base.owned.updateProfile(ExecutionProfile.DEFAULT);
                helper.assertTrue(dag.turn == null, "retained quota and pair search invalidated");
                DagDispatch.run(before, f.base.data, f.line); // Even an older scope must not grant the old radius.
                var snapshot = DagLineView.snapshot(f.base.owner, f.base.owned);
                helper.assertValueEqual(snapshot.blockingReason(), OUT_OF_RANGE, "explicit range diagnostic");
                helper.assertValueEqual(snapshot.edges().getFirst().state(), "out_of_range", "held edge has an explicit range state");
                helper.assertValueEqual(snapshot.nodes().getLast().members().getFirst().status(), "out_of_range", "paired half blocks its in-range half");
                var graph = ControllerAccess.activeGraph(f.base.owner);
                var control = DagLineView.control(graph, PagedWire.GraphState.PENDING, true);
                helper.assertValueEqual(control.blockingReason(), OUT_OF_RANGE, "compact snapshot reports the same range");
                helper.assertValueEqual(DagLineView.read(f.base.owner, f.line.id).xray().get(7).state(),
                        EdgeDiagnostic.State.OUT_OF_RANGE, "canvas reports a range hold rather than a fault");
                helper.assertValueEqual(dag.pendingCount(), 9, "all escrow survives the shrink");
                helper.assertValueEqual(f.count(inner) + f.count(outer), 0, "no write reaches either half");
                helper.assertTrue(dag.edge(7).fault == null && f.line.running && f.line.dag == dag
                        && revision.equals(f.line.graphRevision), "no graph, history, or permanent fault change");
                f.base.owned.updateProfile(wider);
                helper.assertTrue(DagLineView.snapshot(f.base.owner, f.base.owned).runnable(), "range restored without rebinding");
                f.turn();
                helper.assertValueEqual(f.count(inner) + f.count(outer), 9, "same escrow delivered once");
                helper.assertValueEqual(dag.pendingCount(), 0, "escrow settled");
                helper.succeed();
            } finally {
                f.base.level.removeBlock(inner, false);
                f.base.level.removeBlock(outer, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void profileChangeFromAProviderSettlesOnlyTheAlreadyStartedPacket(GameTestHelper helper) {
        var wider = ExecutionProfile.controller(20, 1, 16, 32);
        try (var f = new Fixture(helper, wider)) {
            var source = new ItemStackHandler(2) {
                @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                    var taken = super.extractItem(slot, amount, simulate);
                    if (!simulate && !taken.isEmpty()) f.base.owned.updateProfile(ExecutionProfile.DEFAULT);
                    return taken;
                }
            };
            source.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 64));
            source.setStackInSlot(1, new ItemStack(Items.IRON_INGOT, 64));
            var sink = new ItemStackHandler(2);
            var input = f.port(2, new Ports(source, null, null));
            var output = f.port(f.base.anchor.east(17).above(2), new Ports(sink, null, null));
            f.install(ITEM, List.of(edge(7, 0, 1, ITEM)), Map.of(0, input, 1, output), Map.of());
            f.start();
            f.turn();
            helper.assertValueEqual(sink.getStackInSlot(0).getCount() + sink.getStackInSlot(1).getCount(), 64,
                    "the admitted packet finished, but the narrowed range did not start a second packet");
            helper.assertValueEqual(source.getStackInSlot(0).getCount() + source.getStackInSlot(1).getCount(), 64,
                    "unstarted stock remains at its source");
            helper.assertValueEqual(f.line.pendingCount(), 0, "settlement left no in-transit stock");
            helper.assertTrue(f.line.running && f.line.dag.edge(7).fault == null && f.scope().controllerRadius() == 16,
                    "the narrower profile is now active with no graph fault");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void upgradedLiveCadenceAndTurnBudgetsApplyAcrossAllMedia(GameTestHelper helper) {
        var profile = ExecutionProfile.controller(4, 2, 16, 16);
        try (var f = new Fixture(helper, profile)) {
            var items = new ItemStackHandler(24);
            for (int slot = 0; slot < items.getSlots(); slot++) items.setStackInSlot(slot, new ItemStack(Items.IRON_INGOT, 64));
            var receiver = new ItemStackHandler(24) {
                @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                    if (stack.getCount() > stack.getMaxStackSize()) throw new AssertionError("oversize item packet");
                    return super.insertItem(slot, stack, simulate);
                }
            };
            var fluid = tank(60_000, new FluidStack(Fluids.WATER, 60_000));
            var outFluid = new FluidTank(60_000);
            var energy = new EnergyStorage(300_000, 300_000, 300_000, 300_000);
            var outEnergy = new EnergyStorage(300_000);
            var input = f.port(2, new Ports(items, fluid, energy));
            var output = f.port(3, new Ports(receiver, outFluid, outEnergy));
            var chemical = new TestChemicalTank(60_000);
            var outChemical = new TestChemicalTank(0);
            var ports = new ArrayList<DagGraph.Port>();
            var edges = new ArrayList<DagGraph.Edge>();
            for (var medium : MediaType.values()) {
                ports.add(new DagGraph.Port(0, medium, 0));
                ports.add(new DagGraph.Port(1, medium, 0));
                edges.add(edge(medium.ordinal(), 0, 1, medium));
            }
            var graph = new DagGraph(List.of(0, 1), edges, ports, profile);
            LiveLineService.replaceGraph(f.base.data, f.line, new DagLineState(graph, Map.of(0, f.binding(input), 1, f.binding(output))));
            ChemicalCapabilities.withBridge((level, pos, side) -> side != NORTH ? null
                    : pos.equals(input) ? chemical : pos.equals(output) ? outChemical : null, () -> {
                f.start();
                var governor = new WorkBudgetGovernor(WorkBudgetGovernor.Limits.DEFAULT, () -> 0);
                var server = f.base.level.getServer();
                FactoryScheduler.runTick(server, 100, governor);
                helper.assertValueEqual(f.line.dag.edge(ITEM.ordinal()).moved, 512, "item budget is applied in legal packets");
                helper.assertValueEqual(outFluid.getFluidAmount(), 16_000, "fluid budget");
                helper.assertValueEqual(outEnergy.getEnergyStored(), 65_536, "energy budget");
                helper.assertValueEqual(outChemical.contents(0).amount(), 16_000L, "chemical budget");
                helper.assertValueEqual(f.line.nextTurn, 104L, "first real dispatch set the upgraded cadence");
                for (int tick = 101; tick <= 103; tick++) FactoryScheduler.runTick(server, tick, governor);
                helper.assertValueEqual(outFluid.getFluidAmount(), 16_000, "no new turn inside the upgraded interval");
                FactoryScheduler.runTick(server, 104, governor);
                helper.assertValueEqual(f.line.nextTurn, 108L, "new turn exactly four ticks later");
                for (int tick = 105; tick < 108 && f.line.dag.turn != null; tick++) {
                    FactoryScheduler.runTick(server, tick, governor);
                }
                helper.assertValueEqual(outEnergy.getEnergyStored(), 131_072, "second energy allowance");
                helper.assertValueEqual(outFluid.getFluidAmount(), 32_000,
                        "second fluid allowance: " + f.line.dag.edge(FLUID.ordinal()).state);
                helper.assertValueEqual(outChemical.contents(0).amount(), 32_000L, "second chemical allowance");
            });
            helper.succeed();
        }
    }

    private static final class TestChemicalTank implements ChemicalPort {
        private static final ResourceLocation MATERIAL = ResourceLocation.parse("test:oxygen");
        private long stock;

        TestChemicalTank(long stock) { this.stock = stock; }
        @Override public int tanks() { return 1; }
        @Override public long capacity(int tank) { return 60_000; }
        @Override public ChemicalStack contents(int tank) {
            return stock == 0 ? ChemicalStack.EMPTY : new ChemicalStack(MATERIAL, stock);
        }
        @Override public ChemicalStack extract(int tank, long amount, boolean simulate) {
            long extracted = Math.min(stock, amount);
            if (!simulate) stock -= extracted;
            return extracted == 0 ? ChemicalStack.EMPTY : new ChemicalStack(MATERIAL, extracted);
        }
        @Override public ChemicalStack insert(int tank, ChemicalStack offer, boolean simulate) {
            long accepted = Math.min(capacity(tank) - stock, offer.amount());
            if (!simulate) stock += accepted;
            return offer.withAmount(offer.amount() - accepted);
        }
    }

    @GameTest(template = "line_test")
    public static void tightPhysicalBudgetResumesTheArrayPairSweep(GameTestHelper helper) {
        try (var f = new Fixture(helper, ExecutionProfile.DEFAULT)) {
            var from = new HashMap<Integer, BlockPos>();
            var to = new HashMap<Integer, BlockPos>();
            var donor = new ItemStackHandler();
            donor.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 7));
            var receiver = new ItemStackHandler();
            var full = new ItemStackHandler();
            full.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 64));
            var primarySource = f.port(2, new Ports(new ItemStackHandler(), null, null));
            var primaryTarget = f.port(12, new Ports(full, null, null));
            for (int member = 1; member <= 6; member++) {
                from.put(member, f.port(2 + member, new Ports(member == 6 ? donor : new ItemStackHandler(), null, null)));
                var output = member == 6 ? receiver : new ItemStackHandler();
                if (member != 6) output.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 64));
                to.put(member, f.port(f.base.anchor.above(12 + member % 4).east(1 + member / 4),
                        new Ports(output, null, null)));
            }
            var edge = edge(71, 0, 1, ITEM);
            f.install(ITEM, List.of(edge), Map.of(0, primarySource, 1, primaryTarget), Map.of(0, from, 1, to), PRIORITY_FILL);
            f.start();
            var governor = new WorkBudgetGovernor(new WorkBudgetGovernor.Limits(11, 0, 2, 0, 0,
                    1, 0, 1, 0, 0, 1, 2, 2, 2), () -> 0);
            var context = new WorkBudgetGovernor.Context(f.base.owner.getUUID(), f.base.level.dimension().location().toString(),
                    f.base.hostId, f.line.id);
            var dag = f.line.dag;
            for (int tick = 1; tick <= 24 && receiver.getStackInSlot(0).isEmpty(); tick++) {
                governor.beginTick(tick);
                try (var work = governor.work(context)) {
                    dag.worldStep.transfer(f.scope(), f.base.data, f.line, 0, edge, dag.edge(edge.id()), 7, null, work);
                }
            }
            helper.assertValueEqual(receiver.getStackInSlot(0).getCount(), 7, "the late pair receives at the original endpoints");
            helper.assertValueEqual(donor.getStackInSlot(0).getCount(), 0, "one exact extraction from the late source");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void partialItemSettlementKeepsTheCommittingMemberForTheRestOfTheTurn(GameTestHelper helper) {
        try (var f = new Fixture(helper, ExecutionProfile.DEFAULT)) {
            var primary = new ItemStackHandler(2);
            primary.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 64));
            primary.setStackInSlot(1, new ItemStack(Items.IRON_INGOT, 64));
            var alternate = new ItemStackHandler();
            alternate.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 64));
            var receiver = new ItemStackHandler(4);
            var input = f.port(2, new Ports(primary, null, null));
            var other = f.port(3, new Ports(alternate, null, null));
            var output = f.port(4, new Ports(receiver, null, null));
            var edge = edge(70, 0, 1, ITEM);
            f.install(ITEM, List.of(edge), Map.of(0, input, 1, output), Map.of(0, Map.of(1, other)), ROUND_ROBIN);
            f.start();
            var governor = new WorkBudgetGovernor(new WorkBudgetGovernor.Limits(
                    256, 0, 2, 0, 64, 100, 0, 100, 0, 100, 10, 4, 4, 4), () -> 0);
            var context = new WorkBudgetGovernor.Context(f.base.owner.getUUID(), f.base.level.dimension().location().toString(),
                    f.base.hostId, f.line.id);
            for (int tick = 1; tick <= 2; tick++) {
                governor.beginTick(tick);
                try (var work = governor.work(context)) {
                    boolean complete = DagDispatch.resume(f.scope(), f.base.data, f.line, tick, work, 64, null);
                    helper.assertValueEqual(complete, tick == 2, "only the exhausted primary finishes the logical turn");
                }
            }
            helper.assertTrue(primary.getStackInSlot(0).isEmpty() && primary.getStackInSlot(1).isEmpty(),
                    "both paid packets came from the originally chosen primary");
            helper.assertValueEqual(alternate.getStackInSlot(0).getCount(), 64, "the other array member is not drained this turn");
            helper.assertValueEqual(receiver.getStackInSlot(0).getCount() + receiver.getStackInSlot(1).getCount(),
                    128, "receiver got both packets exactly once");
            helper.assertValueEqual(f.line.pendingCount(), 0, "not a hidden second copy in escrow");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void fanoutSharesAnEmptySourceSlotBeforeEitherEdgeWrites(GameTestHelper helper) {
        try (var f = new Fixture(helper, ExecutionProfile.DEFAULT)) {
            int[] emptyReads = {0};
            var source = new ItemStackHandler(3) {
                @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                    if (slot == 0 && simulate) emptyReads[0]++;
                    return super.extractItem(slot, amount, simulate);
                }
            };
            source.setStackInSlot(1, new ItemStack(Items.IRON_INGOT, 4));
            source.setStackInSlot(2, new ItemStack(Items.GOLD_INGOT, 4));
            var exact = new ItemStackHandler();
            exact.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 64));
            var fallback = new ItemStackHandler();
            f.install(ITEM, List.of(new DagGraph.Edge(0, 0, 1, List.of("minecraft:iron_ingot"), true, -1, ITEM, 0, 0),
                            edge(1, 0, 2, ITEM)),
                    Map.of(0, f.port(2, new Ports(source, null, null)), 1, f.port(3, new Ports(exact, null, null)),
                            2, f.port(4, new Ports(fallback, null, null))), Map.of());
            f.start();
            emptyReads[0] = 0;
            f.turn();
            helper.assertValueEqual(emptyReads[0], 1, "the sibling reuses the source's empty-slot observation");
            helper.assertValueEqual(source.getStackInSlot(1).getCount(), 4, "the first edge only simulated");
            helper.assertValueEqual(exact.getStackInSlot(0).getCount(), 64, "the exact target stayed full");
            helper.assertTrue(fallback.getStackInSlot(0).is(Items.GOLD_INGOT), "fallback receives only gold");
            helper.assertValueEqual(f.line.pendingCount(), 0, "no escrow is left over");
            source.setStackInSlot(0, new ItemStack(Items.GOLD_INGOT));
            f.turn();
            helper.assertValueEqual(fallback.getStackInSlot(0).getCount(), 5, "next turn reads changed contents");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void smallerSimulationsDoNotHideStockFromAnEdgeWithMoreBudget(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var inventory = new ItemStackHandler() {
                @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                    return amount < 8 ? ItemStack.EMPTY : super.extractItem(slot, amount, simulate);
                }
            };
            inventory.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 8));
            var exact = new ItemStackHandler();
            var fallback = new ItemStackHandler();
            f.install(ITEM, List.of(new DagGraph.Edge(0, 0, 1, List.of("minecraft:gold_ingot"), true, -1, ITEM, 0, 0),
                            edge(1, 0, 2, ITEM)),
                    Map.of(0, f.port(2, new Ports(inventory, null, null)), 1, f.port(3, new Ports(exact, null, null)),
                            2, f.port(4, new Ports(fallback, null, null))), Map.of());
            f.start();
            f.turn();
            helper.assertValueEqual(fallback.getStackInSlot(0).getCount(), 8, "the eight-item probe supersedes the empty four-item probe");
            helper.assertTrue(inventory.getStackInSlot(0).isEmpty(), "the successful probe reached the source");
            helper.assertTrue(exact.getStackInSlot(0).isEmpty(), "the exact route still only owns gold");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void aFluidOverflowReusesTheNormalRoutesSourceSample(GameTestHelper helper) {
        try (var f = new Fixture(helper, ExecutionProfile.DEFAULT)) {
            int[] contentsReads = {0};
            var source = new FluidTank(2000) {
                @Override public FluidStack getFluidInTank(int tank) {
                    contentsReads[0]++;
                    return super.getFluidInTank(tank);
                }
            };
            source.setFluid(new FluidStack(Fluids.WATER, 2000));
            var full = tank(1000, new FluidStack(Fluids.WATER, 1000));
            var overflow = new FluidTank(2000);
            f.install(FLUID, List.of(edge(0, 0, 1, FLUID), new DagGraph.Edge(1, 0, 2, List.of(), true,
                            -1, FLUID, 0, 0, EdgeRole.OVERFLOW, 0, ThresholdRule.NONE)),
                    Map.of(0, f.port(2, new Ports(null, source, null)), 1, f.port(3, new Ports(null, full, null)),
                            2, f.port(4, new Ports(null, overflow, null))), Map.of());
            f.start();
            contentsReads[0] = 0;
            int initial = source.getFluidAmount();
            f.turn();
            helper.assertValueEqual(contentsReads[0], 1, "both edges share one physical tank observation");
            helper.assertTrue(overflow.getFluidAmount() > 0, "overflow delivers when the normal target is full");
            helper.assertValueEqual(source.getFluidAmount() + overflow.getFluidAmount(), initial, "fluid conserved");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void finalPowerProbeCannotStartAfterRevokingTheOperator(GameTestHelper helper) {
        try (var f = new Fixture(helper, ExecutionProfile.DEFAULT)) {
            boolean[] armed = {false};
            var sink = new EnergyStorage(256) {
                @Override public boolean canReceive() {
                    if (armed[0]) f.base.owner.spectator = true;
                    return true;
                }
            };
            f.install(ENERGY, List.of(edge(0, 0, 1, ENERGY)),
                    Map.of(0, f.port(2, new Ports(null, null, new EnergyStorage(256, 256, 256, 256))),
                            1, f.port(3, new Ports(null, null, sink))), Map.of());
            armed[0] = true;
            var denial = LiveLineService.start(f.scope(), f.base.data, f.line);
            helper.assertTrue(f.base.owner.spectator, "actual FE callback changed authority");
            helper.assertTrue(!denial.runnable() && !f.line.running && !f.line.desiredRunning,
                    "revoked authority cannot publish run intent");
            armed[0] = false;
            f.base.owner.spectator = false;
            helper.assertTrue(FactoryControllerGameTests.open(f.base.owner, f.base.anchor), "reopen after the revocation closed the old session");
            f.start();
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void aSharedPowerSourceDoesNotRepeatItsEligibilityCheckForABackup(GameTestHelper helper) {
        try (var f = new Fixture(helper, ExecutionProfile.DEFAULT)) {
            int[] eligibilityReads = {0};
            var source = new EnergyStorage(50000, 50000, 50000, 40000) {
                @Override public boolean canExtract() { eligibilityReads[0]++; return super.canExtract(); }
            };
            var full = new EnergyStorage(1000, 1000, 1000, 1000);
            var backup = new EnergyStorage(50000);
            f.install(ENERGY, List.of(new DagGraph.Edge(0, 0, 1, List.of(), true, -1, ENERGY, 0, 0,
                            EdgeRole.NORMAL, 1, ThresholdRule.NONE), edge(1, 0, 2, ENERGY)),
                    Map.of(0, f.port(2, new Ports(null, null, source)), 1, f.port(3, new Ports(null, null, full)),
                            2, f.port(4, new Ports(null, null, backup))), Map.of());
            f.start();
            eligibilityReads[0] = 0;
            f.turn();
            helper.assertValueEqual(eligibilityReads[0], 3, "one eligibility probe plus one simulate and one execute");
            helper.assertValueEqual(backup.getEnergyStored(), f.line.profile.maxEnergy(), "backup can spend the unused FE budget");
            helper.assertValueEqual(source.getEnergyStored() + backup.getEnergyStored(), 40000, "FE conserved");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void aWriteToAnArrayMemberRefreshesItsAlreadyObservedOutput(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var tank = new FluidTank(1000);
            var fed = tank(1000, new FluidStack(Fluids.WATER, 300));
            var output = new FluidTank(1000);
            f.install(FLUID, List.of(edge(0, 0, 1, FLUID),
                            new DagGraph.Edge(1, 1, 2, List.of(), true, -1, FLUID, 0, 0,
                                    EdgeRole.NORMAL, 1, ThresholdRule.NONE),
                            new DagGraph.Edge(2, 1, 3, List.of(), true, -1, FLUID, 0, 0,
                                    EdgeRole.OVERFLOW, 0, ThresholdRule.NONE)),
                    Map.of(0, f.port(2, new Ports(null, fed, null)),
                            1, f.port(3, new Ports(null, new FluidTank(0), null)),
                            2, f.port(4, new Ports(null, new FluidTank(1000), null)),
                            3, f.port(5, new Ports(null, output, null))),
                    Map.of(1, Map.of(1, f.port(6, new Ports(null, tank, null)))));
            f.start();
            f.turn();
            helper.assertValueEqual(f.line.dag.edge(1).state, "empty", "higher-priority attempt observed the empty array");
            helper.assertValueEqual(output.getFluidAmount(), 300, "overflow can see the same-turn write into member one");
            helper.assertValueEqual(fed.getFluidAmount() + tank.getFluidAmount(), 0, "nothing remains upstream");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void replacingSidedViewsAndATemporaryZeroShapeDoNotStarveLateSlots(GameTestHelper helper) {
        try (var f = new Fixture(helper, ExecutionProfile.DEFAULT)) {
            var inventory = new ItemStackHandler(48);
            var exact = new ItemStackHandler();
            var other = new ItemStackHandler();
            inventory.setStackInSlot(35, new ItemStack(Items.IRON_INGOT, 8));
            var pos = f.port(2, new Ports(view(inventory, 48), null, null));
            f.install(ITEM, List.of(new DagGraph.Edge(0, 0, 1, List.of("minecraft:iron_ingot"), true, -1, ITEM, 0, 0),
                            edge(1, 0, 2, ITEM)),
                    Map.of(0, pos, 1, f.port(3, new Ports(exact, null, null)), 2, f.port(4, new Ports(other, null, null))),
                    Map.of());
            f.start();
            for (int turn = 0; turn < 9 && exact.getStackInSlot(0).getCount() < 8; turn++) {
                PORTS.put(pos, new Ports(view(inventory, turn == 1 ? 0 : 48), null, null));
                f.base.level.invalidateCapabilities(pos);
                f.turn();
            }
            helper.assertValueEqual(exact.getStackInSlot(0).getCount(), 8, "replacement views eventually deliver all eight");
            helper.assertTrue(inventory.getStackInSlot(35).isEmpty(), "restored late slot was reached");
            helper.assertTrue(other.getStackInSlot(0).isEmpty(), "the reserved material never took the other route");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void losingAnOfficialGenerationStopsUsingItForLaterPackets(GameTestHelper helper) {
        try (var f = new Fixture(helper, ExecutionProfile.DEFAULT)) {
            int[] extracts = {0};
            var pos = f.base.anchor.above(2);
            var source = new ItemStackHandler() {
                @Override public int getSlotLimit(int slot) { return 192; }
                @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                    var extracted = super.extractItem(slot, amount, simulate);
                    if (!simulate && ++extracts[0] == 1) {
                        PORTS.put(pos, new Ports(view(this, 1), null, null));
                        f.base.level.invalidateCapabilities(pos);
                    }
                    return extracted;
                }
            };
            source.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 192));
            var receiver = new ItemStackHandler(3);
            f.install(ITEM, List.of(edge(0, 0, 1, ITEM)),
                    Map.of(0, f.port(2, new Ports(source, null, null)), 1, f.port(3, new Ports(receiver, null, null))),
                    Map.of());
            f.start();
            f.turn();
            helper.assertValueEqual(extracts[0], 1, "invalidated sided handle was not called for the next packet");
            helper.assertValueEqual(f.line.dag.edge(0).moved, 64, "the confirmed first packet stays credited");
            f.turn();
            helper.assertTrue(source.getStackInSlot(0).isEmpty(), "a subsequent turn resolves the replacement view");
            helper.assertValueEqual(f.line.dag.edge(0).moved, 128, "the new generation delivered the remainder");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void aLaterSiblingRechecksPermissionEvenWhenTheNativeGenerationStaysLive(GameTestHelper helper) {
        try (var f = new Fixture(helper, ExecutionProfile.DEFAULT)) {
            var chest = f.box(f.base.source);
            chest.setItem(1, new ItemStack(Items.GOLD_INGOT, 4));
            boolean[] locked = {false};
            var refusing = new ItemStackHandler() {
                @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                    if (simulate && !locked[0]) {
                        locked[0] = true;
                        chest.lockKey = new LockCode("closed during sibling simulation");
                    }
                    return stack;
                }
            };
            var output = new ItemStackHandler();
            f.install(ITEM, List.of(new DagGraph.Edge(0, 0, 1, List.of("minecraft:iron_ingot"), true, -1, ITEM, 0, 0),
                            edge(1, 0, 2, ITEM)),
                    Map.of(0, f.base.source, 1, f.port(2, new Ports(refusing, null, null)),
                            2, f.port(3, new Ports(output, null, null))), Map.of());
            f.start();
            f.turn();
            helper.assertTrue(locked[0], "first edge changed the lock without a capability notification");
            helper.assertTrue(output.getStackInSlot(0).isEmpty(), "sibling could not use the previously authorized handle");
            helper.assertValueEqual(chest.getItem(1).getCount(), 4, "denial retained the reserved stock");
            chest.lockKey = LockCode.NO_LOCK;
            f.turn();
            helper.assertValueEqual(output.getStackInSlot(0).getCount(), 4, "reopening restored its route");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void lockingSourceAfterFirstPacketPreservesCreditAndStopsExtraction(GameTestHelper helper) {
        try (var f = new Fixture(helper, ExecutionProfile.DEFAULT)) {
            var chest = f.box(f.base.source);
            chest.clearContent();
            for (int i = 0; i < 3; i++) chest.setItem(i, new ItemStack(Items.IRON_INGOT, 64));
            var receiver = new ItemStackHandler(3) {
                private boolean locked;
                @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                    var remainder = super.insertItem(slot, stack, simulate);
                    if (!locked && !simulate && remainder.getCount() < stack.getCount()) {
                        locked = true;
                        chest.lockKey = new LockCode("locked on first delivery");
                    }
                    return remainder;
                }
            };
            f.install(ITEM, List.of(edge(0, 0, 1, ITEM)),
                    Map.of(0, f.base.source, 1, f.port(2, new Ports(receiver, null, null))), Map.of());
            f.start();
            f.turn();
            helper.assertValueEqual(f.count(f.base.source), 128, "locked source keeps both later packets");
            helper.assertValueEqual(f.line.dag.edge(0).moved, 64, "first confirmed delivery retains credit");
            helper.assertValueEqual(receiver.getStackInSlot(0).getCount(), 64, "receiver got the first packet");
            chest.lockKey = LockCode.NO_LOCK;
            f.turn();
            helper.assertValueEqual(f.count(f.base.source), 0, "next authorized turn recovers");
            helper.assertValueEqual(f.line.dag.edge(0).moved, 128, "only the remaining items moved");
            helper.succeed();
        }
    }

    private static IItemHandler view(ItemStackHandler handler, int slots) {
        return new IItemHandler() {
            @Override public int getSlots() { return slots; }
            @Override public ItemStack getStackInSlot(int slot) { return handler.getStackInSlot(slot); }
            @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                return handler.insertItem(slot, stack, simulate);
            }
            @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                return handler.extractItem(slot, amount, simulate);
            }
            @Override public int getSlotLimit(int slot) { return handler.getSlotLimit(slot); }
            @Override public boolean isItemValid(int slot, ItemStack stack) { return handler.isItemValid(slot, stack); }
        };
    }

    @GameTest(template = "line_test")
    public static void aHighStackSlotMovesFourLegalPacketsInOneDefaultTurn(GameTestHelper helper) {
        try (var f = new Fixture(helper, ExecutionProfile.DEFAULT)) {
            int[] extracts = {0};
            var source = new ItemStackHandler() {
                @Override public int getSlotLimit(int slot) { return 320; }
                @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                    helper.assertTrue(amount <= 64, "source receives a legal extraction request");
                    if (!simulate) extracts[0]++;
                    return super.extractItem(slot, amount, simulate);
                }
            };
            source.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 320));
            var target = new ItemStackHandler(4) {
                @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                    helper.assertTrue(stack.getCount() <= stack.getMaxStackSize(), "target receives a legal stack");
                    return super.insertItem(slot, stack, simulate);
                }
            };
            f.install(ITEM, List.of(edge(0, 0, 1, ITEM)),
                    Map.of(0, f.port(2, new Ports(source, null, null)), 1, f.port(3, new Ports(target, null, null))),
                    Map.of());
            f.start();
            f.turn();
            var transit = f.line.dag.edge(0);
            helper.assertValueEqual(extracts[0], 4, "four executed extracts, not a synthetic 256-stack");
            for (int slot = 0; slot < 4; slot++) {
                helper.assertValueEqual(target.getStackInSlot(slot).getCount(), 64, "one full packet in receiver slot " + slot);
            }
            helper.assertValueEqual(transit.moved, 256, "all four packets reached their destination");
            helper.assertValueEqual(source.getStackInSlot(0).getCount(), 64, "source retained exactly 64");
            helper.assertTrue(transit.pending.isEmpty() && transit.fault == null, "no residual escrow or fault");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void upgradedSingleHighStackRouteCanSpendItsWholeEightfoldAllowance(GameTestHelper helper) {
        try (var f = new Fixture(helper, ExecutionProfile.controller(20, 8, 16, 16))) {
            var source = new ItemStackHandler() {
                @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                    helper.assertTrue(amount <= 64, "upgrade must not ask a handler for oversized packets");
                    return super.extractItem(slot, amount, simulate);
                }
            };
            var sink = new ItemStackHandler() {
                @Override protected int getStackLimit(int slot, ItemStack stack) { return 4096; }
                @Override public int getSlotLimit(int slot) { return 4096; }
            };
            source.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 2100));
            f.install(ITEM, List.of(edge(0, 0, 1, ITEM)),
                    Map.of(0, f.port(2, new Ports(source, null, null)), 1, f.port(3, new Ports(sink, null, null))), Map.of());
            f.start();
            f.turn();
            helper.assertValueEqual(sink.getStackInSlot(0).getCount(), 2048, "32 legal packets in a funded upgraded turn");
            helper.assertValueEqual(source.getStackInSlot(0).getCount(), 52, "the source paid exactly that amount");
            helper.assertValueEqual(f.line.pendingCount(), 0, "no remainder was stranded");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void machineConsumptionBetweenPacketsCannotSpendTheSourceReserve(GameTestHelper helper) {
        try (var f = new Fixture(helper, ExecutionProfile.DEFAULT)) {
            var source = new ItemStackHandler(2) {
                @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                    var result = super.extractItem(slot, amount, simulate);
                    if (!simulate && !result.isEmpty()) setStackInSlot(1, ItemStack.EMPTY);
                    return result;
                }
            };
            source.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 192));
            source.setStackInSlot(1, new ItemStack(Items.COAL, 64));
            var target = new ItemStackHandler(4);
            var rule = new ThresholdRule(ThresholdRule.Mode.SOURCE_ABOVE, ThresholdRule.Unit.ABSOLUTE, 128);
            f.install(ITEM, List.of(new DagGraph.Edge(0, 0, 1, List.of(), true, -1, ITEM, 0, 0, EdgeRole.NORMAL, 0, rule)),
                    Map.of(0, f.port(2, new Ports(source, null, null)), 1, f.port(3, new Ports(target, null, null))), Map.of());
            f.start();
            f.turn();
            helper.assertValueEqual(source.getStackInSlot(0).getCount(), 128, "keep the reserve after machine consumption");
            helper.assertValueEqual(f.line.dag.edge(0).moved, 64, "credit only the first packet");
            helper.assertValueEqual(target.getStackInSlot(0).getCount(), 64, "first packet arrived");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void targetProductionAfterExtractionLeavesExcessInEscrow(GameTestHelper helper) {
        try (var f = new Fixture(helper, ExecutionProfile.DEFAULT)) {
            var target = new ItemStackHandler(4);
            var source = new ItemStackHandler() {
                @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                    var result = super.extractItem(slot, amount, simulate);
                    if (!simulate && !result.isEmpty()) {
                        target.setStackInSlot(2, new ItemStack(Items.COAL, 64));
                        target.setStackInSlot(3, new ItemStack(Items.COAL, 56));
                    }
                    return result;
                }
            };
            source.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 64));
            var rule = new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.ABSOLUTE, 128);
            f.install(ITEM, List.of(new DagGraph.Edge(0, 0, 1, List.of(), true, -1, ITEM, 0, 0, EdgeRole.NORMAL, 0, rule)),
                    Map.of(0, f.port(2, new Ports(source, null, null)), 1, f.port(3, new Ports(target, null, null))), Map.of());
            f.start();
            f.turn();
            var transit = f.line.dag.edge(0);
            helper.assertValueEqual(target.getStackInSlot(0).getCount(), 8, "deliver only the current deficit");
            helper.assertValueEqual(transit.pending.getCount(), 56, "keep the undelivered portion in escrow");
            target.setStackInSlot(3, ItemStack.EMPTY);
            f.turn();
            helper.assertValueEqual(target.getStackInSlot(0).getCount(), 64, "deliver the escrow when space reopens");
            helper.assertTrue(transit.pending.isEmpty() && transit.fault == null, "nothing lost or replayed");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void unknownSecondPacketIsNotReplayedOrChargedToAnIndependentRoute(GameTestHelper helper) {
        try (var f = new Fixture(helper, ExecutionProfile.DEFAULT)) {
            var source = new ItemStackHandler(2) {
                @Override public int getSlotLimit(int slot) { return 320; }
            };
            source.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 320));
            source.setStackInSlot(1, new ItemStack(Items.GOLD_INGOT, 128));
            var uncertain = new ItemStackHandler(2) {
                @Override public ItemStack insertItem(int slot, ItemStack offer, boolean simulate) {
                    var rest = super.insertItem(slot, offer, simulate);
                    if (!simulate && slot == 1 && rest.isEmpty()) throw new IllegalStateException("second packet accepted before fault");
                    return rest;
                }
            };
            var fallback = new ItemStackHandler(2);
            f.install(ITEM, List.of(new DagGraph.Edge(0, 0, 1, List.of("minecraft:iron_ingot"), true, -1, ITEM, 0, 0),
                            edge(1, 0, 2, ITEM)),
                    Map.of(0, f.port(2, new Ports(source, null, null)), 1, f.port(3, new Ports(uncertain, null, null)),
                            2, f.port(4, new Ports(fallback, null, null))), Map.of());
            f.start();
            f.turn();
            var transit = f.line.dag.edge(0);
            helper.assertValueEqual(transit.moved, 64, "only the confirmed first packet is marked as moved");
            helper.assertValueEqual(transit.lost, 64, "the uncertain packet is quarantined once");
            helper.assertTrue(transit.pending.isEmpty(), "an uncertain write is never retained for retry");
            helper.assertValueEqual(f.line.dag.edge(1).moved, 128, "the sibling keeps only its remaining allowance");
            f.turn();
            helper.assertValueEqual(source.getStackInSlot(0).getCount(), 192, "the faulted route did not extract again");
            helper.assertValueEqual(uncertain.getStackInSlot(0).getCount() + uncertain.getStackInSlot(1).getCount(),
                    128, "the endpoint physically received exactly two packets");
            helper.assertTrue(fallback.getStackInSlot(0).is(Items.GOLD_INGOT), "the alternate route did not receive iron");
            helper.succeed();
        }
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
            var explicit = new DagGraph.Edge(0, 0, 1, List.of("minecraft:iron_ingot"), true, -1, ITEM, 0, 0);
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
    public static void priorityItemReceiverKeepsScanningWhileItsBackupTakesTheBudget(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var from = new ItemStackHandler(2);
            var visited = new HashSet<Integer>();
            var primary = new ItemStackHandler(16) {
                @Override public boolean isItemValid(int slot, ItemStack stack) {
                    visited.add(slot);
                    return super.isItemValid(slot, stack);
                }
            };
            for (int slot = 0; slot < 15; slot++) primary.setStackInSlot(slot, new ItemStack(Items.IRON_INGOT, 64));
            var backup = new ItemStackHandler(1);
            var s0 = f.port(2, new Ports(from, null, null));
            var t0 = f.port(3, new Ports(primary, null, null));
            var t1 = f.port(4, new Ports(backup, null, null));
            f.install(ITEM, List.of(edge(0, 0, 1, ITEM)), Map.of(0, s0, 1, t0), Map.of(1, Map.of(1, t1)), PRIORITY_FILL);
            f.start();
            for (int turn = 0; turn < 5; turn++) {
                from.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 8));
                visited.clear();
                f.turn();
                helper.assertTrue(visited.size() <= 8, "one visit scans at most eight primary slots");
                if (turn == 0) {
                    var observed = f.line.dag.edge(0);
                    helper.assertValueEqual(backup.getStackInSlot(0).getCount(), 8, "backup initially fills");
                    helper.assertValueEqual(EdgeTelemetry.classify(observed.state, observed.moved, false),
                            EdgeDiagnostic.State.FLOWING, "a backup delivery supersedes the primary's incomplete scan");
                    helper.assertFalse(observed.partialScan, "an actual delivery does not reserve a later turn");
                }
            }
            int primaryDelivery = primary.getStackInSlot(15).getCount();
            helper.assertTrue(primaryDelivery > 0, "the primary's only open slot must be reached despite backup throughput");
            helper.assertValueEqual(primaryDelivery + backup.getStackInSlot(0).getCount(), 40, "items are delivered once");
            helper.assertValueEqual(f.line.pendingCount(), 0, "no items are stranded in escrow");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void fullLargeItemReceiverBacksOffOnlyAfterCompleteSweeps(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var from = new ItemStackHandler(1);
            from.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 8));
            var visited = new BitSet();
            var full = new ItemStackHandler(4096) {
                @Override public boolean isItemValid(int slot, ItemStack stack) {
                    visited.set(slot);
                    return super.isItemValid(slot, stack);
                }
            };
            for (int slot = 0; slot < full.getSlots(); slot++) full.setStackInSlot(slot, new ItemStack(Items.IRON_INGOT, 64));
            var s0 = f.port(2, new Ports(from, null, null));
            var t0 = f.port(3, new Ports(full, null, null));
            f.install(ITEM, List.of(edge(0, 0, 1, ITEM)), Map.of(0, s0, 1, t0), Map.of());
            f.start();
            int completed = 0;
            for (int turn = 1; turn <= 1200 && completed < 2; turn++) {
                DagDispatch.run(f.scope(), f.base.data, f.line, turn * 20L);
                var state = f.line.dag.edge(0).state;
                if ("blocked".equals(state)) {
                    helper.assertValueEqual(visited.cardinality(), 4096, "backpressure requires the entire receiver");
                    visited.clear();
                    completed++;
                } else {
                    helper.assertValueEqual(state, "waiting", "a partial receiver is still being searched");
                    helper.assertValueEqual(f.line.dag.backoffMultiplier(0), 1, "partial room probes do not defer the edge");
                }
            }
            helper.assertValueEqual(completed, 2, "the bounded receiver sweep completes repeatedly");
            helper.assertValueEqual(f.line.dag.backoffMultiplier(0), 2, "complete backpressure proofs can defer");
            helper.assertValueEqual(from.getStackInSlot(0).getCount(), 8, "nothing drained while the bank was full");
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
                    FLUID, 0, 0, EdgeRole.NORMAL, 0, rule);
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

    @GameTest(template = "line_test")
    public static void aFullyRefundedPowerCommitLetsPriorityTryTheBackupThenThePrimaryAgain(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var from = new EnergyStorage(12000, 12000, 12000, 12000);
            var primary = new EnergyStorage(12000) {
                boolean refusesCommit = true;

                @Override public int receiveEnergy(int amount, boolean simulate) {
                    return !simulate && refusesCommit ? 0 : super.receiveEnergy(amount, simulate);
                }
            };
            var backup = new EnergyStorage(12000);
            var s0 = f.port(2, new Ports(null, null, from));
            var t0 = f.port(3, new Ports(null, null, primary));
            var t1 = f.port(4, new Ports(null, null, backup));
            f.install(ENERGY, List.of(edge(0, 0, 1, ENERGY)), Map.of(0, s0, 1, t0), Map.of(1, Map.of(1, t1)), PRIORITY_FILL);
            f.start();
            f.turn();
            helper.assertValueEqual(from.getEnergyStored(), 12000, "refused energy was fully refunded");
            helper.assertValueEqual(f.line.dag.turnBudget[ENERGY.ordinal()], 0, "refund did not restore the turn budget");
            helper.assertValueEqual(backup.getEnergyStored(), 0, "no second commit in the refunded turn");
            f.turn();
            helper.assertValueEqual(backup.getEnergyStored(), 4096, "the next turn uses the healthy receiver");
            primary.refusesCommit = false;
            f.turn();
            helper.assertValueEqual(primary.getEnergyStored(), 4096, "a repaired primary can receive next");
            helper.assertValueEqual(from.getEnergyStored() + primary.getEnergyStored() + backup.getEnergyStored(), 12000,
                    "energy is conserved across failover and recovery");
            helper.assertTrue(f.line.running && f.line.dag.edge(0).fault == null, "a known refund leaves the line running");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void aFullyRefundedFluidCommitLetsPriorityTryTheBackupThenThePrimaryAgain(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var from = tank(4000, new FluidStack(Fluids.WATER, 4000));
            var primary = new FluidTank(4000) {
                boolean refusesCommit = true;

                @Override public int fill(FluidStack stack, FluidAction action) {
                    return action.execute() && refusesCommit ? 0 : super.fill(stack, action);
                }
            };
            var backup = new FluidTank(4000);
            var s0 = f.port(2, new Ports(null, from, null));
            var t0 = f.port(3, new Ports(null, primary, null));
            var t1 = f.port(4, new Ports(null, backup, null));
            f.install(FLUID, List.of(edge(0, 0, 1, FLUID)), Map.of(0, s0, 1, t0), Map.of(1, Map.of(1, t1)), PRIORITY_FILL);
            f.start();
            f.turn();
            helper.assertValueEqual(from.getFluidAmount(), 4000, "refused water was fully refunded");
            helper.assertValueEqual(f.line.dag.turnBudget[FLUID.ordinal()], 0, "refund did not restore the turn budget");
            helper.assertValueEqual(backup.getFluidAmount(), 0, "no second commit in the refunded turn");
            f.turn();
            helper.assertValueEqual(backup.getFluidAmount(), 1000, "the next turn uses the healthy receiver");
            primary.refusesCommit = false;
            f.turn();
            helper.assertValueEqual(primary.getFluidAmount(), 1000, "a repaired primary can receive next");
            helper.assertValueEqual(from.getFluidAmount() + primary.getFluidAmount() + backup.getFluidAmount(), 4000,
                    "water is conserved across failover and recovery");
            helper.assertTrue(f.line.running && f.line.dag.edge(0).fault == null, "a known refund leaves the line running");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void readinessDoesNotOfferAStartWhenOnlyAnOutOfRangeReceiverSurvives(GameTestHelper helper) {
        try (var f = new Fixture(helper, ExecutionProfile.DEFAULT)) {
            var center = f.base.anchor.above(2);
            var stock = new ItemStackHandler(1);
            stock.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 8));
            var receiver = new ItemStackHandler(1);
            var s0 = f.port(center.west(5), new Ports(new ItemStackHandler(1), null, null));
            var localReceiver = new ItemStackHandler(1);
            var t0 = f.port(center.east(17), new Ports(receiver, null, null));
            var s1 = f.port(center.west(16), new Ports(stock, null, null));
            var t1 = f.port(center.east(5), new Ports(localReceiver, null, null));
            f.install(ITEM, List.of(edge(0, 0, 1, ITEM)), Map.of(0, s0, 1, t0), Map.of(0, Map.of(1, s1), 1, Map.of(1, t1)));
            var owner = f.base.owner;
            helper.assertTrue(LiveLineService.start(f.scope(), f.base.data, f.line).runnable(), "an in-range target member admits a start");

            f.base.level.removeBlock(s0, false);
            f.base.level.removeBlock(t1, false);
            DagDispatch.run(f.scope(), f.base.data, f.line);
            helper.assertValueEqual(stock.getStackInSlot(0).getCount(), 8, "the receiver beyond the host boundary cannot debit stock");
            helper.assertTrue(receiver.getStackInSlot(0).isEmpty(), "the out-of-range receiver received nothing");
            var snapshot = DagLineView.snapshot(owner, f.base.owned);
            helper.assertFalse(snapshot.runnable(), "readiness must agree with execution about the host boundary");
            helper.assertValueEqual(snapshot.blockingReason(), OUT_OF_RANGE, "the surviving receiver is outside the host cube");
            helper.assertValueEqual(snapshot.blockedEdge(), 0, "the unpairable edge is reported");

            f.base.level.setBlockAndUpdate(t1, Blocks.GOLD_BLOCK.defaultBlockState());
            helper.assertTrue(DagLineView.snapshot(owner, f.base.owned).runnable(), "one in-range cross-member pair suffices");
            DagDispatch.run(f.scope(), f.base.data, f.line);
            helper.assertValueEqual(localReceiver.getStackInSlot(0).getCount(), 8, "only the authorized receiver gets the stock");
            helper.succeed();
        }
    }

    private static FluidTank tank(int capacity, FluidStack stack) {
        var tank = new FluidTank(capacity);
        tank.setFluid(stack);
        return tank;
    }

    private static DagGraph.Edge edge(int id, int from, int to, MediaType type) {
        return new DagGraph.Edge(id, from, to, List.of(), true, -1, type, 0, 0);
    }

    private static final class Fixture implements AutoCloseable {
        final FactoryControllerGameTests.Fixture base;
        final LiveLineData.Line line;
        private final List<BlockPos> placedPorts = new ArrayList<>();
        private final GameTestBudgets budgets;

        Fixture(GameTestHelper helper) {
            this(helper, SMALL_TURN);
        }

        Fixture(GameTestHelper helper, ExecutionProfile profile) {
            budgets = profile == ExecutionProfile.DEFAULT ? null : new GameTestBudgets(helper, profile);
            base = new FactoryControllerGameTests.Fixture(helper);
            line = base.owned.active();
        }

        BlockPos port(int y, Ports ports) {
            return port(base.anchor.above(y), ports);
        }

        BlockPos port(BlockPos pos, Ports ports) {
            base.level.setBlockAndUpdate(pos, Blocks.GOLD_BLOCK.defaultBlockState());
            PORTS.put(pos, ports);
            placedPorts.add(pos);
            return pos;
        }

        void install(MediaType type, List<DagGraph.Edge> edges, Map<Integer, BlockPos> primary,
                     Map<Integer, Map<Integer, BlockPos>> extra) {
            install(type, edges, primary, extra, ROUND_ROBIN);
        }

        void install(MediaType type, List<DagGraph.Edge> edges, Map<Integer, BlockPos> primary,
                     Map<Integer, Map<Integer, BlockPos>> extra, ParallelDispatchMode mode) {
            var nodes = primary.keySet().stream().sorted().toList();
            var ports = nodes.stream().map(id -> new DagGraph.Port(id, type, 0)).toList();
            var policies = new HashMap<Integer, NodePolicy>();
            var devices = new HashMap<Integer, DagLineState.Device>();
            var members = new HashMap<Integer, Map<Integer, DagLineState.Device>>();
            primary.forEach((id, pos) -> devices.put(id, binding(pos)));
            extra.forEach((id, positions) -> {
                policies.put(id, new NodePolicy(false, mode, positions.keySet().stream().sorted().toList()));
                var bindings = new HashMap<Integer, DagLineState.Device>();
                positions.forEach((member, pos) -> bindings.put(member, binding(pos)));
                members.put(id, bindings);
            });
            var graph = new DagGraph(nodes, edges, ports, policies, line.profile);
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
            for (var pos : placedPorts) {
                PORTS.remove(pos);
                base.level.removeBlock(pos, false);
            }
            for (int y = 2; y <= 4; y++) base.level.removeBlock(base.source.above(y), false);
            base.close();
            if (budgets != null) budgets.close();
        }
    }
}
