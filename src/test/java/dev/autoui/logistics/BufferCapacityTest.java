package dev.autoui.logistics;

import net.neoforged.neoforge.energy.EnergyStorage;
import net.neoforged.neoforge.fluids.capability.templates.FluidTank;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static dev.autoui.logistics.dag.MediaType.*;
import static org.junit.jupiter.api.Assertions.*;

class BufferCapacityTest {
    @BeforeAll
    static void bootstrapItems() {
        ItemHandlerAcceptanceTest.bootstrapItems();
    }

    @Test
    void onlyPositiveReadableStorageQualifiesAsAFeedbackBuffer() {
        assertTrue(BufferCapacity.present(ENERGY, new EnergyStorage(80)));
        assertFalse(BufferCapacity.present(ENERGY, new EnergyStorage(0)));
        assertFalse(BufferCapacity.present(ENERGY, new EnergyStorage(80, 0, 80)));
        assertFalse(BufferCapacity.present(ENERGY, new Object()));
        assertTrue(BufferCapacity.present(FLUID, new FluidTank(80)));
        assertFalse(BufferCapacity.present(FLUID, new FluidTank(0)));
        assertFalse(BufferCapacity.present(FLUID, null));
        assertTrue(BufferCapacity.present(ITEM, new ItemStackHandler()));
        assertFalse(BufferCapacity.present(ITEM, new ItemStackHandler() {
            @Override public int getSlotLimit(int slot) { throw new IllegalStateException(); }
        }));
    }

    @Test
    void checkingForBufferCapacityDoesNotProbeAnUnlimitedNumberOfSlots() {
        var itemPort = new ItemStackHandler(1000) {
            @Override public int getSlotLimit(int slot) {
                if (slot >= 64) return fail("Capability probes must remain bounded");
                return 0;
            }
        };
        assertFalse(BufferCapacity.present(ITEM, itemPort));
    }
}
