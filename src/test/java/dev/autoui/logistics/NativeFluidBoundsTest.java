package dev.autoui.logistics;

import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.media.MediaCapabilityAdapter;
import dev.autoui.logistics.model.Availability;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.templates.FluidTank;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static dev.autoui.logistics.dag.MediaType.FLUID;
import static dev.autoui.logistics.media.MediaTransferStatus.UNAVAILABLE;
import static org.junit.jupiter.api.Assertions.*;

class NativeFluidBoundsTest {
    @BeforeAll
    static void bootstrap() {
        ItemHandlerAcceptanceTest.bootstrapItems();
    }

    @Test
    void smallStandardBanksRetainTypedTransferAndSimulateRefusalOnlyOnce() {
        var source = new OpaqueBank(2);
        source.setFluid(new FluidStack(Fluids.WATER, 500));
        var receiver = new OpaqueBank(3);
        var result = MediaCapabilityAdapter.transferFluid(source, 100, null, 0, () -> receiver);
        assertEquals(100, result.moved());
        assertEquals(400, source.getFluidAmount());
        assertEquals(100, receiver.getFluidAmount());
        receiver.setFluid(new FluidStack(Fluids.LAVA, 1000));
        int calls = receiver.aggregateCalls;
        result = MediaCapabilityAdapter.transferFluid(source, 100, null, 0, () -> receiver);
        assertEquals(0, result.moved());
        assertEquals(calls + 1, receiver.aggregateCalls, "one aggregate simulation covers the entire receiver");
        assertEquals(400, source.getFluidAmount());
    }

    @Test
    void opaqueMultiTankPortsAreNeverInvokedThroughAggregateTransfer() {
        var source = new FluidTank(1000);
        source.setFluid(new FluidStack(Fluids.WATER, 500));
        var bank = new OpaqueBank(4096);
        var targetRefusal = MediaCapabilityAdapter.transferFluid(source, 100, null, 0, () -> bank);
        assertEquals(UNAVAILABLE, targetRefusal.status());
        assertEquals(0, bank.aggregateCalls);
        assertEquals(500, source.getFluidAmount());
        assertEquals(0, bank.getFluidAmount());

        bank.setFluid(new FluidStack(Fluids.WATER, 500));
        var sourceRefusal = MediaCapabilityAdapter.transferFluid(bank, 100, null, 0, () -> source);
        assertEquals(UNAVAILABLE, sourceRefusal.status());
        assertEquals(0, bank.aggregateCalls);
        assertEquals(500, bank.getFluidAmount());
        assertEquals(500, source.getFluidAmount());
    }

    @Test
    void feedbackUsesVisibleFluidWithoutCallingAggregateDrainEvenOnASmallBank() {
        var source = new OpaqueBank(2);
        source.setFluid(new FluidStack(Fluids.WATER, 500));
        var target = new FluidTank(1000, fluid -> false);
        var edge = new Edge(0, 0, 1, List.of(), true, -1, FLUID, 0, 1);
        assertFalse(BufferCapacity.feedbackEligible(null, edge,
                new DagDeviceAccess.Port(Availability.AVAILABLE, source, null, null),
                new DagDeviceAccess.Port(Availability.AVAILABLE, target, null, null)));
        assertEquals(0, source.aggregateCalls);
        assertEquals(500, source.getFluidAmount());
        assertEquals(0, target.getFluidAmount());
    }

    private static final class OpaqueBank extends FluidTank {
        private final int tanks;
        int aggregateCalls;

        OpaqueBank(int tanks) {
            super(1000);
            this.tanks = tanks;
        }

        @Override public int getTanks() { return tanks; }
        @Override public FluidStack getFluidInTank(int tank) { return tank == 0 ? getFluid() : FluidStack.EMPTY; }
        @Override public int fill(FluidStack stack, FluidAction action) {
            aggregateCalls++;
            return super.fill(stack, action);
        }
        @Override public FluidStack drain(FluidStack stack, FluidAction action) {
            aggregateCalls++;
            return super.drain(stack, action);
        }
    }
}
