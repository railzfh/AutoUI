package dev.autoui.logistics.media;

import org.junit.jupiter.api.Test;

import static dev.autoui.logistics.media.MediaKind.ENERGY;
import static dev.autoui.logistics.media.MediaKind.FLUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MediaThroughputTrackerTest {
    @Test
    void measuresEnergyInFePerSecondOverTheDefaultWindow() {
        var tracker = new MediaThroughputTracker(ENERGY);
        tracker.record(10, 3000);
        tracker.record(10, 3000);
        tracker.record(11, 1200);

        assertEquals("FE/s", tracker.kind().rateUnit());
        assertEquals(120.0, tracker.unitsPerSecond(1_209));
        assertEquals(20.0, tracker.unitsPerSecond(1_210));
        assertEquals(0.0, tracker.unitsPerSecond(1_211));
    }

    @Test
    void measuresFluidInMbPerSecondUsingTheWholeWindow() {
        var tracker = new MediaThroughputTracker(FLUID, 40);
        tracker.record(0, 600);
        tracker.record(5, 200);
        tracker.record(6, -1);

        assertEquals("mB/s", tracker.kind().rateUnit());
        assertEquals(400.0, tracker.unitsPerSecond(39));
        assertEquals(34, tracker.ticksSinceLastMove(39));
        assertEquals(100.0, tracker.unitsPerSecond(40));
        assertEquals(0.0, tracker.unitsPerSecond(45));
    }

    @Test
    void aBackwardsTickDropsTheOldEpochAndResetClearsTheNewOne() {
        var tracker = new MediaThroughputTracker(FLUID, 20);
        tracker.record(120, 80);
        tracker.totalMovedInWindow(125);

        assertEquals(0, tracker.totalMovedInWindow(124));
        assertEquals(-1, tracker.ticksSinceLastMove(124));
        tracker.record(124, 40);
        assertEquals(40.0, tracker.unitsPerSecond(125));
        tracker.reset();
        assertEquals(0, tracker.totalMovedInWindow(5));
        assertEquals(-1, tracker.ticksSinceLastMove(5));
    }

    @Test
    void longSilenceExpiresMovementEvenWhenTickSubtractionOverflows() {
        var tracker = new MediaThroughputTracker(ENERGY);
        tracker.record(Long.MIN_VALUE, 4096);

        assertEquals(0.0, tracker.unitsPerSecond(Long.MAX_VALUE));
        assertEquals(Long.MAX_VALUE, tracker.ticksSinceLastMove(Long.MAX_VALUE));
    }

    @Test
    void largeTotalsDoNotOverflowOrLeaveUnexpiredAmountsBehind() {
        var tracker = new MediaThroughputTracker(ENERGY, 20);
        tracker.record(0, Integer.MAX_VALUE);
        tracker.record(0, Integer.MAX_VALUE);
        tracker.record(1, Integer.MAX_VALUE);

        assertEquals(6_442_450_941L, tracker.totalMovedInWindow(1));
        assertEquals(6_442_450_941.0, tracker.unitsPerSecond(1));
        assertEquals(2_147_483_647L, tracker.totalMovedInWindow(20));
    }

    @Test
    void rejectsNonPositiveWindowLengths() {
        assertThrows(IllegalArgumentException.class, () -> new MediaThroughputTracker(ENERGY, 0));
    }
}
