package dev.autoui.logistics;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FactoryBalanceTest {
    @Test
    void unconfiguredFactoryKeepsOldCadenceThroughputRangeAndZeroPowerCost() {
        var rules = FactoryBalance.DEFAULT;
        assertEquals(20, rules.speedTicks(0));
        assertEquals(1, rules.throughputMultiplier(0));
        assertEquals(16, rules.arrayMembers(0));
        assertEquals(16, rules.radius(0));
        assertFalse(rules.powerEnabled());
        assertEquals(4, rules.speedTicks(4));
        assertEquals(8, rules.throughputMultiplier(3));
        assertEquals(64, rules.arrayMembers(3));
        assertEquals(64, rules.radius(2));
        assertThrows(IndexOutOfBoundsException.class, () -> rules.speedCost(4));
    }

    @Test
    void packOverridesAreClampedMonotonicAndDetachedFromMutableInput() {
        var radii = new ArrayList<>(List.of(12, 6, Integer.MAX_VALUE));
        var balance = new FactoryBalance(List.of(10, 30, 5, 2, -1), List.of(1, 4, 2, 100),
                List.of(8, 32, 12, Integer.MAX_VALUE), radii, List.of(0, 2, 1, 9999),
                List.of(1, 2, 3), List.of(1, 2, 3), true, -1, -1, 5, 2);
        radii.set(0, 44);
        assertEquals(List.of(12, 12, 64), balance.radii());
        assertEquals(List.of(10, 10, 5, 2, 2), balance.intervals());
        assertEquals(List.of(1, 4, 4, 16), balance.multipliers());
        assertEquals(List.of(8, 32, 32, 64), balance.members());
        assertEquals(1, balance.speedCost(0));
        assertEquals(2304, balance.speedCost(3));
        assertTrue(balance.capacityFe() > 0);
        assertEquals(0, balance.idleFe());
        assertThrows(UnsupportedOperationException.class, () -> balance.radii().set(0, 1));
    }
}
