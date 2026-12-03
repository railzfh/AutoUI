package dev.autoui.logistics;

import dev.autoui.logistics.model.Status;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;

/** A bounded view of a handler for one transfer attempt. */
record TransferSlots(IItemHandler backing, int start, int size) implements IItemHandler {
    static final int PER_STEP = 8;

    @Override public int getSlots() { return size; }
    @Override public ItemStack getStackInSlot(int slot) { return backing.getStackInSlot(start + slot); }
    @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
        return backing.insertItem(start + slot, stack, simulate);
    }
    @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
        return backing.extractItem(start + slot, amount, simulate);
    }
    @Override public int getSlotLimit(int slot) { return backing.getSlotLimit(start + slot); }
    @Override public boolean isItemValid(int slot, ItemStack stack) { return backing.isItemValid(start + slot, stack); }

    static final class Cursor {
        int sourceStart, targetStart;
        private int sourceSlots = -1, targetSlots = -1;
        private int lastProductive = -1;
        private Status outcome = Status.EMPTY;

        void prepare(int sources, int targets) {
            if (sources == sourceSlots && targets == targetSlots) return;
            sourceStart = targetStart = 0;
            lastProductive = -1;
            sourceSlots = sources;
            targetSlots = targets;
            outcome = Status.EMPTY;
        }

        Status advance(Status status) {
            if (status == Status.MOVED) {
                outcome = Status.EMPTY;
                return status;
            }
            if (status == Status.BLOCKED || status == Status.REJECTED) {
                // A slot in another window could accept this item. Keep the source slice until
                // the last window and remember valid-but-full slots separately from rejection.
                if (status == Status.BLOCKED || outcome != Status.BLOCKED) outcome = status;
                targetStart += Math.min(PER_STEP, targetSlots - targetStart);
                if (targetStart < targetSlots) return Status.SEARCHING;
            }
            targetStart = 0;
            sourceStart += scanWidth();
            if (sourceStart < sourceSlots) return Status.SEARCHING;
            sourceStart = 0;
            var completed = outcome;
            outcome = Status.EMPTY;
            return completed;
        }

        private int scanWidth() {
            return Math.min(lastProductive < 0 ? PER_STEP : PER_STEP - 1, sourceSlots - sourceStart);
        }

        int attempts() {
            int width = scanWidth();
            return width + (lastProductive >= 0 && (lastProductive < sourceStart || lastProductive >= sourceStart + width) ? 1 : 0);
        }

        int sourceSlot(int attempt) { return attempt < scanWidth() ? sourceStart + attempt : lastProductive; }

        void afterExtraction(int slot, int attempt) {
            // Reserve one probe for the last productive slot after exploring fresh slots.
            sourceStart += Math.min(attempt + 1, scanWidth());
            if (sourceStart == sourceSlots) sourceStart = 0;
            lastProductive = slot;
            outcome = Status.EMPTY;
        }
    }
}
