package dev.autoui.logistics;

import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.model.Availability;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.neoforge.energy.EnergyStorage;
import net.neoforged.neoforge.fluids.capability.templates.FluidTank;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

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
    void checkingForBufferCapacityDoesNotRuleOutALateSlot() {
        var reads = new AtomicInteger();
        var itemPort = new ItemStackHandler(4096) {
            @Override public int getSlotLimit(int slot) {
                reads.incrementAndGet();
                return slot == 4095 ? 64 : 0;
            }
        };
        assertTrue(BufferCapacity.present(ITEM, itemPort));
        assertTrue(reads.get() <= 64);
    }

    @Test
    void feedbackProbeUsesOneBoundedReceiverBudgetAcrossAllSamples() {
        var simulations = new AtomicInteger();
        var validations = new AtomicInteger();
        var from = new ItemStackHandler(64) {
            @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                simulations.incrementAndGet();
                return super.extractItem(slot, amount, simulate);
            }
        };
        for (int slot = 0; slot < 64; slot++) from.setStackInSlot(slot, new ItemStack(Items.IRON_INGOT, 4));
        var to = new ItemStackHandler(64) {
            @Override public boolean isItemValid(int slot, ItemStack stack) {
                validations.incrementAndGet();
                return false;
            }
        };
        var edge = new Edge(0, 0, 1, List.of(), true, -1);
        BufferCapacity.feedbackEligible(null, edge, new DagDeviceAccess.Port(Availability.AVAILABLE, from, null, null),
                new DagDeviceAccess.Port(Availability.AVAILABLE, to, null, null));
        assertTrue(validations.get() > 0 && validations.get() <= 64, "actual validity work shares one probe allowance");
        assertEquals(0, simulations.get(), "eligibility does not call the transfer API");
        assertEquals(4, from.getStackInSlot(63).getCount());
        assertTrue(to.getStackInSlot(63).isEmpty());
    }
}
