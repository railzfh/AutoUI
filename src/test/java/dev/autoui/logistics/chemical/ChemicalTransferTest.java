package dev.autoui.logistics.chemical;

import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.media.MediaTransferStatus;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static dev.autoui.logistics.dag.ThresholdRule.Mode.SOURCE_ABOVE;
import static dev.autoui.logistics.dag.ThresholdRule.Mode.TARGET_BELOW;
import static dev.autoui.logistics.dag.ThresholdRule.Unit.ABSOLUTE;
import static dev.autoui.logistics.dag.ThresholdRule.Unit.PERCENT;
import static org.junit.jupiter.api.Assertions.*;

class ChemicalTransferTest {
    private static final ResourceLocation OXYGEN = ResourceLocation.parse("mekanism:oxygen");
    private static final ResourceLocation HYDROGEN = ResourceLocation.parse("mekanism:hydrogen");

    @Test
    void partialExecutionRefundsToTheExactTankWithoutNarrowingAmounts() {
        var from = new Tanks(2, 9_000_000_000L);
        var to = new Tanks(2, 8_000_000_000L);
        from.set(0, HYDROGEN, 1);
        from.set(1, OXYGEN, 7_000_000_000L);
        to.set(0, HYDROGEN, 8_000_000_000L);
        to.insertLimit = 2_500_000_000L;

        var result = step(from, to, 4_000_000_000L, new ChemicalTransfer.Cursor(), ThresholdRule.NONE);

        assertEquals(2_500_000_000L, result.moved());
        assertEquals(1_500_000_000L, result.returned());
        assertEquals(0, result.lost());
        assertEquals(1, from.amount(0));
        assertEquals(4_500_000_000L, from.amount(1));
        assertEquals(8_000_000_000L, to.amount(0));
        assertEquals(2_500_000_000L, to.amount(1));
    }

    @Test
    void aThrowAfterDeliveryDoesNotTriggerAnotherWriteOrRefund() {
        var from = new Tanks(1, 100);
        var to = new Tanks(1, 100);
        from.set(0, OXYGEN, 100);
        to.throwAfterInsert = true;

        var result = step(from, to, 50, new ChemicalTransfer.Cursor(), ThresholdRule.NONE);

        assertEquals(MediaTransferStatus.UNAVAILABLE, result.status());
        assertEquals(0, result.moved());
        assertEquals(0, result.returned());
        assertEquals(50, result.lost());
        assertEquals(50, from.amount(0));
        assertEquals(50, to.amount(0));
        assertEquals(0, from.executedInserts);
        assertEquals(1, to.executedInserts);
    }

    @Test
    void aMalformedDeliveryRemainderIsNotRefunded() {
        var from = new Tanks(1, 100);
        var to = new Tanks(1, 100);
        from.set(0, OXYGEN, 100);
        to.wrongRemainder = true;

        var result = step(from, to, 50, new ChemicalTransfer.Cursor(), ThresholdRule.NONE);

        assertEquals(MediaTransferStatus.UNAVAILABLE, result.status());
        assertEquals(50, result.lost());
        assertEquals(0, from.executedInserts);
        assertEquals(50, from.amount(0));
        assertEquals(50, to.amount(0));
    }

    @Test
    void anExtractThatClaimsMoreThanRequestedDoesNotCauseAnInventedRefund() {
        var from = new Tanks(1, 100);
        var to = new Tanks(1, 100);
        from.set(0, OXYGEN, 100);
        from.overreportExtract = true;

        var result = step(from, to, 50, new ChemicalTransfer.Cursor(), ThresholdRule.NONE);

        assertEquals(MediaTransferStatus.UNAVAILABLE, result.status());
        assertEquals(50, result.lost());
        assertEquals(0, from.executedInserts);
        assertEquals(0, to.executedInserts);
    }

    @Test
    void shortRefundReportsOnlyTheUnrecoveredAmount() {
        var from = new Tanks(1, 100);
        var to = new Tanks(1, 100);
        from.set(0, OXYGEN, 100);
        from.insertLimit = 5;
        to.insertLimit = 30;

        var result = step(from, to, 50, new ChemicalTransfer.Cursor(), ThresholdRule.NONE);

        assertEquals(30, result.moved());
        assertEquals(5, result.returned());
        assertEquals(15, result.lost());
        assertEquals(50, result.moved() + result.returned() + result.lost());
        assertEquals(55, from.amount(0));
        assertEquals(30, to.amount(0));
    }

    @Test
    void boundedWindowsReachLateTanksAndDoNotDeclareUnseenStockIdle() {
        var from = new Tanks(3_001, 100);
        var to = new Tanks(4_001, 100);
        from.set(3_000, OXYGEN, 100);
        to.acceptOnly = 4_000;
        var cursor = new ChemicalTransfer.Cursor();

        var first = step(from, to, 50, cursor, ThresholdRule.NONE);
        assertTrue(first.unobserved());
        assertEquals(0, first.moved());
        assertEquals(0, to.contentReads);
        boolean moved = false;
        for (int attempt = 0; attempt < 150 && !moved; attempt++) {
            from.resetReads();
            to.resetReads();
            var result = step(from, to, 50, cursor, ThresholdRule.NONE);
            assertTrue(from.contentReads <= 64);
            assertTrue(to.contentReads <= 64);
            assertTrue(to.capacityReads <= 64);
            assertTrue(to.simulatedInserts <= 64);
            moved = result.moved() > 0;
        }
        assertTrue(moved);
        assertEquals(50, from.amount(3_000));
        assertEquals(50, to.amount(4_000));
    }

    @Test
    void aFullLargeSourceSweepCanProveStarvationOrBackpressure() {
        for (var expected : new MediaTransferStatus[]{MediaTransferStatus.EMPTY, MediaTransferStatus.BLOCKED}) {
            var from = new Tanks(4096, 100);
            if (expected == MediaTransferStatus.BLOCKED) from.set(0, OXYGEN, 100);
            var to = new Tanks(1, 100);
            to.set(0, OXYGEN, 100);
            var cursor = new ChemicalTransfer.Cursor();
            boolean completed = false;
            for (int turn = 0; turn < 65 && !completed; turn++) {
                int reads = from.contentReads;
                var result = step(from, to, 50, cursor, ThresholdRule.NONE);
                assertTrue(from.contentReads - reads <= 64, "source probe budget");
                assertEquals(from.contentReads < 4096, result.unobserved(), "source sweep at turn " + (turn + 1));
                assertEquals(0, result.moved());
                completed = !result.unobserved();
                if (completed) assertEquals(expected, result.status());
            }
            assertTrue(completed);
            assertEquals(4096, from.contentReads);
            assertEquals(100, to.amount(0));
        }
    }

    @Test
    void openingAnotherReceiverTankInvalidatesEarlierBackpressure() {
        var from = new Tanks(65, 100);
        from.set(0, OXYGEN, 100);
        from.set(64, HYDROGEN, 100);
        var full = new Tanks(1, 100);
        full.set(0, OXYGEN, 100);
        var cursor = new ChemicalTransfer.Cursor();
        assertTrue(step(from, full, 50, cursor, ThresholdRule.NONE).unobserved());

        var expanded = new Tanks(2, 100);
        expanded.set(0, OXYGEN, 100);
        expanded.set(1, OXYGEN, 25);
        var next = ChemicalTransfer.step(from, () -> expanded, 50, stack -> true, cursor, ThresholdRule.NONE, source -> {});
        assertTrue(next.unobserved(), "the early oxygen tank was only checked against the old receiver shape");
        assertEquals(0, next.moved());
        assertEquals(50, step(from, expanded, 50, cursor, ThresholdRule.NONE).moved());
        assertEquals(75, expanded.amount(1));
    }

    @Test
    void provedPercentReserveRoundsUpWithLongCapacity() {
        var from = new Tanks(1, 6_000_000_001L);
        var to = new Tanks(1, 1_000);
        from.set(0, OXYGEN, 3_000_000_021L);

        var result = step(from, to, 100, new ChemicalTransfer.Cursor(), new ThresholdRule(SOURCE_ABOVE, PERCENT, 50));

        assertEquals(20, result.moved());
        assertEquals(3_000_000_001L, from.amount(0));
        assertEquals(1, from.contentReads);
        assertEquals(1, from.capacityReads);
    }

    @Test
    void aPartialOrOverflowingSnapshotCannotAuthorizeThresholdTransfer() {
        var from = new Tanks(1, 100);
        from.set(0, OXYGEN, 100);
        var huge = new Tanks(65, 100);
        huge.set(64, OXYGEN, 100);
        var overflow = new Tanks(2, Long.MAX_VALUE);
        var cursor = new ChemicalTransfer.Cursor();

        var missingTail = step(from, huge, 50, cursor, new ThresholdRule(TARGET_BELOW, ABSOLUTE, 25));
        var overflowingCapacity = step(from, overflow, 50, cursor, new ThresholdRule(TARGET_BELOW, PERCENT, 50));

        assertEquals(MediaTransferStatus.UNAVAILABLE, missingTail.status());
        assertEquals(MediaTransferStatus.UNAVAILABLE, overflowingCapacity.status());
        assertEquals(0, huge.contentReads);
        assertEquals(100, from.amount(0));
        assertEquals(0, from.executedExtracts);
    }

    @Test
    void aSourceAndTargetWithTheSameBackingNeverWrite() {
        var from = new Tanks(1, 100);
        from.set(0, OXYGEN, 100);
        var to = new Tanks(1, 100);
        to.backing = from.backing;

        var result = step(from, to, 50, new ChemicalTransfer.Cursor(), ThresholdRule.NONE);

        assertEquals(MediaTransferStatus.UNAVAILABLE, result.status());
        assertEquals(0, from.executedExtracts);
        assertEquals(0, to.executedInserts);
    }

    @Test
    void feedbackEligibilityChecksAPositiveTankAndItsKnownMaterialWithoutTransfers() {
        var from = new Tanks(1, 100);
        from.set(0, OXYGEN, 100);
        var target = new Tanks(1, 100);
        target.acceptOnly = 1;

        assertTrue(ChemicalStorage.present(target));
        assertFalse(ChemicalStorage.feedbackEligible(from, target, stack -> true));
        assertFalse(ChemicalStorage.present(new Tanks(2, 0)));
        assertEquals(0, from.executedExtracts);
        assertEquals(0, target.simulatedInserts);
        assertEquals(0, target.executedInserts);
    }

    private static ChemicalTransfer.Result step(Tanks from, Tanks to, long budget, ChemicalTransfer.Cursor cursor,
                                                ThresholdRule threshold) {
        return ChemicalTransfer.step(from, () -> to, budget, stack -> OXYGEN.equals(stack.id()), cursor, threshold, source -> {});
    }

    private static final class Tanks implements ChemicalPort {
        private final ChemicalStack[] tanks;
        private final long capacity;
        private int acceptOnly = -1;
        private int contentReads, capacityReads, simulatedInserts, executedInserts, executedExtracts;
        private Object backing = new Object();
        private long insertLimit = Long.MAX_VALUE;
        private boolean throwAfterInsert, wrongRemainder, overreportExtract;

        Tanks(int count, long capacity) {
            tanks = new ChemicalStack[count];
            Arrays.fill(tanks, ChemicalStack.EMPTY);
            this.capacity = capacity;
        }

        void set(int tank, ResourceLocation id, long amount) { tanks[tank] = new ChemicalStack(id, amount); }
        long amount(int tank) { return tanks[tank].amount(); }
        void resetReads() { contentReads = capacityReads = simulatedInserts = 0; }

        @Override public int tanks() { return tanks.length; }
        @Override public ChemicalStack contents(int tank) { contentReads++; return tanks[tank]; }
        @Override public long capacity(int tank) { capacityReads++; return capacity; }
        @Override public boolean accepts(int tank, ChemicalStack sample) { return acceptOnly < 0 || tank == acceptOnly; }
        @Override public Object backingIdentity() { return backing; }

        @Override
        public ChemicalStack extract(int tank, long requested, boolean simulate) {
            var stored = tanks[tank];
            long taken = Math.min(requested, stored.amount());
            if (!simulate) {
                executedExtracts++;
                tanks[tank] = stored.withAmount(stored.amount() - taken);
                if (overreportExtract) return stored.withAmount(taken + 1);
            }
            return stored.withAmount(taken);
        }

        @Override
        public ChemicalStack insert(int tank, ChemicalStack offer, boolean simulate) {
            var stored = tanks[tank];
            long accepted = acceptOnly >= 0 && tank != acceptOnly || !stored.isEmpty() && !stored.id().equals(offer.id())
                    ? 0 : Math.min(Math.min(offer.amount(), capacity - stored.amount()), simulate ? Long.MAX_VALUE : insertLimit);
            if (simulate) simulatedInserts++;
            else {
                executedInserts++;
                if (accepted > 0) tanks[tank] = offer.withAmount(stored.amount() + accepted);
                if (throwAfterInsert) throw new IllegalStateException("throw after mutable write");
                if (wrongRemainder) return new ChemicalStack(HYDROGEN, 1);
            }
            return offer.withAmount(offer.amount() - accepted);
        }
    }
}
