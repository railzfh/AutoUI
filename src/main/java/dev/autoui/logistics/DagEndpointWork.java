package dev.autoui.logistics;

import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.chemical.ChemicalStack;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.media.IndexedFluidHandler;
import dev.autoui.logistics.media.MediaCommitAccess.Deferred;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.function.Supplier;

/** Checks native lifetime and charges only calls that reach the external handle. */
final class DagEndpointWork {
    private WorkBudgetGovernor.Work work = WorkBudgetGovernor.Work.UNLIMITED;
    private String dimension;
    private int reservedWrites, reservedProbes, writes, probes;
    private boolean wrote;

    void begin(WorkBudgetGovernor.Work current, ControllerAccess.ProbeScope scope) {
        work = current;
        dimension = budgeted() ? scope.level().dimension().location().toString() : null;
        wrote = false;
    }

    void end() {
        work = WorkBudgetGovernor.Work.UNLIMITED;
        dimension = null;
    }

    boolean budgeted() { return work != WorkBudgetGovernor.Work.UNLIMITED; }
    boolean wrote() { return wrote; }
    boolean writeReserved() { return !budgeted() || reservedWrites > writes; }

    Meter meter(BlockPos pos, Direction face, MediaType type) {
        return new Meter(budgeted()
                ? new WorkBudgetGovernor.Endpoint(dimension, pos.asLong(), face.get3DDataValue(), type.name()) : null);
    }

    void probeSequence(boolean active) { work.endpointSequence(active); }

    boolean reserve(int writes, int probes) {
        if (!budgeted()) return true;
        if (reservedWrites != 0) throw new IllegalStateException("Nested endpoint settlement");
        if (!work.reserveEndpointCommit(writes, probes)) return false;
        reservedWrites = writes;
        reservedProbes = probes;
        return true;
    }

    void settle() {
        if (reservedWrites == 0) return;
        try {
            work.finishCommit(writes, probes);
        } finally {
            reservedWrites = reservedProbes = writes = probes = 0;
        }
    }

    final class Meter {
        private final WorkBudgetGovernor.Endpoint endpoint;
        private DagCapabilityCache.Generation generation;

        Meter(WorkBudgetGovernor.Endpoint endpoint) { this.endpoint = endpoint; }

        void track(DagCapabilityCache.Generation generation) { this.generation = generation; }

        void ready() {
            if (endpoint != null && reservedWrites == 0 && !work.endpointReady(endpoint)) throw Deferred.COOLDOWN;
        }

        <T> T probe(Supplier<T> call) {
            // Getter and simulation callbacks may revoke this handle or another selected face.
            if (generation != null && !generation.current) throw new IllegalStateException("Capability invalidated");
            return resolve(call);
        }

        <T> T resolve(Supplier<T> call) {
            if (endpoint == null) return call.get();
            if (reservedWrites == 0) {
                ready();
                if (!work.endpointProbe()) throw Deferred.BUDGET;
            } else {
                if (probes == reservedProbes) throw new IllegalStateException("Unreserved settlement probe");
                probes++;
            }
            return invoke(call, false);
        }

        <T> T simulateOrWrite(boolean simulate, Supplier<T> call) {
            if (simulate) return probe(call);
            if (endpoint == null) return call.get();
            if (writes == reservedWrites) throw new IllegalStateException("Unreserved capability write");
            writes++;
            wrote = true;
            return invoke(call, true);
        }

        private <T> T invoke(Supplier<T> call, boolean commit) {
            long started = work.now();
            try {
                return call.get();
            } finally {
                work.recordEndpointCall(endpoint, started, commit);
            }
        }

        IItemHandler items(IItemHandler handler) { return new Items(handler, this); }
        IEnergyStorage energy(IEnergyStorage handler) { return new Energy(handler, this); }
        ChemicalPort chemicals(ChemicalPort handler) { return new Chemicals(handler, this); }
        IFluidHandler fluids(IFluidHandler handler) {
            return handler instanceof IndexedFluidHandler indexed ? new IndexedFluids(indexed, this) : new Fluids(handler, this);
        }
    }

    private interface Wrapped {
        Object raw();
    }

    static Object raw(Object handler) { return handler instanceof Wrapped wrapped ? wrapped.raw() : handler; }

    private record Items(IItemHandler raw, Meter meter) implements IItemHandler, Wrapped {
        @Override public int getSlots() { return meter.probe(raw::getSlots); }
        @Override public ItemStack getStackInSlot(int slot) { return meter.probe(() -> raw.getStackInSlot(slot)); }
        @Override public int getSlotLimit(int slot) { return meter.probe(() -> raw.getSlotLimit(slot)); }
        @Override public boolean isItemValid(int slot, ItemStack stack) { return meter.probe(() -> raw.isItemValid(slot, stack)); }
        @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            return meter.simulateOrWrite(simulate, () -> raw.insertItem(slot, stack, simulate));
        }
        @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
            return meter.simulateOrWrite(simulate, () -> raw.extractItem(slot, amount, simulate));
        }
    }

    private record Energy(IEnergyStorage raw, Meter meter) implements IEnergyStorage, Wrapped {
        @Override public int getEnergyStored() { return meter.probe(raw::getEnergyStored); }
        @Override public int getMaxEnergyStored() { return meter.probe(raw::getMaxEnergyStored); }
        @Override public boolean canExtract() { return meter.probe(raw::canExtract); }
        @Override public boolean canReceive() { return meter.probe(raw::canReceive); }
        @Override public int receiveEnergy(int amount, boolean simulate) {
            return meter.simulateOrWrite(simulate, () -> raw.receiveEnergy(amount, simulate));
        }
        @Override public int extractEnergy(int amount, boolean simulate) {
            return meter.simulateOrWrite(simulate, () -> raw.extractEnergy(amount, simulate));
        }
    }

    private static class Fluids implements IFluidHandler, Wrapped {
        private final IFluidHandler raw;
        final Meter meter;

        Fluids(IFluidHandler raw, Meter meter) {
            this.raw = raw;
            this.meter = meter;
        }

        @Override public IFluidHandler raw() { return raw; }
        @Override public int getTanks() { return meter.probe(raw::getTanks); }
        @Override public FluidStack getFluidInTank(int tank) { return meter.probe(() -> raw.getFluidInTank(tank)); }
        @Override public int getTankCapacity(int tank) { return meter.probe(() -> raw.getTankCapacity(tank)); }
        @Override public boolean isFluidValid(int tank, FluidStack stack) { return meter.probe(() -> raw.isFluidValid(tank, stack)); }
        @Override public int fill(FluidStack stack, FluidAction action) {
            return meter.simulateOrWrite(action.simulate(), () -> raw.fill(stack, action));
        }
        @Override public FluidStack drain(FluidStack stack, FluidAction action) {
            return meter.simulateOrWrite(action.simulate(), () -> raw.drain(stack, action));
        }
        @Override public FluidStack drain(int amount, FluidAction action) {
            return meter.simulateOrWrite(action.simulate(), () -> raw.drain(amount, action));
        }
    }

    private static final class IndexedFluids extends Fluids implements IndexedFluidHandler {
        private final IndexedFluidHandler indexed;

        IndexedFluids(IndexedFluidHandler handler, Meter meter) {
            super(handler, meter);
            indexed = handler;
        }

        @Override public FluidStack drainTank(int tank, FluidStack stack, FluidAction action) {
            return meter.simulateOrWrite(action.simulate(), () -> indexed.drainTank(tank, stack, action));
        }
        @Override public int fillTank(int tank, FluidStack stack, FluidAction action) {
            return meter.simulateOrWrite(action.simulate(), () -> indexed.fillTank(tank, stack, action));
        }
    }

    private record Chemicals(ChemicalPort raw, Meter meter) implements ChemicalPort, Wrapped {
        @Override public int tanks() { return meter.probe(raw::tanks); }
        @Override public ChemicalStack contents(int tank) { return meter.probe(() -> raw.contents(tank)); }
        @Override public long capacity(int tank) { return meter.probe(() -> raw.capacity(tank)); }
        @Override public boolean accepts(int tank, ChemicalStack stack) { return meter.probe(() -> raw.accepts(tank, stack)); }
        @Override public Object backingIdentity() { return meter.probe(raw::backingIdentity); }
        @Override public Object tankIdentity(int tank) { return meter.probe(() -> raw.tankIdentity(tank)); }
        @Override public ChemicalStack extract(int tank, long amount, boolean simulate) {
            return meter.simulateOrWrite(simulate, () -> raw.extract(tank, amount, simulate));
        }
        @Override public ChemicalStack insert(int tank, ChemicalStack stack, boolean simulate) {
            return meter.simulateOrWrite(simulate, () -> raw.insert(tank, stack, simulate));
        }
    }
}
