package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.chemical.ChemicalStack;
import dev.autoui.logistics.chemical.ChemicalTransfer;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.DagGraph.RouteOwners;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.media.FluidTransfer;
import dev.autoui.logistics.media.IndexedFluidHandler;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/** One line's lazy source sweeps. No observation or capability escapes the dispatch turn. */
final class DagSourceRound {
    private record Key(int node, int member, Direction side, MediaType media, boolean legacy) {}
    private final Map<Key, Source> sources = new HashMap<>();

    Source open(ProbeScope scope, DagLineState dag, Edge edge, int member) {
        return open(scope, dag, edge, member, null);
    }

    Source open(ProbeScope scope, DagLineState dag, Edge edge, int member, DagEndpointWork work) {
        var binding = dag.device(edge.from(), member);
        // A legacy furnace face can resolve a different virtual item port on the same actual side.
        var key = new Key(edge.from(), member, DagDeviceAccess.side(binding, edge, true), edge.type(),
                edge.fromFace() == DagGraph.DEFAULT_FACE);
        var previous = sources.get(key);
        if (previous != null && previous.binding == binding
                && DagDeviceAccess.access(scope, binding, dag) == Availability.AVAILABLE
                && DagDeviceAccess.generationCurrent(previous.port)) {
            previous.port.ready();
            dag.observeMember(edge.from(), member, Availability.AVAILABLE);
            return previous;
        }
        var port = DagDeviceAccess.probeMember(scope, dag, edge, true, member, work);
        var source = new Source(binding, port, edge.type());
        if (DagDeviceAccess.generationCurrent(port)) sources.put(key, source);
        else sources.remove(key);
        return source;
    }

    void invalidate(int node, int member) {
        sources.keySet().removeIf(key -> key.node == node && key.member == member);
    }

    void attemptedWrite(DagDeviceAccess.Port written) {
        // Even a zero return can change another slot, face, or medium on this device.
        for (var source : sources.values()) {
            var view = source.port;
            if (view.pos().equals(written.pos()) || DagEndpointWork.raw(view.handler()) == DagEndpointWork.raw(written.handler())
                    || view.singleChemicalTank() != null && view.singleChemicalTank() == written.singleChemicalTank()) {
                source.clearObservations();
            }
        }
    }

    static final class Source {
        record ItemOffer(ItemStack stack, boolean reused) {}

        private static final class Sample {
            final Object stock;
            final int request;
            RouteOwners routes;

            Sample(Object stock, int request) {
                this.stock = stock;
                this.request = request;
            }
        }

        final Device binding;
        final DagDeviceAccess.Port port;
        private final int window;
        private Map<Integer, Sample> samples;
        private Sample last;
        private Integer shape;
        private IFluidHandler fluid;
        private ChemicalPort chemical;
        private IEnergyStorage energy;

        Source(Device binding, DagDeviceAccess.Port port, MediaType type) {
            this.binding = binding;
            this.port = port;
            window = switch (type) {
                case ITEM -> TransferSlots.PER_STEP;
                case FLUID -> FluidTransfer.TANKS_PER_STEP;
                case CHEMICAL -> ChemicalTransfer.TANKS_PER_STEP;
                case ENERGY -> 1;
            };
        }

        private int shape(IntSupplier read) {
            if (shape == null) shape = read.getAsInt();
            return shape;
        }

        int itemSlots(IItemHandler source) { return shape(source::getSlots); }

        ItemOffer item(int slot, int request, boolean refresh) {
            var seen = lookup(slot, request, refresh);
            if (seen != null) return new ItemOffer((ItemStack) seen.stock, true);
            var stock = DagItemExecution.simulate((IItemHandler) port.handler(), slot, request).copy();
            remember(slot, stock, request);
            return new ItemOffer(stock, false);
        }

        private Sample lookup(int slot, int request, boolean refresh) {
            var seen = samples == null ? null : samples.get(slot);
            // Opaque extractors need a fresh simulation for a different requested quantity.
            return !refresh && seen != null && seen.request == request ? (last = seen) : null;
        }

        private void remember(int slot, Object stock, int request) {
            var observed = new Sample(stock, request);
            if (samples == null) samples = new HashMap<>();
            var previous = samples.get(slot);
            if (previous != null && sameVariant(previous.stock, stock)) observed.routes = previous.routes;
            // Divergent pair cursors keep their own progress and may read outside the shared window.
            if (previous != null || samples.size() < window) samples.put(slot, observed);
            last = observed;
        }

        private <T> T observe(int slot, Supplier<T> read, Class<T> type) {
            var seen = lookup(slot, 0, false);
            if (seen != null) return type.cast(seen.stock);
            var sample = read.get();
            if (sample != null) remember(slot, sample, 0);
            return sample;
        }

        RouteOwners routes(Object stock, Supplier<RouteOwners> classify) {
            if (last == null || !sameVariant(last.stock, stock)) return classify.get();
            // Null is provisional; legacy fluid classification may need a later fingerprint budget.
            if (last.routes == null) last.routes = classify.get();
            return last.routes;
        }

        private static boolean sameVariant(Object a, Object b) {
            if (a == b) return true;
            if (a instanceof ItemStack first && b instanceof ItemStack second) {
                return ItemStack.isSameItemSameComponents(first, second);
            }
            if (a instanceof FluidStack first && b instanceof FluidStack second) {
                return FluidStack.isSameFluidSameComponents(first, second);
            }
            return a instanceof ChemicalStack first && b instanceof ChemicalStack second
                    && Objects.equals(first.id(), second.id());
        }

        private void clearObservations() {
            if (samples != null) samples.clear();
            last = null;
            shape = null;
        }

        IFluidHandler fluid() {
            if (fluid == null) {
                var handler = (IFluidHandler) port.handler();
                fluid = handler instanceof IndexedFluidHandler indexed ? new IndexedFluidSource(indexed)
                        : new FluidSource(handler);
            }
            return fluid;
        }

        private class FluidSource implements IFluidHandler {
            final IFluidHandler handler;

            FluidSource(IFluidHandler handler) { this.handler = handler; }

            @Override public int getTanks() { return shape(handler::getTanks); }
            @Override public FluidStack getFluidInTank(int tank) {
                return observe(tank, () -> {
                    var sample = handler.getFluidInTank(tank);
                    return sample == null ? null : sample.copy();
                }, FluidStack.class);
            }
            @Override public int getTankCapacity(int tank) { return handler.getTankCapacity(tank); }
            @Override public boolean isFluidValid(int tank, FluidStack stack) { return handler.isFluidValid(tank, stack); }
            @Override public int fill(FluidStack stack, FluidAction action) {
                if (action.execute()) clearObservations();
                return handler.fill(stack, action);
            }
            @Override public FluidStack drain(FluidStack request, FluidAction action) {
                if (action.execute()) clearObservations();
                return handler.drain(request, action);
            }
            @Override public FluidStack drain(int amount, FluidAction action) {
                if (action.execute()) clearObservations();
                return handler.drain(amount, action);
            }
        }

        private final class IndexedFluidSource extends FluidSource implements IndexedFluidHandler {
            private final IndexedFluidHandler indexed;

            IndexedFluidSource(IndexedFluidHandler handler) {
                super(handler);
                indexed = handler;
            }

            @Override public FluidStack drainTank(int tank, FluidStack stack, FluidAction action) {
                if (action.execute()) clearObservations();
                return indexed.drainTank(tank, stack, action);
            }
            @Override public int fillTank(int tank, FluidStack stack, FluidAction action) {
                if (action.execute()) clearObservations();
                return indexed.fillTank(tank, stack, action);
            }
        }

        ChemicalPort chemical() {
            if (chemical != null) return chemical;
            var handler = (ChemicalPort) port.handler();
            return chemical = new ChemicalPort() {
                @Override public int tanks() { return shape(handler::tanks); }
                @Override public ChemicalStack contents(int tank) {
                    return observe(tank, () -> handler.contents(tank), ChemicalStack.class);
                }
                @Override public long capacity(int tank) { return handler.capacity(tank); }
                @Override public boolean accepts(int tank, ChemicalStack stack) { return handler.accepts(tank, stack); }
                @Override public ChemicalStack extract(int tank, long amount, boolean simulate) {
                    if (!simulate) clearObservations();
                    return handler.extract(tank, amount, simulate);
                }
                @Override public ChemicalStack insert(int tank, ChemicalStack stack, boolean simulate) {
                    if (!simulate) clearObservations();
                    return handler.insert(tank, stack, simulate);
                }
                @Override public Object backingIdentity() { return handler.backingIdentity(); }
                @Override public Object tankIdentity(int tank) { return handler.tankIdentity(tank); }
            };
        }

        IEnergyStorage energy() {
            if (energy != null) return energy;
            var handler = (IEnergyStorage) port.handler();
            return energy = new IEnergyStorage() {
                @Override public int extractEnergy(int amount, boolean simulate) {
                    if (!simulate) {
                        clearObservations();
                        return handler.extractEnergy(amount, false);
                    }
                    var seen = lookup(0, amount, false);
                    if (seen != null) return (int) seen.stock;
                    int offered = handler.extractEnergy(amount, true);
                    remember(0, offered, amount);
                    return offered;
                }
                @Override public int receiveEnergy(int amount, boolean simulate) {
                    if (!simulate) clearObservations();
                    return handler.receiveEnergy(amount, simulate);
                }
                @Override public int getEnergyStored() { return handler.getEnergyStored(); }
                @Override public int getMaxEnergyStored() { return handler.getMaxEnergyStored(); }
                @Override public boolean canExtract() { return shape(() -> handler.canExtract() ? 1 : 0) != 0; }
                @Override public boolean canReceive() { return handler.canReceive(); }
            };
        }
    }
}
