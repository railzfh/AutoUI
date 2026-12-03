package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagDeviceAccess.Port;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.media.FluidIdentity;
import dev.autoui.logistics.media.FluidTransfer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.fluids.capability.IFluidHandler.FluidAction;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.LinkedHashSet;
import java.util.List;

/** Read-only, bounded inspection of storage exposed by the selected capability face. */
final class BufferCapacity {
    private static final int ITEM_SLOTS = 64;

    private BufferCapacity() {}

    static boolean present(MediaType type, Object handler) {
        try {
            return switch (type) {
                case ITEM -> handler instanceof IItemHandler items && hasItemStorage(items, null);
                case FLUID -> handler instanceof IFluidHandler fluid && hasFluidStorage(fluid, null);
                case ENERGY -> handler instanceof IEnergyStorage energy && energy.canReceive() && energy.getMaxEnergyStored() > 0;
            };
        } catch (RuntimeException unreadableCapacity) {
            return false;
        }
    }

    /** Checks material eligibility, not current room or the outcome of a transfer. */
    static boolean feedbackEligible(ProbeScope scope, Edge edge, Port source, Port target) {
        if (!present(edge.type(), target.handler())) return false;
        return switch (edge.type()) {
            case ITEM -> acceptsItems(scope, edge.allow(), edge.filter(), (IItemHandler) source.handler(), target);
            case FLUID -> acceptsFluid(scope, edge.allow(), edge.filter(), (IFluidHandler) source.handler(), (IFluidHandler) target.handler());
            case ENERGY -> true;
        };
    }

    private static boolean acceptsItems(ProbeScope scope, List<String> allow, EdgeFilter filter, IItemHandler source, Port port) {
        var target = (IItemHandler) port.handler();
        int slots = source.getSlots();
        if (slots > ITEM_SLOTS || target.getSlots() > ITEM_SLOTS) return true;
        var unobserved = new LinkedHashSet<>(allow);
        boolean known = false;
        for (int slot = 0; slot < slots; slot++) {
            var sample = source.extractItem(slot, 1, true);
            if (sample == null || sample.isEmpty() || !filter.isEmpty() && !filter.matches(sample)) continue;
            if (!allow.isEmpty()) {
                var id = BuiltInRegistries.ITEM.getKey(sample.getItem()).toString();
                if (!allow.contains(id)) continue;
                unobserved.remove(id);
            }
            known = true;
            if (port.accepts(scope, sample) && hasItemStorage(target, sample)) return true;
        }
        // A real sample takes precedence over the default stack of the same registry ID.
        for (var id : unobserved) {
            var item = BuiltInRegistries.ITEM.getOptional(ResourceLocation.parse(id)).orElse(null);
            if (item == null) return true;
            var sample = item.getDefaultInstance();
            if (sample.isEmpty() || port.accepts(scope, sample) && hasItemStorage(target, sample)) return true;
            known = true;
        }
        return !known;
    }

    private static boolean acceptsFluid(ProbeScope scope, List<String> allow, EdgeFilter filter, IFluidHandler source, IFluidHandler target) {
        int tanks = source.getTanks();
        if (tanks > FluidTransfer.TANKS_PER_STEP || target.getTanks() > FluidTransfer.TANKS_PER_STEP) return true;
        var unobserved = new LinkedHashSet<>(allow);
        boolean exact = allow.stream().anyMatch(rule -> rule.indexOf('#') >= 0);
        boolean known = false;
        for (int tank = 0; tank < tanks; tank++) {
            var visible = source.getFluidInTank(tank);
            if (visible == null || visible.isEmpty()) continue;
            var sample = source.drain(visible.copyWithAmount(1), FluidAction.SIMULATE);
            if (sample == null || sample.isEmpty() || !FluidStack.isSameFluidSameComponents(visible, sample)) continue;
            if (!filter.isEmpty() && !filter.matches(sample)) continue;
            if (!allow.isEmpty()) {
                var id = FluidIdentity.id(sample);
                var rule = exact ? fluidRule(scope, sample, id) : id;
                if (!allow.contains(id) && !allow.contains(rule)) continue;
                unobserved.remove(id);
                unobserved.remove(rule);
            }
            known = true;
            if (hasFluidStorage(target, sample)) return true;
        }
        for (var rule : unobserved) {
            int split = rule.indexOf('#');
            var id = split < 0 ? rule : rule.substring(0, split);
            var fluid = BuiltInRegistries.FLUID.getOptional(ResourceLocation.parse(id)).orElse(null);
            if (fluid == null) return true;
            var sample = new FluidStack(fluid, 1);
            // The digest identifies a component patch but cannot recreate it.
            if (sample.isEmpty() || split >= 0 && !rule.equals(fluidRule(scope, sample, id))
                    || hasFluidStorage(target, sample)) return true;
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

    private static boolean hasItemStorage(IItemHandler handler, ItemStack sample) {
        for (int slot = 0, limit = Math.min(handler.getSlots(), ITEM_SLOTS); slot < limit; slot++) {
            if (handler.getSlotLimit(slot) > 0 && (sample == null || handler.isItemValid(slot, sample))) return true;
        }
        return false;
    }

    private static boolean hasFluidStorage(IFluidHandler handler, FluidStack sample) {
        for (int tank = 0, limit = Math.min(handler.getTanks(), FluidTransfer.TANKS_PER_STEP); tank < limit; tank++) {
            if (handler.getTankCapacity(tank) > 0 && (sample == null || handler.isFluidValid(tank, sample))) return true;
        }
        return false;
    }

    static int clipItems(IItemHandler handler, ThresholdRule rule, int budget) {
        if (rule.mode() == ThresholdRule.Mode.NONE) return budget;
        int slots = handler.getSlots();
        if (slots <= 0 || slots > ITEM_SLOTS) return -1;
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
