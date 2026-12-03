package dev.autoui.logistics.media;

import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;

/**
 * Optional extension of the sided NeoForge block capability for bounded multi-tank transfer.
 * Each operation must act only on the specified exposed tank, respect the constraints of this
 * face, and not enumerate other tanks. Simulation must not change storage.
 */
public interface IndexedFluidHandler extends IFluidHandler {
    FluidStack drainTank(int tank, FluidStack request, FluidAction action);

    int fillTank(int tank, FluidStack resource, FluidAction action);
}
