package dev.autoui.logistics;

import dev.autoui.logistics.BlueprintBindingScan.Result;
import dev.autoui.logistics.BlueprintDeviceScan.Epoch;
import dev.autoui.logistics.BlueprintDeviceScan.Identity;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagDeviceAccess.Port;
import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.chemical.ChemicalStack;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.ArrayList;
import java.util.Map;
import java.util.function.Supplier;

/** A resumable, read-only feedback check. Array pairing and material checks never keep live ports. */
final class BlueprintFeedbackScan {
    private static final int MAX_EVIDENCE = 384; // Bounded group sizes and one 64-entry validity search.
    private static final Pause PAUSE = new Pause();

    private final DagLineState dag;
    private final Edge edge;
    private final int[] sources, targets;
    private final Evidence evidence = new Evidence();
    private int source, target;

    BlueprintFeedbackScan(DagLineState dag, Edge edge) {
        this.dag = dag;
        this.edge = edge;
        sources = dag.memberIds(edge.from());
        targets = dag.memberIds(edge.to());
    }

    Result advance(ServerPlayer player, ProbeScope scope, Map<BlockPos, Identity> identities, Map<BlockPos, Epoch> epochs,
                   BlueprintScanBudget budget) {
        boolean array = sources.length > 1 || targets.length > 1;
        while (source < sources.length) {
            var from = dag.device(edge.from(), sources[source]);
            var to = dag.device(edge.to(), targets[target]);
            var first = identities.get(from.pos());
            var second = identities.get(to.pos());
            var fromEpoch = epochs.get(from.pos());
            var toEpoch = epochs.get(to.pos());
            if (!fromEpoch.current || !toEpoch.current) return Result.INVALID;
            // Raw identities are compared while both handles are local to this step. Reserve setup plus
            // the first new material read together so a slow lookup cannot starve that read.
            int portCalls = BlueprintDeviceScan.openCalls(edge.type())
                    + (edge.type() == MediaType.CHEMICAL ? 3 : edge.type() == MediaType.ITEM ? 2 : 1);
            if (!budget.probe(BlueprintDeviceScan.accessCalls(first.partner())
                    + BlueprintDeviceScan.accessCalls(second.partner()) + 2 * portCalls + (array ? 0 : 1))) return Result.PENDING;
            try {
                var a = port(player, scope, from, first, fromEpoch, true);
                var b = a == null || !fromEpoch.current ? null : port(player, scope, to, second, toEpoch, false);
                if (!fromEpoch.current || !toEpoch.current) return Result.INVALID;
                if (a != null && b != null && DagDeviceAccess.canPair(scope, a, b, array, output -> {
                    if (!fromEpoch.current || !toEpoch.current) throw new IllegalStateException("Feedback capability invalidated");
                })) {
                    if (array) return Result.COMPLETE; // All target members already proved input storage in the face pass.
                    evidence.begin(budget, fromEpoch, toEpoch);
                    try {
                        return BufferCapacity.feedbackEligible(scope, edge, a, b, evidence) ? Result.COMPLETE : Result.INVALID;
                    } finally {
                        evidence.release();
                    }
                }
            } catch (Pause deferred) {
                return Result.PENDING;
            } catch (RuntimeException invalid) {
                return Result.INVALID;
            }
            if (++target == targets.length) {
                source++;
                target = 0;
            }
        }
        return Result.INVALID;
    }

    private Port port(ServerPlayer player, ProbeScope scope, Device device, Identity identity, Epoch epoch, boolean output) {
        var pos = device.pos();
        var level = scope.level();
        if (!BlueprintDeviceScan.sameInstance(level, pos, device.block(), identity)
                || !BlueprintDeviceScan.accessible(scope, player, pos, identity.partner()) || !epoch.current
                || !BlueprintDeviceScan.sameInstance(level, pos, device.block(), identity)) return null;
        var face = DagDeviceAccess.side(device, edge, output);
        var handler = BlueprintDeviceScan.open(level, pos, edge.type(), face);
        if (handler == null || !epoch.current) return null;
        Object singleTank = null;
        UniversalDeviceAdapter.VanillaCookingFace cooking = null;
        if (handler instanceof IItemHandler items) {
            if (items.getSlots() <= 0 || !epoch.current) return null;
            cooking = UniversalDeviceAdapter.vanillaCookingFace(identity.entity().get(), items, face);
        } else if (handler instanceof IEnergyStorage energy) {
            if (!(output ? energy.canExtract() : energy.canReceive())) return null;
        } else if (handler instanceof IFluidHandler fluids) {
            if (fluids.getTanks() <= 0) return null;
        } else if (handler instanceof ChemicalPort chemical) {
            int tanks = chemical.tanks();
            if (tanks <= 0 || !epoch.current) return null;
            if (tanks == 1) singleTank = chemical.tankIdentity(0);
        }
        return new Port(Availability.AVAILABLE, handler, cooking, pos, singleTank);
    }

    private static final class Pause extends RuntimeException {
        Pause() { super(null, null, false, false); }
    }

    /** Replays bounded scalar and copied stack results, not provider calls. The normal eligibility algorithm is shared. */
    private static final class Evidence implements BufferCapacity.Reads {
        private final ArrayList<Object> values = new ArrayList<>();
        private BlueprintScanBudget budget;
        private Epoch first, second;
        private int index;
        private boolean prepaid;

        void begin(BlueprintScanBudget budget, Epoch first, Epoch second) {
            this.budget = budget;
            this.first = first;
            this.second = second;
            index = 0;
            prepaid = true;
        }

        void release() {
            budget = null;
            first = second = null;
        }

        @Override @SuppressWarnings("unchecked")
        public <T> T get(Supplier<T> call) {
            if (!first.current || !second.current) throw new IllegalStateException("Feedback capability invalidated");
            if (index < values.size()) return (T) values.get(index++);
            if (index == MAX_EVIDENCE) throw new IllegalStateException("Too many blueprint feedback readings");
            if (!prepaid && !budget.probe(1)) throw PAUSE;
            prepaid = false;
            var value = call.get();
            if (value instanceof ItemStack item) value = (T) item.copy();
            else if (value instanceof FluidStack fluid) value = (T) fluid.copy();
            values.add(value);
            index++;
            return value;
        }

        @Override public ChemicalPort chemical(ChemicalPort port) { return new ReadChemical(port, this); }
    }

    private record ReadChemical(ChemicalPort port, Evidence reads) implements ChemicalPort {
        @Override public int tanks() { return reads.get(port::tanks); }
        @Override public long capacity(int tank) { return reads.get(() -> port.capacity(tank)); }
        @Override public ChemicalStack contents(int tank) { return reads.get(() -> port.contents(tank)); }
        @Override public boolean accepts(int tank, ChemicalStack sample) { return reads.get(() -> port.accepts(tank, sample)); }
        @Override public ChemicalStack extract(int tank, long amount, boolean simulate) { throw new UnsupportedOperationException(); }
        @Override public ChemicalStack insert(int tank, ChemicalStack stack, boolean simulate) { throw new UnsupportedOperationException(); }
    }
}
