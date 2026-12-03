package dev.autoui.logistics.dag;

import org.junit.jupiter.api.Test;

import static dev.autoui.logistics.dag.ThresholdRule.Mode.*;
import static dev.autoui.logistics.dag.ThresholdRule.Unit.*;
import static org.junit.jupiter.api.Assertions.*;

class ThresholdRuleTest {
    @Test
    void roundsTargetLimitsDownAndSourceReservesUp() {
        assertEquals(1, new ThresholdRule(TARGET_BELOW, PERCENT, 50).clip(8, 3, 9));
        assertEquals(3, new ThresholdRule(SOURCE_ABOVE, PERCENT, 50).clip(8, 8, 9));
        assertEquals(0, new ThresholdRule(TARGET_BELOW, PERCENT, 50).clip(8, 4, 9));
        assertEquals(0, new ThresholdRule(SOURCE_ABOVE, PERCENT, 50).clip(8, 5, 9));
    }

    @Test
    void absoluteRulesDoNotGuessCapacityAndPercentArithmeticStaysWide() {
        assertEquals(3, new ThresholdRule(TARGET_BELOW, ABSOLUTE, 12).clip(8, 9, -1));
        assertEquals(7, new ThresholdRule(SOURCE_ABOVE, ABSOLUTE, 0).clip(8, 7, -1));
        assertEquals(-1, new ThresholdRule(TARGET_BELOW, PERCENT, 50).clip(8, 9, 0));
        assertEquals(3, new ThresholdRule(TARGET_BELOW, PERCENT, 50).clip(8, 2_147_483_644L, 4_294_967_295L));
        assertEquals(1, new ThresholdRule(SOURCE_ABOVE, PERCENT, 99).clip(8, 9_131_138_316_486_228_050L, Long.MAX_VALUE));
    }

    @Test
    void rejectsAmbiguousOrOutOfRangeRules() {
        assertAll(
                () -> assertThrows(IllegalArgumentException.class, () -> new ThresholdRule(NONE, PERCENT, 5)),
                () -> assertThrows(IllegalArgumentException.class, () -> new ThresholdRule(NONE, ABSOLUTE, 1)),
                () -> assertThrows(IllegalArgumentException.class, () -> new ThresholdRule(TARGET_BELOW, PERCENT, 0)),
                () -> assertThrows(IllegalArgumentException.class, () -> new ThresholdRule(SOURCE_ABOVE, PERCENT, 100)),
                () -> assertThrows(IllegalArgumentException.class, () -> new ThresholdRule(TARGET_BELOW, ABSOLUTE, -1)),
                () -> assertThrows(IllegalArgumentException.class, () -> new ThresholdRule(null, ABSOLUTE, 5)));
    }
}
