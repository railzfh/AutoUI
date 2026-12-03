package dev.autoui.logistics.telemetry;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ThroughputTrackerTest {
    private final ThroughputTracker tracker = new ThroughputTracker();

    @Test
    void returnsZeroRatesAndUnknownIdleWhenNothingHasMoved() {
        assertEquals(0, tracker.totalMovedInWindow(10));
        assertEquals(0.0, tracker.itemsPerMinute(10));
        assertEquals(0.0, tracker.itemsPerSecond(10));
        assertEquals(-1, tracker.ticksSinceLastMove(10));
    }

    @Test
    void accumulatesMultipleMovesInTheSameTickAtAFullWindowRate() {
        tracker.record(10, 24);
        tracker.record(10, 36);
        tracker.record(15, 30);

        assertEquals(90, tracker.totalMovedInWindow(20));
        assertEquals(90.0, tracker.itemsPerMinute(20));
        assertEquals(1.5, tracker.itemsPerSecond(20));
        assertEquals(5, tracker.ticksSinceLastMove(20));
    }

    @Test
    void ignoresNonPositiveMovesWithoutRefreshingIdleTime() {
        tracker.record(100, 7);
        tracker.record(110, 0);
        tracker.record(120, -25);

        assertEquals(7, tracker.totalMovedInWindow(120));
        assertEquals(20, tracker.ticksSinceLastMove(120));
    }

    @Test
    void dropsIndividualTicksAtTheExactWindowBoundary() {
        tracker.record(100, 5);
        tracker.record(101, 7);

        assertEquals(12, tracker.totalMovedInWindow(1_299));
        assertEquals(7, tracker.totalMovedInWindow(1_300));
        assertEquals(0, tracker.totalMovedInWindow(1_301));
        assertEquals(1_200, tracker.ticksSinceLastMove(1_301));
    }

    @Test
    void overwritesExpiredRingSlotsWithoutDiscardingNewerSlots() {
        tracker.record(0, 5);
        tracker.record(1, 7);
        tracker.record(1_200, 11);
        assertEquals(18, tracker.totalMovedInWindow(1_200));

        tracker.record(1_201, 13);
        assertEquals(24, tracker.totalMovedInWindow(1_201));
    }

    @Test
    void largeForwardJumpEmptiesTheWindowButKeepsLastMovementTick() {
        tracker.record(20, 9);

        assertEquals(0, tracker.totalMovedInWindow(10_000_000));
        assertEquals(9_999_980, tracker.ticksSinceLastMove(10_000_000));
        tracker.record(10_000_000, 1);
        assertEquals(1, tracker.totalMovedInWindow(10_000_000));
        assertEquals(0, tracker.ticksSinceLastMove(10_000_000));
    }

    @Test
    void backwardsQueryDiscardsTheLaterEpochAndLastMovementTick() {
        tracker.record(500, 80);
        tracker.totalMovedInWindow(550);

        assertEquals(0, tracker.totalMovedInWindow(549));
        assertEquals(-1, tracker.ticksSinceLastMove(549));
        tracker.record(549, 4);
        assertEquals(4, tracker.totalMovedInWindow(550));
    }

    @Test
    void backwardsRecordStartsTheNewEpochWithThatMove() {
        tracker.record(500, 80);
        tracker.record(40, 6);

        assertEquals(6, tracker.totalMovedInWindow(41));
        assertEquals(1, tracker.ticksSinceLastMove(41));
    }

    @Test
    void handlesSignedTickExtremesWithoutWrappingElapsedTime() {
        tracker.record(Long.MIN_VALUE, 3);
        tracker.record(Long.MIN_VALUE + 1, 4);
        assertEquals(7, tracker.totalMovedInWindow(Long.MIN_VALUE + 1));

        assertEquals(0, tracker.totalMovedInWindow(Long.MAX_VALUE));
        assertEquals(Long.MAX_VALUE, tracker.ticksSinceLastMove(Long.MAX_VALUE));
        tracker.record(Long.MAX_VALUE, 6);
        assertEquals(6, tracker.totalMovedInWindow(Long.MAX_VALUE));

        assertEquals(-1, tracker.ticksSinceLastMove(Long.MIN_VALUE));
    }

    @Test
    void accumulatesBeyondIntegerRangeWithoutOverflowBeforeComputingRates() {
        tracker.record(0, Integer.MAX_VALUE);
        tracker.record(0, Integer.MAX_VALUE);
        tracker.record(1, Integer.MAX_VALUE);

        assertEquals(6_442_450_941L, tracker.totalMovedInWindow(1));
        assertEquals(6_442_450_941.0, tracker.itemsPerMinute(1));
        assertEquals(107_374_182.35, tracker.itemsPerSecond(1), 1e-6);
        assertEquals(2_147_483_647L, tracker.totalMovedInWindow(1_200));
    }

    @Test
    void customWindowExpiresAndNormalizesUsingItsTickLength() {
        var shortWindow = new ThroughputTracker(40);
        shortWindow.record(0, 600);
        shortWindow.record(5, 200);
        shortWindow.record(6, -1);

        assertEquals(24_000.0, shortWindow.itemsPerMinute(39));
        assertEquals(400.0, shortWindow.itemsPerSecond(39));
        assertEquals(34, shortWindow.ticksSinceLastMove(39));
        assertEquals(100.0, shortWindow.itemsPerSecond(40));
        assertEquals(0, shortWindow.totalMovedInWindow(45));
    }

    @Test
    void rejectsNonPositiveWindowLength() {
        assertThrows(IllegalArgumentException.class, () -> new ThroughputTracker(0));
        assertThrows(IllegalArgumentException.class, () -> new ThroughputTracker(-1));
    }

    @Test
    void resetClearsHistoryAndAcceptsMovesAtAnEarlierTick() {
        tracker.record(90, 10);
        tracker.reset();
        assertEquals(0, tracker.totalMovedInWindow(5));
        assertEquals(-1, tracker.ticksSinceLastMove(5));
        tracker.record(5, 2);
        assertEquals(2, tracker.totalMovedInWindow(5));
    }

    @Nested
    class LineRates {
        private final LineTelemetry line = new LineTelemetry();

        @Test
        void keepsTheTwoRatesSeparateAndUsesTheMostRecentMoveForIdle() {
            assertEquals(new LineTelemetry.RateSnapshot(0.0, 0.0, -1), line.snapshot(0));
            line.recordFeed(10, 70);
            assertEquals(new LineTelemetry.RateSnapshot(70.0, 0.0, 10), line.snapshot(20));
            line.recordOutput(25, 40);

            assertEquals(new LineTelemetry.RateSnapshot(70.0, 40.0, 5), line.snapshot(30));
            assertEquals(new LineTelemetry.RateSnapshot(0.0, 40.0, 1_185), line.snapshot(1_210));
        }

        @Test
        void bothLegsResetOnClockRewindEvenWhenOnlyOneLegRecords() {
            line.recordOutput(10, 40);
            line.recordFeed(100, 70);
            line.recordFeed(50, 5);

            assertEquals(new LineTelemetry.RateSnapshot(5.0, 0.0, 1), line.snapshot(51));
        }

        @Test
        void clampsLargeIdleAgesAndResetsBothLegs() {
            line.recordFeed(1, 70);
            line.recordOutput(2, 40);
            assertEquals(new LineTelemetry.RateSnapshot(0.0, 0.0, Integer.MAX_VALUE),
                    line.snapshot(Long.MAX_VALUE));
            line.reset();
            assertEquals(new LineTelemetry.RateSnapshot(0.0, 0.0, -1), line.snapshot(Long.MAX_VALUE));
        }
    }
}
