package dev.autoui.logistics;

import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.media.FluidTransfer;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;

/** Read-only, bounded inspection of storage exposed by the selected capability face. */
final class BufferCapacity {
    private static final int ITEM_SLOTS = 64;

    private BufferCapacity() {}

    static boolean present(MediaType type, Object handler) {
        try {
            return switch (type) {
                case ITEM -> handler instanceof IItemHandler items && hasItemStorage(items);
                case FLUID -> handler instanceof IFluidHandler fluid && hasFluidStorage(fluid);
                case ENERGY -> handler instanceof IEnergyStorage energy && energy.canReceive() && energy.getMaxEnergyStored() > 0;
            };
        } catch (RuntimeException unreadableCapacity) {
            return false;
        }
    }

    private static boolean hasItemStorage(IItemHandler handler) {
        for (int slot = 0, limit = Math.min(handler.getSlots(), ITEM_SLOTS); slot < limit; slot++) {
            if (handler.getSlotLimit(slot) > 0) return true;
        }
        return false;
    }

    private static boolean hasFluidStorage(IFluidHandler handler) {
        for (int tank = 0, limit = Math.min(handler.getTanks(), FluidTransfer.TANKS_PER_STEP); tank < limit; tank++) {
            if (handler.getTankCapacity(tank) > 0) return true;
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
