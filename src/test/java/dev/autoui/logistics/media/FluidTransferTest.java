package dev.autoui.logistics.media;

import dev.autoui.logistics.dag.ThresholdRule;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static dev.autoui.logistics.dag.ThresholdRule.Mode.*;
import static dev.autoui.logistics.dag.ThresholdRule.Unit.*;
import static dev.autoui.logistics.media.MediaTransferStatus.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class FluidTransferTest {
    private static final Fluid EMPTY_STACK = new Fluid("", "", 0);
    private static final Fluid WATER = new Fluid("minecraft:water", "", 100);
    private static final Fluid SALT_WATER = new Fluid("minecraft:water", "salt", 100);
    private static final Fluid LAVA = new Fluid("minecraft:lava", "", 100);

    @Test
    void advancesPastEmptyAndRejectedTanksToAnAcceptableFluid() {
        var from = new Tanks(3, 100).put(1, WATER).put(2, LAVA);
        var to = new Tanks(1, 100);
        to.accepts = fluid -> fluid.sameFluid(LAVA);

        assertEquals(new FluidTransfer.Result(MOVED, 50, 0, 0, 0), transfer(from, to, 50));
        assertEquals(WATER, from.contents.get(1));
        assertEquals(LAVA.withAmount(50), from.contents.get(2));
        assertEquals(LAVA.withAmount(50), to.contents.getFirst());
    }

    @Test
    void drainsTheExactFluidAndComponentsSelectedByTheCursor() {
        var from = new Tanks(2, 100).put(0, WATER).put(1, SALT_WATER);
        var to = new Tanks(1, 100);

        assertEquals(new FluidTransfer.Result(MOVED, 60, 0, 0, 0), step(from, to, 60, null, 1));
        assertEquals(WATER, from.contents.getFirst());
        assertEquals(SALT_WATER.withAmount(40), from.contents.get(1));
        assertEquals(SALT_WATER.withAmount(60), to.contents.getFirst());
    }

    @Test
    void partialSimulatedFillDrainsOnlyTheSpaceInTheTarget() {
        var from = new Tanks(1, 100).put(0, WATER);
        var to = new Tanks(1, 100).put(0, WATER.withAmount(75));

        assertEquals(new FluidTransfer.Result(MOVED, 25, 0, 0, 0), transfer(from, to, 100));
        assertEquals(WATER.withAmount(75), from.contents.getFirst());
        assertEquals(WATER, to.contents.getFirst());
    }

    @Test
    void percentTargetCountsVisibleTanksAndClipsEvenWhenSimulatedFillWouldFitMore() {
        var from = new Tanks(1, 100).put(0, WATER);
        var to = new Tanks(3, 33).put(0, LAVA.withAmount(23)).put(1, LAVA.withAmount(23));
        var rule = new ThresholdRule(TARGET_BELOW, PERCENT, 50);
        assertEquals(new FluidTransfer.Result(MOVED, 3, 0, 0, 0), threshold(from, to, rule));
        assertEquals(WATER.withAmount(97), from.contents.getFirst());
        assertEquals(WATER.withAmount(3), to.contents.get(2));
        assertEquals(new FluidTransfer.Result(THRESHOLD_MET, 0, 0, 0, 0), threshold(from, to, rule));
        assertEquals(WATER.withAmount(97), from.contents.getFirst());
    }

    @Test
    void sourceReserveKeepsTheCeilingAndStillReturnsShortWrites() {
        var from = new Tanks(1, 99).put(0, SALT_WATER.withAmount(54));
        var to = new Tanks(1, 100);
        to.actualFillLimit = 1;
        var rule = new ThresholdRule(SOURCE_ABOVE, PERCENT, 50);
        assertEquals(new FluidTransfer.Result(MOVED, 1, 3, 0, 0), threshold(from, to, rule));
        assertEquals(SALT_WATER.withAmount(53), from.contents.getFirst());
        assertEquals(SALT_WATER.withAmount(1), to.contents.getFirst());
    }

    @Test
    void unknownCapacityCannotBeUsedForAPercentRule() {
        var from = new Tanks(1, 100).put(0, WATER);
        var to = new Tanks(65, 100);
        var rule = new ThresholdRule(TARGET_BELOW, PERCENT, 50);
        assertEquals(new FluidTransfer.Result(UNAVAILABLE, 0, 0, 0, 0), threshold(from, to, rule));
        assertEquals(0, to.reads);
        assertEquals(WATER, from.contents.getFirst());
    }

    @Test
    void filterSkipsUnmatchedTanksWithoutDrainingThem() {
        var from = new Tanks(2, 100).put(0, LAVA).put(1, WATER);
        var to = new Tanks(1, 100);
        assertEquals(new FluidTransfer.Result(MOVED, 100, 0, 0, 0),
                step(from, to, 100, fluid -> fluid.id().equals("minecraft:water"), 0));
        assertEquals(LAVA, from.contents.getFirst());
        assertEquals(WATER, to.contents.getFirst());
    }

    @Test
    void unmatchedFluidIsNotEvenOfferedToTheSourceDrain() {
        Tanks from = new Tanks(2, 100) {
            @Override public Fluid drainTank(int tank, Fluid request, boolean simulate) {
                if (request.sameFluid(LAVA)) throw new AssertionError("Another edge owns this fluid");
                return super.drainTank(tank, request, simulate);
            }
        };
        from.put(0, LAVA).put(1, WATER);
        var to = new Tanks(1, 100);

        assertEquals(new FluidTransfer.Result(MOVED, 100, 0, 0, 0),
                step(from, to, 100, fluid -> fluid.sameFluid(WATER), 0));
        assertEquals(LAVA, from.contents.getFirst());
    }

    @Test
    void excludedFluidStarvesOnlyThisRouteAndNeverOpensTheReceiver() {
        var from = new Tanks(1, 100).put(0, WATER);
        assertEquals(new FluidTransfer.Result(EMPTY, 0, 0, 0, 0),
                FluidTransfer.step(from, STACKS, 100, fluid -> fluid.id().equals("example:brine"), 0,
                        () -> fail("No routed fluid reached the receiver"), ThresholdRule.NONE));
        assertEquals(WATER, from.contents.getFirst());
    }

    @Test
    void nonExtractableContentsAreEmptyForThisTransfer() {
        var from = new Tanks(1, 100).put(0, WATER);
        from.canDrain = false;
        var to = new Tanks(1, 100);

        assertEquals(new FluidTransfer.Result(EMPTY, 0, 0, 0, 0), transfer(from, to, 100));
        assertEquals(WATER, from.contents.getFirst());
    }

    @Test
    void zeroBudgetLeavesTheScanCursorAndBothHandlersAlone() {
        var from = new Tanks(2, 100).put(1, WATER);
        var to = new Tanks(1, 100);

        assertEquals(new FluidTransfer.Result(EMPTY, 0, 0, 0, 1), step(from, to, 0, null, 1));
        assertEquals(0, from.reads);
        assertEquals(0, to.reads);
        assertEquals(WATER, from.contents.get(1));
    }

    @Test
    void aRejectingEmptyTargetIsRejected() {
        var from = new Tanks(1, 100).put(0, WATER);
        var to = new Tanks(1, 100);
        to.accepts = fluid -> false;

        assertEquals(new FluidTransfer.Result(REJECTED, 0, 0, 0, 0), transfer(from, to, 100));
        assertEquals(WATER, from.contents.getFirst());
    }

    @Test
    void fullOrIncompatibleOccupiedTargetIsBlocked() {
        for (var existing : List.of(WATER, LAVA.withAmount(25), SALT_WATER.withAmount(25))) {
            var from = new Tanks(1, 100).put(0, WATER);
            var to = new Tanks(1, 100).put(0, existing);

            assertEquals(new FluidTransfer.Result(BLOCKED, 0, 0, 0, 0), transfer(from, to, 100));
            assertEquals(WATER, from.contents.getFirst());
            assertEquals(existing, to.contents.getFirst());
        }
    }

    @Test
    void emptyZeroCapacityTankIsNotEvidenceOfRejection() {
        assertEquals(new FluidTransfer.Result(BLOCKED, 0, 0, 0, 0),
                transfer(new Tanks(1, 100).put(0, WATER), new Tanks(1, 0), 100));
    }

    @Test
    void blockedCandidateTakesPrecedenceOverAFilteredCandidate() {
        for (int cursor : new int[]{0, 1}) {
            var from = new Tanks(2, 100).put(0, LAVA).put(1, WATER);
            var to = new Tanks(1, 100).put(0, WATER);
            assertEquals(new FluidTransfer.Result(BLOCKED, 0, 0, 0, cursor),
                    step(from, to, 100, fluid -> fluid.id().equals("minecraft:water"), cursor));
        }
    }

    @Test
    void resumesAfterTheBoundedWindowAndWrapsAfterDelivery() {
        var from = new Tanks(66, 100).put(65, WATER);
        var to = new Tanks(1, 100);

        var first = transfer(from, to, 100);
        assertEquals(new FluidTransfer.Result(EMPTY, 0, 0, 0, 64), first);
        assertEquals(64, from.reads);
        assertEquals(new FluidTransfer.Result(MOVED, 100, 0, 0, 0),
                step(from, to, 100, null, first.nextSourceTank()));
        assertEquals(66, from.reads);
        assertEquals(WATER, to.contents.getFirst());
    }

    @Test
    void aProductiveFirstTankCannotStarveTheNextVariant() {
        var from = new Tanks(2, 100).put(0, WATER).put(1, LAVA);
        var to = new Tanks(2, 100);
        var first = transfer(from, to, 25);

        assertEquals(new FluidTransfer.Result(MOVED, 25, 0, 0, 1), first);
        assertEquals(new FluidTransfer.Result(MOVED, 25, 0, 0, 0),
                step(from, to, 25, null, first.nextSourceTank()));
        assertEquals(List.of(WATER.withAmount(25), LAVA.withAmount(25)), to.contents);
        assertEquals(List.of(WATER.withAmount(75), LAVA.withAmount(75)), from.contents);
    }

    @Test
    void scansAtMostOneBoundedTargetWindowEvenForMultipleFailures() {
        var from = new Tanks(2, 100).put(0, WATER).put(1, LAVA);
        var to = new Tanks(65, 100);
        for (int tank = 0; tank < 64; tank++) to.put(tank, WATER);
        to.accepts = fluid -> false;

        assertEquals(new FluidTransfer.Result(BLOCKED, 0, 0, 0, 0), transfer(from, to, 100));
        assertEquals(64, to.reads);
    }

    @Test
    void aFullLargeSourceSweepCanProveStarvationOrBackpressure() {
        for (var expected : List.of(EMPTY, BLOCKED)) {
            var from = new Tanks(4096, 100);
            if (expected == BLOCKED) from.put(0, WATER);
            var to = new Tanks(1, 100).put(0, WATER);
            var cursor = new FluidTransfer.TargetCursor<Fluid>();
            int start = 0;
            for (int turn = 1; turn <= 64; turn++) {
                var result = FluidTransfer.step(from, to, STACKS, 100, null, start, ThresholdRule.NONE, cursor);
                assertEquals(turn < 64, cursor.searching(), "source sweep at turn " + turn);
                assertEquals(turn * 64, from.reads, "one bounded window per turn");
                assertEquals(0, result.moved());
                if (turn == 64) assertEquals(expected, result.status());
                start = result.nextSourceTank();
            }
            assertEquals(0, start);
            assertEquals(WATER, to.contents.getFirst());
        }
    }

    @Test
    void aChangedFluidVariantRestartsAReceiverSweep() {
        var from = new Tanks(1, 100).put(0, WATER);
        Tanks to = new Tanks(65, 100) {
            @Override public int fillTank(int tank, Fluid stack, boolean simulate) {
                return tank == 0 ? super.fillTank(tank, stack, simulate) : 0;
            }
        };
        to.accepts = stack -> stack.sameFluid(SALT_WATER);
        var cursor = new FluidTransfer.TargetCursor<Fluid>();
        var first = FluidTransfer.step(from, to, STACKS, 50, null, 0, ThresholdRule.NONE, cursor);
        assertTrue(cursor.searching());
        assertEquals(0, first.moved());

        from.put(0, SALT_WATER);
        var next = FluidTransfer.step(from, to, STACKS, 50, null, first.nextSourceTank(), ThresholdRule.NONE, cursor);
        assertEquals(50, next.moved());
        assertFalse(cursor.searching(), "a committed delivery is observable");
        assertEquals(SALT_WATER.withAmount(50), to.contents.getFirst());
    }

    @Test
    void openingAnotherReceiverTankInvalidatesEarlierBackpressure() {
        var from = new Tanks(65, 100).put(0, WATER).put(64, LAVA);
        var to = new Tanks(1, 100).put(0, WATER);
        to.accepts = stack -> stack.sameFluid(WATER);
        var cursor = new FluidTransfer.TargetCursor<Fluid>();
        var first = FluidTransfer.step(from, to, STACKS, 50, null, 0, ThresholdRule.NONE, cursor);
        assertEquals(0, first.moved());
        assertTrue(cursor.searching());

        to.contents.add(EMPTY_STACK);
        var second = FluidTransfer.step(from, to, STACKS, 50, null, first.nextSourceTank(), ThresholdRule.NONE, cursor);
        assertEquals(0, second.moved());
        assertTrue(cursor.searching(), "the early water tank was only checked against the old receiver shape");
        var third = FluidTransfer.step(from, to, STACKS, 50, null, second.nextSourceTank(), ThresholdRule.NONE, cursor);
        assertEquals(50, third.moved());
        assertEquals(WATER.withAmount(50), to.contents.getLast());
    }

    @Test
    void reusingTheSimulatedStackCannotRouteLavaUnderTheWaterRule() {
        var from = new MutableTank(WATER) {
            private final AtomicReference<Fluid> shared = new AtomicReference<>();

            @Override public AtomicReference<Fluid> drain(AtomicReference<Fluid> request, boolean simulate) {
                var extracted = super.drain(request, simulate).get();
                shared.set(simulate ? extracted : LAVA.withAmount(extracted.amount()));
                return shared;
            }
        };
        var to = new MutableTank(EMPTY_STACK);
        var ops = new FluidTransfer.StackOps<AtomicReference<Fluid>>() {
            @Override public int amount(AtomicReference<Fluid> stack) { return stack.get().amount(); }
            @Override public AtomicReference<Fluid> withAmount(AtomicReference<Fluid> stack, int amount) {
                return new AtomicReference<>(stack.get().withAmount(amount));
            }
            @Override public boolean sameFluid(AtomicReference<Fluid> first, AtomicReference<Fluid> second) {
                return first.get().sameFluid(second.get());
            }
        };
        assertEquals(new FluidTransfer.Result(UNAVAILABLE, 0, 100, 0, 0),
                FluidTransfer.step(from, to, ops, 100, stack -> stack.get().sameFluid(WATER), 0));
        assertEquals(EMPTY_STACK, to.stored);
        assertEquals(LAVA, from.stored);
    }

    @Test
    void shortActualFillReturnsTheExactRemainingFluid() {
        var from = new Tanks(1, 100).put(0, SALT_WATER);
        var to = new Tanks(1, 100);
        to.actualFillLimit = 30;

        assertEquals(new FluidTransfer.Result(MOVED, 30, 70, 0, 0), transfer(from, to, 100));
        assertEquals(SALT_WATER.withAmount(70), from.contents.getFirst());
        assertEquals(SALT_WATER.withAmount(30), to.contents.getFirst());
    }

    @Test
    void tracksUnrecoverableFluidWhenSourceDoesNotTakeAFullRefund() {
        var from = new Tanks(1, 100).put(0, WATER);
        var to = new Tanks(1, 100);
        from.actualFillLimit = 20;
        to.actualFillLimit = 30;

        assertEquals(new FluidTransfer.Result(MOVED, 30, 20, 50, 0), transfer(from, to, 100));
        assertEquals(WATER.withAmount(20), from.contents.getFirst());
        assertEquals(WATER.withAmount(30), to.contents.getFirst());
    }

    @Test
    void ambiguousActualFillIsReportedAsLossAndNeverRefunded() {
        var from = new Tanks(1, 100).put(0, SALT_WATER);
        Tanks to = new Tanks(1, 100) {
            @Override public int fill(Fluid stack, boolean simulate) {
                if (simulate) return super.fill(stack, true);
                super.fill(stack.withAmount(30), false);
                throw new IllegalStateException("Target changed before reporting acceptance");
            }
        };

        assertEquals(new FluidTransfer.Result(UNAVAILABLE, 0, 0, 100, 0), transfer(from, to, 100));
        assertEquals(EMPTY_STACK, from.contents.getFirst());
        assertEquals(SALT_WATER.withAmount(30), to.contents.getFirst());
    }

    @Test
    void impossibleCommitCountDoesNotTriggerARefund() {
        var from = new Tanks(1, 100).put(0, SALT_WATER);
        Tanks to = new Tanks(1, 100) {
            @Override public int fill(Fluid stack, boolean simulate) {
                if (simulate) return super.fill(stack, true);
                super.fill(stack.withAmount(30), false);
                return -1;
            }
        };

        assertEquals(new FluidTransfer.Result(UNAVAILABLE, 0, 0, 100, 0), transfer(from, to, 100));
        assertEquals(EMPTY_STACK, from.contents.getFirst());
        assertEquals(SALT_WATER.withAmount(30), to.contents.getFirst());
    }

    @Test
    void actualRefusalRefundsEverythingAndDoesNotTryAnotherCommit() {
        var from = new Tanks(2, 100).put(0, WATER).put(1, LAVA);
        var to = new Tanks(1, 100);
        to.actualFillLimit = 0;

        assertEquals(new FluidTransfer.Result(BLOCKED, 0, 100, 0, 1), transfer(from, to, 100));
        assertEquals(List.of(WATER, LAVA), from.contents);
        assertEquals(EMPTY_STACK, to.contents.getFirst());
    }

    @Test
    void anEmptyActualDrainStopsTheCommitAndAdvancesTheCursor() {
        Tanks from = new Tanks(2, 100) {
            @Override
            public Fluid drainTank(int tank, Fluid request, boolean simulate) {
                return !simulate && request.sameFluid(WATER) ? EMPTY_STACK : super.drainTank(tank, request, simulate);
            }
        };
        from.put(0, WATER).put(1, LAVA);
        var to = new Tanks(1, 100);

        assertEquals(new FluidTransfer.Result(EMPTY, 0, 0, 0, 1), transfer(from, to, 100));
        assertEquals(List.of(WATER, LAVA), from.contents);
        assertEquals(EMPTY_STACK, to.contents.getFirst());
    }

    @Test
    void actualDrainWithDifferentComponentsIsRefundedToTheSelectedTankInsteadOfDelivered() {
        Tanks from = new Tanks(2, 100) {
            @Override
            public Fluid drainTank(int tank, Fluid request, boolean simulate) {
                var read = super.drainTank(tank, request, simulate);
                return simulate ? read : SALT_WATER.withAmount(read.amount());
            }
        };
        from.put(0, WATER);
        var to = new Tanks(1, 100);

        assertEquals(new FluidTransfer.Result(UNAVAILABLE, 0, 100, 0, 1), transfer(from, to, 100));
        assertEquals(List.of(SALT_WATER, EMPTY_STACK), from.contents);
        assertEquals(EMPTY_STACK, to.contents.getFirst());
    }

    @Test
    void unknownWholeBankNeverAllowsACommitForAnyThresholdModeOrUnit() {
        for (var unit : ThresholdRule.Unit.values()) {
            var from = new Tanks(4096, 100).put(0, WATER);
            var to = new Tanks(4096, 100).put(4095, LAVA);
            for (var mode : List.of(TARGET_BELOW, SOURCE_ABOVE)) {
                assertEquals(UNAVAILABLE, threshold(from, to, new ThresholdRule(mode, unit, 50)).status());
                assertEquals(WATER, from.contents.getFirst());
                assertEquals(LAVA, to.contents.getLast());
                assertEquals(0, to.reads, "a scan window is never treated as a whole-bank amount");
            }
        }
    }

    @Test
    void aContinuallyWritableFirstTankDoesNotHideTheLastReceiverTank() {
        var from = new Tanks(1, 100);
        Tanks to = new Tanks(4096, 100) {
            @Override public int fillTank(int tank, Fluid stack, boolean simulate) {
                return tank == 0 || tank == 4095 ? super.fillTank(tank, stack, simulate) : 0;
            }
        };
        var cursor = new FluidTransfer.TargetCursor<Fluid>();
        int sourceTank = 0;
        for (int turn = 0; turn < 66 && to.contents.getLast().amount() == 0; turn++) {
            from.put(0, WATER);
            to.put(0, EMPTY_STACK);
            int reads = to.reads;
            var result = FluidTransfer.step(from, to, STACKS, 50, null, sourceTank, ThresholdRule.NONE, cursor);
            assertTrue(to.reads - reads <= 64);
            sourceTank = result.nextSourceTank();
        }
        assertEquals(WATER.withAmount(50), to.contents.getLast());
        assertEquals(WATER.withAmount(50), from.contents.getFirst());
    }

    @Test
    void unreadableActualComponentsDoNotStrandTheDrainedAmount() {
        Tanks from = new Tanks(1, 100) {
            @Override public Fluid drain(Fluid request, boolean simulate) {
                return super.drain(simulate ? request : request.withAmount(40), simulate);
            }
        };
        from.put(0, WATER);
        var to = new Tanks(1, 100);
        var ops = new FluidTransfer.StackOps<Fluid>() {
            @Override public int amount(Fluid stack) { return stack.amount(); }
            @Override public Fluid withAmount(Fluid stack, int amount) { return stack.withAmount(amount); }
            @Override public boolean sameFluid(Fluid a, Fluid b) {
                if (b.amount() == 40) throw new IllegalStateException("Broken component comparator");
                return a.sameFluid(b);
            }
        };
        var result = FluidTransfer.step(from, to, ops, 50, null, 0);
        assertEquals(new FluidTransfer.Result(UNAVAILABLE, 0, 40, 0, 0), result);
        assertEquals(WATER, from.contents.getFirst());
        assertEquals(EMPTY_STACK, to.contents.getFirst());
    }

    @Test
    void anOverreportedDrainCannotCreateFluidThroughARefund() {
        Tanks from = new Tanks(1, 100) {
            @Override public Fluid drain(Fluid request, boolean simulate) {
                var actual = super.drain(request, simulate);
                return simulate ? actual : actual.withAmount(actual.amount() + 7);
            }
        };
        from.put(0, WATER);
        var to = new Tanks(1, 100);
        assertEquals(new FluidTransfer.Result(UNAVAILABLE, 0, 0, 50, 0), transfer(from, to, 50));
        assertEquals(WATER.withAmount(50), from.contents.getFirst());
        assertEquals(EMPTY_STACK, to.contents.getFirst());
    }

    @Test
    void aHandlerCannotTransferToItself() {
        var tanks = new Tanks(1, 100).put(0, WATER);

        assertEquals(new FluidTransfer.Result(UNAVAILABLE, 0, 0, 0, 0), transfer(tanks, tanks, 100));
        assertEquals(0, tanks.reads);
        assertEquals(WATER, tanks.contents.getFirst());
    }

    private static FluidTransfer.Result transfer(Tanks source, Tanks target, int budget) {
        return step(source, target, budget, null, 0);
    }

    private static FluidTransfer.Result threshold(Tanks source, Tanks target, ThresholdRule rule) {
        return FluidTransfer.step(source, target, STACKS, 100, null, 0, rule);
    }

    private static FluidTransfer.Result step(Tanks source, Tanks target, int budget, Predicate<Fluid> filter, int start) {
        return FluidTransfer.step(source, target, STACKS, budget, filter, start);
    }

    private record Fluid(String id, String components, int amount) {
        Fluid withAmount(int amount) {
            return amount <= 0 ? EMPTY_STACK : new Fluid(id, components, amount);
        }

        boolean sameFluid(Fluid other) {
            return id.equals(other.id) && components.equals(other.components);
        }
    }

    private static final FluidTransfer.StackOps<Fluid> STACKS = new FluidTransfer.StackOps<>() {
        @Override public int amount(Fluid stack) { return stack.amount(); }
        @Override public Fluid withAmount(Fluid stack, int amount) { return stack.withAmount(amount); }
        @Override public boolean sameFluid(Fluid a, Fluid b) { return a.sameFluid(b); }
    };

    private static class MutableTank implements FluidTransfer.Handler<AtomicReference<Fluid>> {
        Fluid stored;

        MutableTank(Fluid stored) { this.stored = stored; }
        @Override public int tanks() { return 1; }
        @Override public int tankCapacity(int tank) { return 100; }
        @Override public AtomicReference<Fluid> fluidInTank(int tank) { return new AtomicReference<>(stored); }
        @Override public AtomicReference<Fluid> drain(AtomicReference<Fluid> request, boolean simulate) {
            int taken = stored.sameFluid(request.get()) ? Math.min(stored.amount(), request.get().amount()) : 0;
            var result = stored.withAmount(taken);
            if (!simulate) stored = stored.withAmount(stored.amount() - taken);
            return new AtomicReference<>(result);
        }
        @Override public int fill(AtomicReference<Fluid> stack, boolean simulate) {
            if (stored.amount() != 0 && !stored.sameFluid(stack.get())) return 0;
            int accepted = Math.min(100 - stored.amount(), stack.get().amount());
            if (!simulate) stored = stack.get().withAmount(stored.amount() + accepted);
            return accepted;
        }
    }

    private static class Tanks implements FluidTransfer.Handler<Fluid> {
        private final List<Fluid> contents;
        private final int capacity;
        private int reads;
        private int actualFillLimit = Integer.MAX_VALUE;
        private boolean canDrain = true;
        private Predicate<Fluid> accepts = fluid -> true;

        private Tanks(int size, int capacity) {
            contents = new ArrayList<>(Collections.nCopies(size, EMPTY_STACK));
            this.capacity = capacity;
        }

        private Tanks put(int tank, Fluid stack) {
            contents.set(tank, stack);
            return this;
        }

        @Override public int tanks() { return contents.size(); }
        @Override public int tankCapacity(int tank) { return capacity; }
        @Override public boolean indexed() { return contents.size() > 1; }

        @Override
        public Fluid fluidInTank(int tank) {
            reads++;
            return contents.get(tank);
        }

        @Override
        public Fluid drainTank(int tank, Fluid request, boolean simulate) {
            if (!canDrain) return EMPTY_STACK;
            var fluid = contents.get(tank);
            if (!fluid.sameFluid(request)) return EMPTY_STACK;
            int drained = Math.min(fluid.amount(), request.amount());
            if (!simulate) contents.set(tank, fluid.withAmount(fluid.amount() - drained));
            return request.withAmount(drained);
        }

        @Override
        public int fillTank(int tank, Fluid stack, boolean simulate) {
            if (!accepts.test(stack)) return 0;
            int limit = simulate ? stack.amount() : Math.min(stack.amount(), actualFillLimit);
            var fluid = contents.get(tank);
            if (fluid.amount() > 0 && !fluid.sameFluid(stack)) return 0;
            int filled = Math.min(capacity - fluid.amount(), limit);
            if (!simulate) contents.set(tank, stack.withAmount(fluid.amount() + filled));
            return filled;
        }

        @Override
        public Fluid drain(Fluid request, boolean simulate) {
            if (indexed()) return fail("An indexed port cannot use aggregate extraction");
            return drainTank(0, request, simulate);
        }

        @Override
        public int fill(Fluid stack, boolean simulate) {
            if (indexed()) return fail("An indexed port cannot use aggregate insertion");
            return fillTank(0, stack, simulate);
        }
    }
}
