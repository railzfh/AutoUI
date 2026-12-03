package dev.autoui.logistics.adapter;

import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.LiveLineNetwork.MachineState;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.CookingRecipeKind;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.ProbeResult;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.SlotIsolation;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.*;

class UniversalDeviceAdapterTest {

    @Test
    void distinguishesZeroReadingsFromUnknownTelemetry() {
        var unknown = DeviceTelemetry.UNKNOWN;
        assertTrue(unknown.isFullyUnknown());
        assertFalse(unknown.hasInventory());
        assertFalse(unknown.hasEnergy());
        assertFalse(unknown.hasFluid());
        assertEquals(OptionalDouble.empty(), unknown.inventoryFillRatio());
        assertEquals(OptionalDouble.empty(), unknown.energyFillRatio());
        assertEquals(OptionalDouble.empty(), unknown.fluidFillRatio());
        assertEquals(-1, unknown.inventoryFillPercent());
        assertEquals(-1, unknown.energyFillPercent());
        assertEquals(-1, unknown.fluidFillPercent());

        var genuineZeros = new DeviceTelemetry(0, 54, 0L, 100_000L, 0L, 16_000L);
        assertFalse(genuineZeros.isFullyUnknown());
        assertTrue(genuineZeros.hasInventory());
        assertTrue(genuineZeros.hasEnergy());
        assertTrue(genuineZeros.hasFluid());
        assertEquals(0.0, genuineZeros.inventoryFillRatio().orElseThrow(), 1e-9);
        assertEquals(0.0, genuineZeros.energyFillRatio().orElseThrow(), 1e-9);
        assertEquals(0.0, genuineZeros.fluidFillRatio().orElseThrow(), 1e-9);
        assertEquals(0, genuineZeros.inventoryFillPercent());
        assertEquals(0, genuineZeros.energyFillPercent());
        assertEquals(0, genuineZeros.fluidFillPercent());

        // Zero capacity is known (not unknown), while fill ratio/percent is undefined (-1 / empty)
        var zeroCap = new DeviceTelemetry(0, 0, 0L, 0L, 0L, 0L);
        assertTrue(zeroCap.hasInventory());
        assertTrue(zeroCap.hasEnergy());
        assertTrue(zeroCap.hasFluid());
        assertEquals(OptionalDouble.empty(), zeroCap.inventoryFillRatio());
        assertEquals(-1, zeroCap.energyFillPercent());
        assertEquals(-1, zeroCap.fluidFillPercent());
    }

    @Test
    void computesFillRatiosAndNormalizesMalformedTelemetryBounds() {
        var normal = new DeviceTelemetry(27, 54, 25_000L, 100_000L, 12_000L, 16_000L);
        assertEquals(0.5, normal.inventoryFillRatio().orElseThrow(), 1e-9);
        assertEquals(50, normal.inventoryFillPercent());
        assertEquals(0.25, normal.energyFillRatio().orElseThrow(), 1e-9);
        assertEquals(25, normal.energyFillPercent());
        assertEquals(0.75, normal.fluidFillRatio().orElseThrow(), 1e-9);
        assertEquals(75, normal.fluidFillPercent());

        // Occupied > total clamps to total; partial negative pairs normalize both to -1; over-capacity clamps ratio to 1.0
        var clamped = new DeviceTelemetry(80, 54, 150_000L, 100_000L, -5L, 8_000L);
        assertEquals(54, clamped.occupiedSlots());
        assertEquals(54, clamped.totalSlots());
        assertEquals(100, clamped.inventoryFillPercent());
        assertEquals(1.0, clamped.energyFillRatio().orElseThrow(), 1e-9);
        assertEquals(100, clamped.energyFillPercent());
        assertFalse(clamped.hasFluid());
        assertEquals(-1L, clamped.fluidAmount());
        assertEquals(-1L, clamped.fluidCapacity());
    }

    @Test
    void countsOccupiedSlotsAndAggregatesMultiTankFluidsWithoutOverflow() {
        var counts = UniversalDeviceAdapter.countOccupiedSlots(54, slot -> slot % 2 == 0);
        assertEquals(27, counts.occupied());
        assertEquals(54, counts.total());

        var invalidSlots = UniversalDeviceAdapter.countOccupiedSlots(-1, slot -> true);
        assertEquals(-1, invalidSlots.occupied());
        assertEquals(-1, invalidSlots.total());

        // Multi-tank summation exceeding Integer.MAX_VALUE
        long[] amounts = {1_500_000_000L, 1_500_000_000L};
        long[] caps = {2_000_000_000L, 2_000_000_000L};
        var fluid = UniversalDeviceAdapter.summarizeTanks(2, i -> amounts[i], i -> caps[i]);
        assertEquals(3_000_000_000L, fluid.current());
        assertEquals(4_000_000_000L, fluid.capacity());

        var noTanks = UniversalDeviceAdapter.summarizeTanks(0, i -> 0L, i -> 0L);
        assertEquals(-1L, noTanks.current());
        assertEquals(-1L, noTanks.capacity());

        var badTank = UniversalDeviceAdapter.summarizeTanks(2, i -> i == 1 ? -1L : 100L, i -> 1000L);
        assertEquals(-1L, badTank.current());
        assertEquals(-1L, badTank.capacity());

        var energy = UniversalDeviceAdapter.summarizeEnergyAmounts(500L, 1000L);
        assertEquals(500L, energy.current());
        assertEquals(1000L, energy.capacity());

        var badEnergy = UniversalDeviceAdapter.summarizeEnergyAmounts(-1L, 1000L);
        assertEquals(-1L, badEnergy.current());
        assertEquals(-1L, badEnergy.capacity());
    }

    @Test
    void detectsCommonMachineStatePropertiesWithExpectedPrecedence() {
        assertEquals(MachineState.UNKNOWN, UniversalDeviceAdapter.detectMachineStateFromProperties(null));
        assertEquals(MachineState.UNKNOWN, UniversalDeviceAdapter.detectMachineStateFromProperties(Map.of("waterlogged", true)));
        assertEquals(MachineState.LIT, UniversalDeviceAdapter.detectMachineStateFromProperties(Map.of("active", true)));
        assertEquals(MachineState.IDLE, UniversalDeviceAdapter.detectMachineStateFromProperties(Map.of("lit", false)));
        assertEquals(MachineState.LIT, UniversalDeviceAdapter.detectMachineStateFromProperties(Map.of("working", true)));
        assertEquals(MachineState.LIT, UniversalDeviceAdapter.detectMachineStateFromProperties(Map.of("powered", true)));
        assertEquals(MachineState.LIT, UniversalDeviceAdapter.detectMachineStateFromProperties(Map.of("ACTIVE", true)));

        // Priority order: active > lit > working > powered
        var mixed = new LinkedHashMap<String, Boolean>();
        mixed.put("powered", true);
        mixed.put("working", true);
        mixed.put("lit", false);
        assertEquals(MachineState.IDLE, UniversalDeviceAdapter.detectMachineStateFromProperties(mixed));

        mixed.put("active", true);
        assertEquals(MachineState.LIT, UniversalDeviceAdapter.detectMachineStateFromProperties(mixed));
    }

    @Test
    void resolvesVanillaCookingRecipeKindsByBlockId() {
        assertEquals(Optional.of(CookingRecipeKind.SMELTING),
                UniversalDeviceAdapter.cookingRecipeForBlockId("minecraft:furnace"));
        assertEquals(Optional.of(CookingRecipeKind.BLASTING),
                UniversalDeviceAdapter.cookingRecipeForBlockId("minecraft:blast_furnace"));
        assertEquals(Optional.of(CookingRecipeKind.SMOKING),
                UniversalDeviceAdapter.cookingRecipeForBlockId("minecraft:smoker"));
        assertEquals(Optional.empty(),
                UniversalDeviceAdapter.cookingRecipeForBlockId("mekanism:enrichment_chamber"));
        assertEquals(Optional.empty(),
                UniversalDeviceAdapter.cookingRecipeForBlockId(null));
    }

    @Test
    void slotIsolationEnforcesFurnaceSlotBoundariesAndDirectionGuards() {
        var furnaceIn = SlotIsolation.FURNACE_INPUT;
        assertEquals(0, furnaceIn.mapSlot(0));
        assertEquals(-1, furnaceIn.mapSlot(1));
        assertTrue(furnaceIn.canInsert(0));
        assertFalse(furnaceIn.canInsert(1));
        assertFalse(furnaceIn.canExtract(0));
        assertDoesNotThrow(() -> furnaceIn.validateBackingSlots(1));
        assertThrows(IllegalArgumentException.class, () -> furnaceIn.validateBackingSlots(0));

        var furnaceOut = SlotIsolation.FURNACE_OUTPUT;
        assertEquals(0, furnaceOut.mapSlot(0));
        assertEquals(-1, furnaceOut.mapSlot(1)); // Fuel bucket slot on DOWN face is completely unreachable
        assertFalse(furnaceOut.canInsert(0));
        assertTrue(furnaceOut.canExtract(0));
        assertFalse(furnaceOut.canExtract(1));

        var custom = new SlotIsolation(2, false, true);
        assertEquals(2, custom.mapSlot(0));
        assertThrows(IllegalArgumentException.class, () -> custom.validateBackingSlots(2));
        assertDoesNotThrow(() -> custom.validateBackingSlots(3));
        assertThrows(IllegalArgumentException.class, () -> new SlotIsolation(-1, true, true));
    }

    @Test
    void probeResultReportsAvailabilityAccurately() {
        var missing = new ProbeResult<String>(Availability.MISSING, null);
        assertFalse(missing.isAvailable());
        var unloaded = new ProbeResult<>(Availability.UNLOADED, "ignored");
        assertFalse(unloaded.isAvailable());
        var available = new ProbeResult<>(Availability.AVAILABLE, "ok");
        assertTrue(available.isAvailable());
    }
}
