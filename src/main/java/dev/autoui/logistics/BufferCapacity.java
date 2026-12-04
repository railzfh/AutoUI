package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagDeviceAccess.Port;
import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.chemical.ChemicalStorage;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.media.FluidIdentity;
import dev.autoui.logistics.media.FluidTransfer;
import dev.autoui.logistics.media.MediaCommitAccess.Deferred;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.IntPredicate;

/** Read-only, bounded inspection of storage exposed by the selected capability face. */
final class BufferCapacity {
    private static final int ITEM_SLOTS = 64;

    private BufferCapacity() {}

    static boolean present(MediaType type, Object handler) {
        try {
            return switch (type) {
                case ITEM -> handler instanceof IItemHandler items
                        && possibleStorage(items.getSlots(), ITEM_SLOTS, slot -> items.getSlotLimit(slot) > 0);
                case FLUID -> handler instanceof IFluidHandler fluid
                        && possibleStorage(fluid.getTanks(), FluidTransfer.TANKS_PER_STEP, tank -> fluid.getTankCapacity(tank) > 0);
                case ENERGY -> handler instanceof IEnergyStorage energy && energy.canReceive() && energy.getMaxEnergyStored() > 0;
                case CHEMICAL -> handler instanceof ChemicalPort chemical && ChemicalStorage.present(chemical);
            };
        } catch (Deferred deferred) {
            throw deferred;
        } catch (RuntimeException unreadableCapacity) {
            return false;
        }
    }

    /** Checks material eligibility, not current room or the outcome of a transfer. */
    static boolean feedbackEligible(ProbeScope scope, Edge edge, Port source, Port target) {
        return switch (edge.type()) {
            case ITEM -> acceptsItems(scope, edge.allow(), edge.filter(), (IItemHandler) source.handler(), target);
            case FLUID -> acceptsFluid(scope, edge.allow(), edge.filter(), (IFluidHandler) source.handler(), (IFluidHandler) target.handler());
            case ENERGY -> present(edge.type(), target.handler());
            case CHEMICAL -> ChemicalStorage.feedbackEligible((ChemicalPort) source.handler(), (ChemicalPort) target.handler(),
                    stack -> (edge.filter().isEmpty() || edge.filter().matches(stack))
                            && (edge.allow().isEmpty() || edge.allow().contains(stack.id().toString())));
        };
    }

    private static boolean acceptsItems(ProbeScope scope, List<String> allow, EdgeFilter filter, IItemHandler source, Port port) {
        var target = (IItemHandler) port.handler();
        int slots = source.getSlots();
        int targets = target.getSlots();
        if (slots < 0 || targets <= 0) return false;
        if (targets > ITEM_SLOTS) return true;
        long storage = storageMask(targets, slot -> target.getSlotLimit(slot) > 0);
        if (storage == 0) return false;
        if (slots > ITEM_SLOTS) return true;
        var receiver = new EligibilityProbe(storage, ITEM_SLOTS);
        var unobserved = new LinkedHashSet<>(allow);
        boolean known = false;
        for (int slot = 0; slot < slots; slot++) {
            var sample = source.getStackInSlot(slot);
            if (sample == null) return false;
            if (sample.isEmpty() || !filter.isEmpty() && !filter.matches(sample)) continue;
            if (!allow.isEmpty()) {
                var id = BuiltInRegistries.ITEM.getKey(sample.getItem()).toString();
                if (!allow.contains(id)) continue;
                unobserved.remove(id);
            }
            known = true;
            var unit = sample.copyWithCount(1);
            if (port.accepts(scope, unit) && receiver.possible(slotIndex -> target.isItemValid(slotIndex, unit))) return true;
        }
        // A real sample takes precedence over the default stack of the same registry ID.
        for (var id : unobserved) {
            var item = BuiltInRegistries.ITEM.getOptional(ResourceLocation.parse(id)).orElse(null);
            if (item == null) return true;
            var sample = item.getDefaultInstance();
            if (sample.isEmpty() || port.accepts(scope, sample) && receiver.possible(slot -> target.isItemValid(slot, sample))) return true;
            known = true;
        }
        return !known;
    }

    private static boolean acceptsFluid(ProbeScope scope, List<String> allow, EdgeFilter filter, IFluidHandler source, IFluidHandler target) {
        int tanks = source.getTanks();
        int targets = target.getTanks();
        if (tanks < 0 || targets <= 0) return false;
        if (targets > FluidTransfer.TANKS_PER_STEP) return true;
        long storage = storageMask(targets, tank -> target.getTankCapacity(tank) > 0);
        if (storage == 0) return false;
        if (tanks > FluidTransfer.TANKS_PER_STEP) return true;
        var receiver = new EligibilityProbe(storage, FluidTransfer.TANKS_PER_STEP);
        var unobserved = new LinkedHashSet<>(allow);
        boolean exact = allow.stream().anyMatch(rule -> rule.indexOf('#') >= 0);
        boolean known = false;
        for (int tank = 0; tank < tanks; tank++) {
            var visible = source.getFluidInTank(tank);
            if (visible == null) return false;
            if (visible.isEmpty()) continue;
            var sample = visible.copyWithAmount(1);
            if (!filter.isEmpty() && !filter.matches(sample)) continue;
            if (!allow.isEmpty()) {
                var id = FluidIdentity.id(sample);
                var rule = exact ? fluidRule(scope, sample, id) : id;
                if (!allow.contains(id) && !allow.contains(rule)) continue;
                unobserved.remove(id);
                unobserved.remove(rule);
            }
            known = true;
            if (receiver.possible(index -> target.isFluidValid(index, sample))) return true;
        }
        for (var rule : unobserved) {
            int split = rule.indexOf('#');
            var id = split < 0 ? rule : rule.substring(0, split);
            var fluid = BuiltInRegistries.FLUID.getOptional(ResourceLocation.parse(id)).orElse(null);
            if (fluid == null) return true;
            var sample = new FluidStack(fluid, 1);
            // The digest identifies a component patch but cannot recreate it.
            if (sample.isEmpty() || split >= 0 && !rule.equals(fluidRule(scope, sample, id))
                    || receiver.possible(tank -> target.isFluidValid(tank, sample))) return true;
            known = true;
        }
        return !known;
    }

    private static String fluidRule(ProbeScope scope, FluidStack sample, String id) {
        try {
            return id + "#" + FluidIdentity.componentHash(sample, scope.level().registryAccess());
        } catch (IllegalArgumentException unsavableComponent) {
            return id;
        }
    }

    private static boolean possibleStorage(int count, int limit, IntPredicate positive) {
        // A larger port is undecided here; the transfer window can find its actual storage.
        if (count > limit) return true;
        for (int index = 0; index < count; index++) {
            if (positive.test(index)) return true;
        }
        return false;
    }

    private static long storageMask(int count, IntPredicate positive) {
        long mask = 0;
        for (int index = 0; index < count; index++) {
            if (positive.test(index)) mask |= 1L << index;
        }
        return mask;
    }

    private static final class EligibilityProbe {
        private final long storage;
        private int remaining;

        private EligibilityProbe(long storage, int remaining) {
            this.storage = storage;
            this.remaining = remaining;
        }

        private boolean possible(IntPredicate valid) {
            for (long slots = storage; slots != 0; slots &= slots - 1) {
                if (remaining == 0) return true; // Not enough evidence to reject the binding.
                remaining--;
                if (valid.test(Long.numberOfTrailingZeros(slots))) return true;
            }
            return false;
        }
    }

    static int clipItems(IItemHandler handler, ThresholdRule rule, int budget) {
        return clipItems(handler, rule, budget, ITEM_SLOTS);
    }

    static int itemThresholdProbes(ThresholdRule rule, int slots) {
        return 1 + Math.min(ITEM_SLOTS, slots) * (rule.unit() == ThresholdRule.Unit.PERCENT ? 2 : 1);
    }

    static int clipItems(IItemHandler handler, ThresholdRule rule, int budget, int maxSlots) {
        if (rule.mode() == ThresholdRule.Mode.NONE) return budget;
        int slots = handler.getSlots();
        if (slots <= 0 || slots > Math.min(ITEM_SLOTS, maxSlots)) return -1;
        long amount = 0, capacity = 0;
        for (int slot = 0; slot < slots; slot++) {
            var stack = handler.getStackInSlot(slot);
            if (stack == null) return -1;
            int count = stack.getCount();
            amount += count;
            if (rule.unit() == ThresholdRule.Unit.PERCENT) {
                int limit = handler.getSlotLimit(slot);
                if (limit < 0 || limit == 0 && count > 0) return -1;
                capacity += limit;
            }
        }
        return rule.clip(budget, amount, capacity);
    }
}
