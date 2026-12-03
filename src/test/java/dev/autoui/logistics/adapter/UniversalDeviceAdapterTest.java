package dev.autoui.logistics.adapter;

import dev.autoui.logistics.adapter.UniversalDeviceAdapter.AmountPair;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.ProbeResult;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.SlotIsolation;
import dev.autoui.logistics.model.Availability;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class UniversalDeviceAdapterTest {
    @Test
    void aggregatesMultiTankFluidsWithoutOverflowAndRejectsInvalidReadings() {
        var fluid = UniversalDeviceAdapter.summarizeTanks(2, i -> 1_500_000_000L, i -> 2_000_000_000L);
        assertEquals(new AmountPair(3_000_000_000L, 4_000_000_000L), fluid);
        var badTank = UniversalDeviceAdapter.summarizeTanks(2, i -> i == 1 ? -1L : 100L, i -> 1000L);
        assertEquals(new AmountPair(-1, -1), badTank);
        assertEquals(new AmountPair(-1, -1), UniversalDeviceAdapter.summarizeTanks(0, i -> 0, i -> 0));
    }

    @Test
    void largeTankMetricsRemainUnknownWithoutAnExhaustiveProbe() {
        assertEquals(new AmountPair(-1, -1), UniversalDeviceAdapter.summarizeTanks(8192,
                i -> fail("Cannot count a bank this large"), i -> fail("Cannot count a bank this large")));
    }

    @Test
    void distinguishesGenuineZeroEnergyFromUnknown() {
        assertEquals(new AmountPair(0, 1000), UniversalDeviceAdapter.summarizeEnergyAmounts(0, 1000));
        assertEquals(new AmountPair(500, 1000), UniversalDeviceAdapter.summarizeEnergyAmounts(500, 1000));
        assertEquals(new AmountPair(-1, -1), UniversalDeviceAdapter.summarizeEnergyAmounts(-1, 1000));
    }

    @Test
    void slotIsolationEnforcesFurnaceSlotBoundariesAndDirectionGuards() {
        var furnaceIn = new SlotIsolation(0, true, false);
        assertEquals(0, furnaceIn.mapSlot(0));
        assertEquals(-1, furnaceIn.mapSlot(1));
        assertTrue(furnaceIn.canInsert(0));
        assertFalse(furnaceIn.canInsert(1));
        assertFalse(furnaceIn.canExtract(0));
        assertThrows(IllegalArgumentException.class, () -> furnaceIn.validateBackingSlots(0));

        var furnaceOut = new SlotIsolation(1, false, true);
        assertEquals(1, furnaceOut.mapSlot(0));
        assertEquals(-1, furnaceOut.mapSlot(1));
        assertFalse(furnaceOut.canInsert(0));
        assertTrue(furnaceOut.canExtract(0));
        assertFalse(furnaceOut.canExtract(1));
        assertThrows(IllegalArgumentException.class, () -> furnaceOut.validateBackingSlots(1));
    }

    @Test
    void probeResultReportsAvailabilityAccurately() {
        assertFalse(new ProbeResult<String>(Availability.MISSING, null).isAvailable());
        assertFalse(new ProbeResult<>(Availability.UNLOADED, "ignored").isAvailable());
        assertTrue(new ProbeResult<>(Availability.AVAILABLE, "ok").isAvailable());
    }
}
