package dev.autoui.logistics;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ControllerRangeTest {
    @Test
    void includesFacesEdgesAndOppositeCornersButRejectsEachAxisOutside() {
        var host = new BlockPos(-100, 100, 250);

        assertTrue(ControllerAccess.inRange(host, host.offset(16, 0, 0), 16));
        assertTrue(ControllerAccess.inRange(host, host.offset(16, -16, 0), 16));
        assertTrue(ControllerAccess.inRange(host, host.offset(-16, 16, -16), 16));
        assertTrue(ControllerAccess.inRange(host, host.offset(16, -16, 16), 16));
        assertFalse(ControllerAccess.inRange(host, host.offset(17, 0, 0), 16));
        assertFalse(ControllerAccess.inRange(host, host.offset(0, -17, 0), 16));
        assertFalse(ControllerAccess.inRange(host, host.offset(0, 0, 17), 16));
    }

    @Test
    void fullIntegerAxisDifferenceCannotWrapIntoTheCube() {
        var min = new BlockPos(Integer.MIN_VALUE, 0, 0);
        var max = new BlockPos(Integer.MAX_VALUE, 0, 0);

        assertFalse(ControllerAccess.inRange(min, max, 16));
        assertFalse(ControllerAccess.inRange(max, min, 16));
        assertTrue(ControllerAccess.inRange(min, new BlockPos(Integer.MIN_VALUE + 16, 16, -16), 16));
    }
}
