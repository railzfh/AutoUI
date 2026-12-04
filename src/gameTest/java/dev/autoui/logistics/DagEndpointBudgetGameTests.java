package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.compat.mekanism.ChemicalCapabilities;
import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.chemical.ChemicalStack;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.media.IndexedFluidHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.BlockCapability;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import static dev.autoui.logistics.dag.MediaType.*;
import static net.minecraft.core.Direction.NORTH;
import static net.minecraft.core.Direction.SOUTH;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class DagEndpointBudgetGameTests {
    private static final ResourceLocation OXYGEN = ResourceLocation.parse("mekanism:oxygen");
    private static final BlockCapability<ChemicalPort, Direction> CHEM = BlockCapability.createSided(
            ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "work_budget_test"), ChemicalPort.class);
    private static final Map<PortKey, Storage> STORAGES = new HashMap<>();
    private record PortKey(BlockPos pos, Direction side, MediaType media) {}

    @SubscribeEvent
    public static void capabilities(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.ItemHandler.BLOCK, (level, pos, state, entity, side) ->
                resolve(pos, side, ITEM, Storage::items), Blocks.OBSIDIAN);
        event.registerBlock(Capabilities.FluidHandler.BLOCK, (level, pos, state, entity, side) ->
                resolve(pos, side, FLUID, Storage::fluids), Blocks.OBSIDIAN);
        event.registerBlock(Capabilities.EnergyStorage.BLOCK, (level, pos, state, entity, side) ->
                resolve(pos, side, ENERGY, Storage::energy), Blocks.OBSIDIAN);
        event.registerBlock(CHEM, (level, pos, state, entity, side) ->
                resolve(pos, side, CHEMICAL, Storage::chemicals), Blocks.OBSIDIAN);
    }

    private static <T> T resolve(BlockPos pos, Direction side, MediaType media, Function<Storage, T> open) {
        var value = STORAGES.get(new PortKey(pos, side, media));
        if (value == null) return null;
        value.probe();
        value.clock[0] += value.resolutionNanos;
        return open.apply(value);
    }

    @GameTest(template = "line_test")
    public static void allFourMediaSettleUnderPhysicalCallCeilings(GameTestHelper helper) {
        withChemicalCapability(() -> {
            try (var f = new Fixture(helper)) {
                for (var media : MediaType.values()) f.pair(media, 17, 3);
                f.start();
                var governor = f.governor(24, 3);
                for (int tick = 1; tick <= 64; tick++) {
                    var before = f.counts();
                    governor.beginTick(tick);
                    for (int next = 0; next < 4; next++) f.step(governor, (tick + next) % 4);
                    f.assertAccounting(governor, before, 24, 3);
                }
                for (var pair : f.pairs) {
                    helper.assertValueEqual(pair.source.amount(), 0, "all source stock leaves " + pair.media);
                    helper.assertValueEqual(pair.target.amount(), 17, "all stock conserved " + pair.media);
                    helper.assertTrue(pair.source.extracts > 0 && pair.target.inserts > 0, "both commit sides ran " + pair.media);
                    if (pair.media != ITEM) helper.assertTrue(pair.source.inserts > 0, "partial acceptance refunded " + pair.media);
                    helper.assertTrue(f.line.dag.edge(pair.edge.id()).pending.isEmpty(), "no stranded escrow " + pair.media);
                }
                helper.succeed();
            }
        });
    }

    @GameTest(template = "line_test")
    public static void deniedZeroAndUnknownWritesNeverReplay(GameTestHelper helper) {
        withChemicalCapability(() -> {
            for (var media : MediaType.values()) {
                try (var f = new Fixture(helper)) {
                    var pair = f.pair(media, 10, 3);
                    f.start();

                    var denied = f.governor(32, 1);
                    denied.beginTick(1);
                    var before = f.counts();
                    helper.assertTrue(f.step(denied, 0), "reserving a settlement is denied for " + media);
                    f.assertAccounting(denied, before, 32, 1);
                    helper.assertValueEqual(pair.source.extracts, 0, "nothing mutates before admission");

                    var allowed = f.governor(32, 3);
                    allowed.beginTick(2);
                    pair.source.zeroExtract = true;
                    before = f.counts();
                    f.step(allowed, 0);
                    f.assertAccounting(allowed, before, 32, 3);
                    helper.assertValueEqual(pair.source.extracts, 1, "exactly one zero extraction " + media);
                    helper.assertValueEqual(pair.target.inserts, 0, "zero extraction is not delivered " + media);

                    allowed.beginTick(3);
                    pair.source.zeroExtract = false;
                    pair.target.unknownInsert = true;
                    before = f.counts();
                    f.step(allowed, 0);
                    f.assertAccounting(allowed, before, 32, 3);
                    helper.assertValueEqual(pair.source.amount(), 0, "known extraction happened once " + media);
                    helper.assertValueEqual(pair.source.inserts, 0, "unknown acceptance is not refunded " + media);
                    helper.assertValueEqual(pair.target.inserts, 1, "unknown insertion happened once " + media);
                    helper.assertValueEqual(pair.target.amount(), 3, "accepted state is not duplicated " + media);
                    var transit = f.line.dag.edge(pair.edge.id());
                    helper.assertValueEqual(transit.fault, "lost", "unknown amount is made terminal " + media);
                    helper.assertTrue(transit.pending.isEmpty(), "potentially accepted stock cannot be replayed " + media);
                    allowed.beginTick(4);
                    before = f.counts();
                    f.step(allowed, 0);
                    helper.assertValueEqual(f.counts(), before, "faulted route did not touch either endpoint again");
                }
            }
            helper.succeed();
        });
    }

    @GameTest(template = "line_test")
    public static void slowResolutionAndCommitCoolOnlyThePhysicalFace(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var slow = f.add(ITEM, 0, NORTH, 1, 6, Integer.MAX_VALUE, 1, 0, 0);
            var sibling = f.add(ITEM, 0, SOUTH, 2, 4, Integer.MAX_VALUE, 1, 0, 0);
            f.start();
            slow.source.resolutionNanos = 20;
            f.base.level.invalidateCapabilities(f.devices.get(0).pos());
            var governor = f.governor(32, 4);
            governor.beginTick(1);
            f.step(governor, 0);
            var dimension = f.context.dimension();
            var sourceKey = new WorkBudgetGovernor.Endpoint(dimension, f.devices.get(0).pos().asLong(),
                    NORTH.get3DDataValue(), ITEM.name());
            var slowProbe = governor.slowEndpoints().get(sourceKey);
            helper.assertTrue(slowProbe != null && !slowProbe.commit(), "actual capability resolution was timed as a probe");
            int sourceProbes = slow.source.probes;
            governor.beginTick(2);
            f.step(governor, 0);
            f.step(governor, 1);
            helper.assertValueEqual(slow.source.probes, sourceProbes, "no physical calls on the cooling face");
            helper.assertValueEqual(sibling.target.amount(), 4, "another side of the same block still delivers");

            slow.source.resolutionNanos = 0;
            slow.target.commitNanos = 20;
            governor.beginTick(slowProbe.retryAtTick());
            f.step(governor, 0);
            helper.assertValueEqual(slow.target.amount(), 6, "the cooled source recovers");
            var targetKey = new WorkBudgetGovernor.Endpoint(dimension, f.devices.get(1).pos().asLong(),
                    NORTH.get3DDataValue(), ITEM.name());
            var slowCommit = governor.slowEndpoints().get(targetKey);
            helper.assertTrue(slowCommit != null && slowCommit.commit(), "a slow insertion is measured separately");
            helper.assertTrue(!governor.slowEndpoints().containsKey(sourceKey), "fast recheck clears the recovered endpoint");
            slow.target.commitNanos = 0;
            slow.source.stock[0] = 5;
            governor.beginTick(slowCommit.retryAtTick());
            f.step(governor, 0);
            helper.assertValueEqual(slow.target.amount(), 11, "committing endpoint recovers without replaying its first write");
            helper.assertValueEqual(slow.target.inserts, 2, "one write per delivery");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void cumulativeEnergyProbeTimeCannotPreventSettlement(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var first = f.pair(ENERGY, 10, 3);
            var second = f.pair(ENERGY, 10, 3);
            f.start();
            f.warm(first);
            f.warm(second);
            first.source.probeNanos = first.target.probeNanos = 350_000;
            second.source.probeNanos = second.target.probeNanos = 350_000;
            var governor = f.governor(12, 6, 1_250_000, 750_000);
            var sibling = new WorkBudgetGovernor.Context(UUID.randomUUID(), f.context.dimension(), "other-line");
            for (int tick = 1; tick <= 2; tick++) {
                var before = f.counts();
                governor.beginTick(tick);
                if (tick == 1) {
                    f.step(governor, 0);
                    f.step(governor, 1, sibling);
                } else {
                    f.step(governor, 1, sibling);
                    f.step(governor, 0);
                }
                f.assertAccounting(governor, before, 12, 6);
                var lanes = governor.snapshot().current();
                helper.assertValueEqual(lanes.probe().units(), 5L, "four preflight calls and one refund probe");
                helper.assertValueEqual(lanes.commit().units(), 3L, "one transfer and refund may finish");
                helper.assertValueEqual(governor.ownerSnapshot(sibling.owner()).current().probe().units(),
                        tick == 1 ? 0L : 5L, "the next owner can take the admitted sequence");
                helper.assertTrue(lanes.probe().nanos() >= 1_400_000, "preflight exceeded the soft probe lane");
                helper.assertTrue(governor.slowEndpoints().isEmpty(), "every individual call is below the slow limit");
                helper.assertValueEqual(first.target.amount(), 3, "first line keeps its admitted transaction");
                helper.assertValueEqual(second.target.amount(), tick == 1 ? 0 : 3, "the next line can lead the next tick");
                helper.assertValueEqual(first.source.amount() + first.target.amount(), 10, "first line conserves energy");
                helper.assertValueEqual(second.source.amount() + second.target.amount(), 10, "second line conserves energy");
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void rejectedItemSlotCannotRestartAfterOptionalDiagnostics(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var pair = f.add(ITEM, 0, NORTH, 1, 10, Integer.MAX_VALUE, 2, 0, 1);
            f.start();
            f.warm(pair);
            pair.target.deferItemValidation = true;
            var governor = f.governor(8, 2);
            for (int tick = 1; tick <= 3 && pair.target.amount() == 0; tick++) {
                var before = f.counts();
                governor.beginTick(tick);
                f.step(governor, 0);
                f.assertAccounting(governor, before, 8, 2);
            }
            helper.assertValueEqual(pair.target.stock[1], 10, "the accepting second slot is reached");
            helper.assertValueEqual(pair.target.stock[0], 0, "the refused slot stays unchanged");
            helper.assertValueEqual(pair.source.amount(), 0, "the source only commits the accepted stack");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void rejectedFluidTankCannotRestartAfterOptionalDiagnostics(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var pair = f.add(FLUID, 0, NORTH, 1, 10, Integer.MAX_VALUE, 2, 0, 1);
            f.start();
            f.warm(pair);
            var governor = f.governor(5, 3);
            for (int tick = 1; tick <= 3 && pair.target.amount() == 0; tick++) {
                var before = f.counts();
                governor.beginTick(tick);
                f.step(governor, 0);
                f.assertAccounting(governor, before, 5, 3);
            }
            helper.assertValueEqual(pair.target.stock[1], 10, "the accepting second tank is reached");
            helper.assertValueEqual(pair.source.amount(), 0, "the drain was accounted once");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void invalidatingItemEligibilityCannotCallTheRevokedInsertSimulation(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var pair = f.pair(ITEM, 10, Integer.MAX_VALUE);
            f.start();
            pair.target.afterItemValidity = () -> {
                pair.target.afterItemValidity = null;
                f.base.level.invalidateCapabilities(f.devices.get(pair.edge.to()).pos());
            };
            var governor = f.governor(24, 2);
            var before = f.counts();
            governor.beginTick(1);
            f.step(governor, 0);
            f.assertAccounting(governor, before, 24, 2);
            helper.assertValueEqual(pair.target.simulatedInserts, 0, "no simulation on an item handle revoked by isItemValid");
            helper.assertValueEqual(pair.source.extracts, 0, "revocation precedes any mutating extraction");
            helper.assertTrue(f.line.dag.edge(pair.edge.id()).fault == null, "skipping the call is not unknown mutation");
            before = f.counts();
            governor.beginTick(2);
            f.step(governor, 0);
            f.assertAccounting(governor, before, 24, 2);
            helper.assertValueEqual(pair.target.amount(), 10, "the fresh handle can accept on the next visit");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void invalidatingEnergyEligibilityCannotCallTheRevokedExtractSimulation(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var pair = f.pair(ENERGY, 10, Integer.MAX_VALUE);
            f.start();
            pair.target.afterEnergyReceiveCheck =
                    () -> f.base.level.invalidateCapabilities(f.devices.get(pair.edge.from()).pos());
            var governor = f.governor(16, 3);
            var before = f.counts();
            governor.beginTick(1);
            f.step(governor, 0);
            f.assertAccounting(governor, before, 16, 3);
            helper.assertValueEqual(pair.source.simulatedExtracts, 0, "receiver eligibility revoked the sampled source handle");
            helper.assertValueEqual(pair.source.amount(), 10, "no stock was consumed");
            helper.assertTrue(f.line.dag.edge(pair.edge.id()).fault == null, "no uncertain extraction occurred");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void invalidatingEnergyStockReadCannotCallTheRevokedCapacityGetter(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var rule = new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.PERCENT, 75);
            var pair = f.add(ENERGY, 0, NORTH, 1, 10, Integer.MAX_VALUE, 1, 0, 0, rule);
            f.start();
            int capacities = pair.target.energyCapacityReads;
            pair.target.afterEnergyStockRead =
                    () -> f.base.level.invalidateCapabilities(f.devices.get(pair.edge.to()).pos());
            var governor = f.governor(24, 3);
            var before = f.counts();
            governor.beginTick(1);
            f.step(governor, 0);
            f.assertAccounting(governor, before, 24, 3);
            helper.assertValueEqual(pair.target.energyCapacityReads, capacities, "the threshold never rereads a revoked handle");
            helper.assertValueEqual(pair.source.extracts, 0, "a partial threshold snapshot cannot authorize extraction");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void invalidatingAnEnergySettlementReadPreservesTheKnownRefund(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var rule = new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.PERCENT, 75);
            var pair = f.add(ENERGY, 0, NORTH, 1, 10, Integer.MAX_VALUE, 1, 0, 0, rule);
            f.start();
            var capacities = new int[1];
            pair.source.afterExtract = () -> {
                capacities[0] = pair.target.energyCapacityReads;
                pair.target.afterEnergyStockRead =
                        () -> f.base.level.invalidateCapabilities(f.devices.get(pair.edge.to()).pos());
            };
            var governor = f.governor(24, 3);
            var before = f.counts();
            governor.beginTick(1);
            f.step(governor, 0);
            f.assertAccounting(governor, before, 24, 3);
            helper.assertValueEqual(pair.target.energyCapacityReads, capacities[0], "no revoked post-extract capacity read");
            helper.assertValueEqual(pair.source.extracts, 1, "the extraction already happened");
            helper.assertValueEqual(pair.source.inserts, 1, "the exact known extraction was refunded");
            helper.assertValueEqual(pair.source.amount(), 10, "the refund restored all extracted stock");
            helper.assertValueEqual(pair.target.inserts, 0, "no uncertain target write occurred");
            helper.assertTrue(f.line.dag.edge(pair.edge.id()).fault == null, "a veto before delivery is not a loss");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void recreatedBlackboxViewsRetainBothScanCursors(GameTestHelper helper) {
        withChemicalCapability(() -> {
            try (var f = new Fixture(helper)) {
                for (var media : List.of(ITEM, FLUID, CHEMICAL)) {
                    int node = f.pairs.size() * 2;
                    f.add(media, node, NORTH, node + 1, 7, Integer.MAX_VALUE, 35, 29, 31);
                }
                f.start();
                var governor = f.governor(19, 3);
                for (int tick = 1; tick <= 270; tick++) {
                    var before = f.counts();
                    governor.beginTick(tick);
                    var pair = f.pairs.get(tick % 3);
                    f.base.level.invalidateCapabilities(f.devices.get(pair.edge.from()).pos());
                    f.base.level.invalidateCapabilities(f.devices.get(pair.edge.to()).pos());
                    if (pair.target.amount() == 0) f.step(governor, tick % 3);
                    f.assertAccounting(governor, before, 19, 3);
                }
                for (var pair : f.pairs) {
                    helper.assertValueEqual(pair.target.stock[31], 7, "late receiver progressed across new wrappers " + pair.media);
                    helper.assertValueEqual(pair.source.stock[29], 0, "late source progressed across new wrappers " + pair.media);
                }
                helper.succeed();
            }
        });
    }

    @GameTest(template = "line_test")
    public static void targetThresholdIsRecheckedAfterExtractionCallback(GameTestHelper helper) {
        withChemicalCapability(() -> {
            for (var media : MediaType.values()) {
                try (var f = new Fixture(helper)) {
                    var rule = new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.ABSOLUTE, 5);
                    var pair = f.add(media, 0, NORTH, 1, 10, Integer.MAX_VALUE, 1, 0, 0, rule);
                    f.start();
                    pair.source.afterExtract = () -> pair.target.stock[0] = 4;
                    var governor = f.governor(64, 3);
                    governor.beginTick(1);
                    var before = f.counts();
                    f.step(governor, 0);
                    f.assertAccounting(governor, before, 64, 3);
                    var transit = f.line.dag.edge(pair.edge.id());
                    int escrow = transit.pending.getCount();
                    helper.assertValueEqual(transit.moved, 1, "live threshold clips to the new room " + media);
                    helper.assertValueEqual(pair.target.amount(), 5, "receiver does not exceed the threshold " + media);
                    helper.assertValueEqual(escrow, media == ITEM ? 4 : 0, "refused units settle via item escrow only");
                    helper.assertValueEqual(pair.source.amount() + pair.target.amount() + escrow, 14,
                            "conserve the original 10 plus the callback's four units " + media);
                }
            }
            helper.succeed();
        });
    }

    private static void withChemicalCapability(Runnable operation) {
        ChemicalCapabilities.withBridge(new ChemicalCapabilities.Bridge() {
            @Override public ChemicalPort block(Level level, BlockPos pos, Direction side) {
                return level.getCapability(CHEM, pos, side);
            }
            @Override public ChemicalPort block(Level level, BlockPos pos, Direction side,
                                               Function<BlockCapability<?, Direction>, Object> lookup) {
                return lookup == null ? block(level, pos, side) : (ChemicalPort) lookup.apply(CHEM);
            }
        }, operation);
    }

    private static final class Storage {
        final long[] clock;
        final int[] stock;
        final int insertSlot, commitLimit;
        int probes, extracts, inserts, simulatedExtracts, simulatedInserts, energyCapacityReads;
        long resolutionNanos, probeNanos, commitNanos;
        boolean zeroExtract, unknownInsert, deferItemValidation;
        Runnable afterExtract, afterItemValidity, afterEnergyReceiveCheck, afterEnergyStockRead;

        Storage(long[] clock, int slots, int insertSlot, int commitLimit) {
            this.clock = clock;
            this.stock = new int[slots];
            this.insertSlot = insertSlot;
            this.commitLimit = commitLimit;
        }

        void probe() { probes++; clock[0] += probeNanos; }
        int amount() { return java.util.Arrays.stream(stock).sum(); }

        int extract(int slot, int amount, boolean simulate) {
            int taken = Math.min(amount, stock[slot]);
            if (simulate) {
                probe();
                simulatedExtracts++;
            }
            else {
                extracts++;
                clock[0] += commitNanos;
                if (zeroExtract) return 0;
                stock[slot] -= taken;
                if (afterExtract != null) afterExtract.run();
            }
            return taken;
        }

        int insert(int slot, int amount, boolean simulate) {
            int accepted = slot == insertSlot ? Math.min(64 - stock[slot], amount) : 0;
            if (simulate) {
                probe();
                simulatedInserts++;
            }
            else {
                inserts++;
                clock[0] += commitNanos;
                accepted = Math.min(accepted, commitLimit);
                stock[slot] += accepted;
                if (unknownInsert) throw new IllegalStateException("Wrote stock without reporting the result");
            }
            return accepted;
        }

        IItemHandler items() {
            return new IItemHandler() {
                @Override public int getSlots() { probe(); return stock.length; }
                @Override public ItemStack getStackInSlot(int slot) { probe(); return item(stock[slot]); }
                @Override public int getSlotLimit(int slot) { probe(); return 64; }
                @Override public boolean isItemValid(int slot, ItemStack stack) {
                    probe();
                    if (afterItemValidity != null) afterItemValidity.run();
                    return deferItemValidation || slot == insertSlot;
                }
                @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                    return item(stack.getCount() - insert(slot, stack.getCount(), simulate));
                }
                @Override public ItemStack extractItem(int slot, int amount, boolean simulate) { return item(extract(slot, amount, simulate)); }
            };
        }

        IEnergyStorage energy() {
            return new IEnergyStorage() {
                @Override public int getEnergyStored() {
                    probe();
                    if (afterEnergyStockRead != null) afterEnergyStockRead.run();
                    return stock[0];
                }
                @Override public int getMaxEnergyStored() { probe(); energyCapacityReads++; return 64; }
                @Override public boolean canReceive() {
                    probe();
                    if (afterEnergyReceiveCheck != null) afterEnergyReceiveCheck.run();
                    return true;
                }
                @Override public boolean canExtract() { probe(); return true; }
                @Override public int receiveEnergy(int amount, boolean simulate) { return insert(0, amount, simulate); }
                @Override public int extractEnergy(int amount, boolean simulate) { return extract(0, amount, simulate); }
            };
        }

        IFluidHandler fluids() {
            return new IndexedFluidHandler() {
                @Override public int getTanks() { probe(); return stock.length; }
                @Override public FluidStack getFluidInTank(int tank) { probe(); return fluid(stock[tank]); }
                @Override public int getTankCapacity(int tank) { probe(); return 64; }
                @Override public boolean isFluidValid(int tank, FluidStack stack) { probe(); return stack.is(Fluids.WATER); }
                @Override public int fill(FluidStack stack, FluidAction action) { return fillTank(0, stack, action); }
                @Override public FluidStack drain(FluidStack stack, FluidAction action) { return drainTank(0, stack, action); }
                @Override public FluidStack drain(int amount, FluidAction action) { return drainTank(0, fluid(amount), action); }
                @Override public int fillTank(int tank, FluidStack stack, FluidAction action) {
                    return insert(tank, stack.getAmount(), action.simulate());
                }
                @Override public FluidStack drainTank(int tank, FluidStack request, FluidAction action) {
                    return fluid(extract(tank, request.getAmount(), action.simulate()));
                }
            };
        }

        ChemicalPort chemicals() {
            return new ChemicalPort() {
                @Override public int tanks() { probe(); return stock.length; }
                @Override public ChemicalStack contents(int tank) { probe(); return chemical(stock[tank]); }
                @Override public long capacity(int tank) { probe(); return 64; }
                @Override public Object backingIdentity() { probe(); return Storage.this; }
                @Override public Object tankIdentity(int tank) { probe(); return Storage.this; }
                @Override public ChemicalStack extract(int tank, long amount, boolean simulate) {
                    return chemical(Storage.this.extract(tank, (int) amount, simulate));
                }
                @Override public ChemicalStack insert(int tank, ChemicalStack stack, boolean simulate) {
                    return chemical(stack.amount() - Storage.this.insert(tank, (int) stack.amount(), simulate));
                }
            };
        }
    }

    private static ItemStack item(int amount) { return amount == 0 ? ItemStack.EMPTY : new ItemStack(Items.IRON_INGOT, amount); }
    private static FluidStack fluid(int amount) { return amount == 0 ? FluidStack.EMPTY : new FluidStack(Fluids.WATER, amount); }
    private static ChemicalStack chemical(long amount) { return amount == 0 ? ChemicalStack.EMPTY : new ChemicalStack(OXYGEN, amount); }

    private record Pair(MediaType media, Storage source, Storage target, DagGraph.Edge edge) {}
    private record Counts(int probes, int commits) {}

    private static final class Fixture implements AutoCloseable {
        final FactoryControllerGameTests.Fixture base;
        final LiveLineData.Line line;
        final ControllerAccess.ProbeScope scope;
        final WorkBudgetGovernor.Context context;
        final long[] clock = {0};
        final List<Pair> pairs = new ArrayList<>();
        final List<DagGraph.Port> ports = new ArrayList<>();
        final Map<Integer, DagLineState.Device> devices = new HashMap<>();
        final Map<PortKey, Storage> storage = new HashMap<>();

        Fixture(GameTestHelper helper) {
            base = new FactoryControllerGameTests.Fixture(helper);
            line = base.owned.active();
            scope = ControllerAccess.graph(base.owner, base.anchor);
            context = new WorkBudgetGovernor.Context(base.owner.getUUID(), base.level.dimension().location().toString(), line.id);
        }

        Pair pair(MediaType media, int amount, int targetLimit) {
            int node = pairs.size() * 2;
            return add(media, node, NORTH, node + 1, amount, targetLimit, 1, 0, 0);
        }

        Pair add(MediaType media, int from, Direction side, int to, int amount, int targetLimit,
                 int slots, int sourceSlot, int targetSlot) {
            return add(media, from, side, to, amount, targetLimit, slots, sourceSlot, targetSlot, ThresholdRule.NONE);
        }

        Pair add(MediaType media, int from, Direction side, int to, int amount, int targetLimit,
                 int slots, int sourceSlot, int targetSlot, ThresholdRule threshold) {
            var source = new Storage(clock, slots, sourceSlot, Integer.MAX_VALUE);
            source.stock[sourceSlot] = amount;
            var target = new Storage(clock, slots, targetSlot, targetLimit);
            int face = side == NORTH ? 0 : 1;
            attach(from, face, side, media, source);
            attach(to, 0, NORTH, media, target);
            var edge = new DagGraph.Edge(100 + pairs.size() * 41, from, to, List.of(), true, DagGraph.NO_RELAY,
                    media, face, 0, EdgeRole.NORMAL, 0, threshold);
            var pair = new Pair(media, source, target, edge);
            pairs.add(pair);
            return pair;
        }

        private void attach(int node, int face, Direction direction, MediaType media, Storage value) {
            var device = devices.computeIfAbsent(node, key -> {
                var pos = base.anchor.above(2 + key);
                base.level.setBlockAndUpdate(pos, Blocks.OBSIDIAN.defaultBlockState());
                return new DagLineState.Device(pos, Blocks.OBSIDIAN.builtInRegistryHolder().key().location(), SOUTH, NORTH);
            });
            var key = new PortKey(device.pos(), direction, media);
            storage.put(key, value);
            STORAGES.put(key, value);
            ports.add(new DagGraph.Port(node, media, face));
        }

        void start() {
            var graph = new DagGraph(devices.keySet().stream().sorted().toList(), pairs.stream().map(Pair::edge).toList(),
                    ports, Map.of(), line.profile);
            LiveLineService.replaceGraph(base.data, line, new DagLineState(graph, devices));
            base.helper.assertTrue(LiveLineService.start(scope, base.data, line).runnable(), "the test graph is authorized and runnable");
        }

        void warm(Pair pair) {
            DagDeviceAccess.port(scope, line.dag, pair.edge, true);
            DagDeviceAccess.port(scope, line.dag, pair.edge, false);
        }

        WorkBudgetGovernor governor(int probes, int commits) {
            return governor(probes, commits, 1_000_000, 10);
        }

        WorkBudgetGovernor governor(int probes, int commits, long probeNanos, long slowCallNanos) {
            return new WorkBudgetGovernor(new WorkBudgetGovernor.Limits(probes, 0, commits, 0, 0,
                    probeNanos, 0, 1_000_000, 0, 0, slowCallNanos, 8, 8, 16), () -> clock[0]);
        }

        boolean step(WorkBudgetGovernor governor, int which) {
            return step(governor, which, context);
        }

        boolean step(WorkBudgetGovernor governor, int which, WorkBudgetGovernor.Context context) {
            var edge = pairs.get(which).edge;
            var dag = line.dag;
            var transit = dag.edge(edge.id());
            if (!line.running || transit.fault != null) return false;
            try (var work = governor.work(context)) {
                dag.worldStep.transfer(scope, base.data, line, dag.ordered.indexOf(edge), edge, transit, 17, null, work);
                return work.paused();
            }
        }

        Counts counts() {
            int probes = 0, commits = 0;
            for (var value : storage.values()) {
                probes += value.probes;
                commits += value.extracts + value.inserts;
            }
            return new Counts(probes, commits);
        }

        void assertAccounting(WorkBudgetGovernor governor, Counts before, int maximumProbes, int maximumCommits) {
            var after = counts();
            long probes = after.probes - before.probes;
            long commits = after.commits - before.commits;
            var snapshot = governor.snapshot().current();
            base.helper.assertValueEqual(snapshot.probe().units(), probes, "every physical probe counted once");
            base.helper.assertValueEqual(snapshot.commit().units(), commits, "every physical write counted once");
            base.helper.assertTrue(probes <= maximumProbes && commits <= maximumCommits, "strict per-tick physical ceilings");
        }

        @Override public void close() {
            storage.keySet().forEach(STORAGES::remove);
            devices.values().forEach(device -> base.level.removeBlock(device.pos(), false));
            base.close();
        }
    }
}
