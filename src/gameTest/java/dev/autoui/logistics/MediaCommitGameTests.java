package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.compat.mekanism.ChemicalCapabilities;
import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.chemical.ChemicalStack;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.media.IndexedFluidHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.LockCode;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static dev.autoui.logistics.dag.MediaType.CHEMICAL;
import static dev.autoui.logistics.dag.MediaType.ENERGY;
import static dev.autoui.logistics.dag.MediaType.FLUID;
import static net.minecraft.core.Direction.NORTH;
import static net.minecraft.world.level.material.Fluids.WATER;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class MediaCommitGameTests {
    private static final int STOCK = 160, THRESHOLD = 50, CAPACITY = 500;
    private static final ResourceLocation OXYGEN = ResourceLocation.parse("mekanism:oxygen");
    private static final Map<BlockPos, CallbackPort> PORTS = new HashMap<>();
    private static final Runnable NO_CALLBACK = () -> {};

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void capabilities(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.FluidHandler.BLOCK, (level, pos, state, entity, side) ->
                side == NORTH ? PORTS.get(pos) : null, Blocks.CHEST);
        event.registerBlock(Capabilities.EnergyStorage.BLOCK, (level, pos, state, entity, side) ->
                side == NORTH ? PORTS.get(pos) : null, Blocks.CHEST);
    }

    @GameTest(template = "line_test")
    public static void fluidRefundsWhenDrainInvalidatesTheSimulatedReceiver(GameTestHelper helper) {
        exercise(helper, FLUID, Change.TARGET_INVALIDATED_DURING_DRAIN);
    }

    @GameTest(template = "line_test")
    public static void energyRefundsWhenDrainLocksTheStillCachedReceiver(GameTestHelper helper) {
        exercise(helper, ENERGY, Change.TARGET_LOCKED_DURING_DRAIN);
    }

    @GameTest(template = "line_test")
    public static void uncachedChemicalRefundsWhenDrainLocksTheReceiver(GameTestHelper helper) {
        exercise(helper, CHEMICAL, Change.TARGET_LOCKED_DURING_DRAIN);
    }

    @GameTest(template = "line_test")
    public static void fluidDoesNotDrainWhenReceiverSimulationInvalidatesItsOwnHandle(GameTestHelper helper) {
        exercise(helper, FLUID, Change.TARGET_INVALIDATED_BY_SIMULATION);
    }

    @GameTest(template = "line_test")
    public static void energyDoesNotExtractWhenReceiverSimulationInvalidatesTheSource(GameTestHelper helper) {
        exercise(helper, ENERGY, Change.SOURCE_INVALIDATED_BY_SIMULATION);
    }

    @GameTest(template = "line_test")
    public static void uncachedChemicalDoesNotDrainWhenReceiverSimulationLocksTheSource(GameTestHelper helper) {
        exercise(helper, CHEMICAL, Change.SOURCE_LOCKED_BY_SIMULATION);
    }

    @GameTest(template = "line_test")
    public static void uncachedChemicalDoesNotRefundIfTheSourceAlsoLocksDuringDrain(GameTestHelper helper) {
        exercise(helper, CHEMICAL, Change.BOTH_LOCKED_DURING_DRAIN);
    }

    @GameTest(template = "line_test")
    public static void energyChecksTheSourceAfterItsRefundEligibilityCallback(GameTestHelper helper) {
        exercise(helper, ENERGY, Change.SOURCE_LOCKED_WHILE_CHECKING_REFUND);
    }

    @GameTest(template = "line_test")
    public static void fluidDoesNotRefundOrRetryAnUnknowableFill(GameTestHelper helper) {
        exercise(helper, FLUID, Change.TARGET_THROWS_AFTER_ACCEPTING);
    }

    @GameTest(template = "line_test")
    public static void energyDoesNotRefundOrRetryAnUnknowableReceive(GameTestHelper helper) {
        exercise(helper, ENERGY, Change.TARGET_THROWS_AFTER_ACCEPTING);
    }

    @GameTest(template = "line_test")
    public static void uncachedChemicalDoesNotRefundOrRetryAnUnknowableInsert(GameTestHelper helper) {
        exercise(helper, CHEMICAL, Change.TARGET_THROWS_AFTER_ACCEPTING);
    }

    private static void exercise(GameTestHelper helper, MediaType type, Change change) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var from = new CallbackPort(STOCK);
            var to = new CallbackPort(0);
            PORTS.put(f.source, from);
            PORTS.put(f.target, to);
            try {
                Runnable move = () -> {
                    var line = f.owned.active();
                    f.bindMedia(line, type);
                    var threshold = new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.ABSOLUTE, THRESHOLD);
                    var policy = new DagNetwork.Request(line.id, DagNetwork.Op.SET_POLICY, 0, -1, type,
                            -1, -1, EdgeRole.NORMAL, 0, threshold);
                    helper.assertValueEqual(GraphGameTestEdits.apply(f.owner, policy).diagnostic(), "ok", "threshold enabled");
                    f.start(line);
                    var scope = ControllerAccess.graph(f.owner, f.anchor);
                    var edge = line.dag.ordered.getFirst();
                    for (boolean source : new boolean[] {true, false}) {
                        var port = DagDeviceAccess.port(scope, line.dag, edge, source);
                        helper.assertTrue(type == CHEMICAL ? port.capabilityGeneration() == null
                                : DagDeviceAccess.generationCurrent(port), "selected port has the expected native lifetime");
                    }
                    change.install(f, from, to);
                    DagDispatch.run(scope, f.data, line);
                    var result = line.dag.edge(edge.id());
                    List<Integer> expected = switch (change) {
                        // Source stock, receiver stock, real extractions, refunds, real deliveries and charged loss.
                        case TARGET_INVALIDATED_DURING_DRAIN, TARGET_LOCKED_DURING_DRAIN -> List.of(160, 0, 1, 1, 0, 0);
                        case TARGET_INVALIDATED_BY_SIMULATION, SOURCE_INVALIDATED_BY_SIMULATION,
                                SOURCE_LOCKED_BY_SIMULATION -> List.of(160, 0, 0, 0, 0, 0);
                        case BOTH_LOCKED_DURING_DRAIN -> List.of(110, 0, 1, 0, 0, 50);
                        case SOURCE_LOCKED_WHILE_CHECKING_REFUND -> List.of(110, 0, 1, 0, 1, 50);
                        case TARGET_THROWS_AFTER_ACCEPTING -> List.of(110, 23, 1, 0, 1, 50);
                    };
                    helper.assertValueEqual(List.of(from.stock, to.stock, from.drains, from.receipts, to.receipts, result.lost),
                            expected, type + " stock and real callback counts for " + change);
                    helper.assertValueEqual(result.moved, 0, "no confirmed destination credit");
                    int allowance = switch (type) {
                        case FLUID -> line.profile.maxFluid();
                        case ENERGY -> line.profile.maxEnergy();
                        case CHEMICAL -> line.profile.chemicalBudgetPerTurn();
                        default -> throw new AssertionError(type);
                    };
                    int extracted = expected.get(2) == 0 ? 0 : THRESHOLD;
                    helper.assertValueEqual(line.dag.turnBudget[type.ordinal()], allowance - extracted,
                            "extraction consumes allowance even when refunded");
                    boolean safe = expected.getLast() == 0;
                    helper.assertValueEqual(line.running, safe, "only unaccounted stock stops the line");
                    if (!safe) helper.assertValueEqual(result.fault, "lost", "loss is visible to the player");
                };
                if (type == CHEMICAL) {
                    ChemicalCapabilities.withBridge((level, pos, side) -> side == NORTH ? PORTS.get(pos) : null, move);
                } else {
                    move.run();
                }
            } finally {
                PORTS.remove(f.source);
                PORTS.remove(f.target);
            }
        }
        helper.succeed();
    }

    private enum Change {
        TARGET_INVALIDATED_DURING_DRAIN,
        TARGET_LOCKED_DURING_DRAIN,
        TARGET_INVALIDATED_BY_SIMULATION,
        SOURCE_INVALIDATED_BY_SIMULATION,
        SOURCE_LOCKED_BY_SIMULATION,
        BOTH_LOCKED_DURING_DRAIN,
        SOURCE_LOCKED_WHILE_CHECKING_REFUND,
        TARGET_THROWS_AFTER_ACCEPTING;

        private void install(FactoryControllerGameTests.Fixture f, CallbackPort from, CallbackPort to) {
            switch (this) {
                case TARGET_INVALIDATED_DURING_DRAIN -> from.afterDrain = () -> f.level.invalidateCapabilities(f.target);
                case TARGET_LOCKED_DURING_DRAIN -> from.afterDrain = () -> lock(f, f.target);
                case TARGET_INVALIDATED_BY_SIMULATION -> to.afterSimulatedReceive = () -> f.level.invalidateCapabilities(f.target);
                case SOURCE_INVALIDATED_BY_SIMULATION -> to.afterSimulatedReceive = () -> f.level.invalidateCapabilities(f.source);
                case SOURCE_LOCKED_BY_SIMULATION -> to.afterSimulatedReceive = () -> lock(f, f.source);
                case BOTH_LOCKED_DURING_DRAIN -> from.afterDrain = () -> {
                    lock(f, f.source);
                    lock(f, f.target);
                };
                case SOURCE_LOCKED_WHILE_CHECKING_REFUND -> {
                    to.receiveLimit = 0;
                    from.whenCheckingReceive = () -> lock(f, f.source);
                }
                case TARGET_THROWS_AFTER_ACCEPTING -> {
                    to.receiveLimit = 23;
                    to.afterReceive = () -> { throw new IllegalStateException("Commit reply lost"); };
                }
            }
        }

        private static void lock(FactoryControllerGameTests.Fixture f, BlockPos pos) {
            var chest = (ChestBlockEntity) f.level.getBlockEntity(pos);
            chest.lockKey = new LockCode("revoked inside media callback");
        }
    }

    private static final class CallbackPort implements IndexedFluidHandler, IEnergyStorage, ChemicalPort {
        int stock, drains, receipts, receiveLimit = CAPACITY;
        Runnable afterDrain = NO_CALLBACK, afterSimulatedReceive = NO_CALLBACK,
                afterReceive = NO_CALLBACK, whenCheckingReceive = NO_CALLBACK;

        CallbackPort(int stock) { this.stock = stock; }

        @Override public int getTanks() { return 2; }
        @Override public FluidStack getFluidInTank(int tank) { return fluid(tank == 1 ? stock : 0); }
        @Override public int getTankCapacity(int tank) { return tank == 1 ? CAPACITY : 0; }
        @Override public boolean isFluidValid(int tank, FluidStack sample) { return tank == 1 && sample.is(WATER); }
        @Override public FluidStack drainTank(int tank, FluidStack request, FluidAction action) {
            return tank == 1 && request.is(WATER) ? fluid(extractEnergy(request.getAmount(), action.simulate())) : FluidStack.EMPTY;
        }
        @Override public int fillTank(int tank, FluidStack sample, FluidAction action) {
            return isFluidValid(tank, sample) ? receiveEnergy(sample.getAmount(), action.simulate()) : 0;
        }
        @Override public FluidStack drain(FluidStack request, FluidAction action) { throw new AssertionError("Exact tank required"); }
        @Override public FluidStack drain(int amount, FluidAction action) { throw new AssertionError("Exact tank required"); }
        @Override public int fill(FluidStack sample, FluidAction action) { throw new AssertionError("Exact tank required"); }

        @Override public int extractEnergy(int maximum, boolean simulate) {
            int extracted = Math.min(maximum, stock);
            if (!simulate) {
                drains++;
                stock -= extracted;
                afterDrain.run();
            }
            return extracted;
        }
        @Override public int receiveEnergy(int maximum, boolean simulate) {
            int accepted = Math.min(maximum, CAPACITY - stock);
            if (simulate) {
                afterSimulatedReceive.run();
            } else {
                receipts++;
                accepted = Math.min(accepted, receiveLimit);
                stock += accepted;
                afterReceive.run();
            }
            return accepted;
        }
        @Override public int getEnergyStored() { return stock; }
        @Override public int getMaxEnergyStored() { return CAPACITY; }
        @Override public boolean canExtract() { return true; }
        @Override public boolean canReceive() {
            whenCheckingReceive.run();
            return true;
        }

        @Override public int tanks() { return 1; }
        @Override public ChemicalStack contents(int tank) { return chemical(stock); }
        @Override public long capacity(int tank) { return CAPACITY; }
        @Override public ChemicalStack extract(int tank, long amount, boolean simulate) {
            return chemical(extractEnergy(Math.toIntExact(amount), simulate));
        }
        @Override public ChemicalStack insert(int tank, ChemicalStack offer, boolean simulate) {
            int received = receiveEnergy(Math.toIntExact(offer.amount()), simulate);
            return offer.withAmount(offer.amount() - received);
        }

        private static FluidStack fluid(int amount) { return amount == 0 ? FluidStack.EMPTY : new FluidStack(WATER, amount); }
        private static ChemicalStack chemical(int amount) {
            return amount == 0 ? ChemicalStack.EMPTY : new ChemicalStack(OXYGEN, amount);
        }
    }
}
