package dev.autoui.logistics;

import dev.autoui.logistics.LiveLineNetwork.Status;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;

/** A bounded view of a handler for one transfer attempt. */
record TransferSlots(IItemHandler backing, int start, int size) implements IItemHandler {
    static final int PER_STEP = 64;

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
        private Status outcome = Status.EMPTY;

        void prepare(int sources, int targets) {
            if (sources == sourceSlots && targets == targetSlots) return;
            sourceStart = targetStart = 0;
            sourceSlots = sources;
            targetSlots = targets;
            outcome = Status.EMPTY;
        }

        Status advance(Status status, boolean pending) {
            if (pending) {
                if (status == Status.BLOCKED) targetStart += Math.min(PER_STEP, targetSlots - targetStart);
                if (targetStart == targetSlots) targetStart = 0;
                return status;
            }
            if (status == Status.MOVED) {
                outcome = Status.EMPTY;
                return status;
            }
            if (status == Status.BLOCKED) {
                // Finish checking destinations for the current source slice before moving to another slice.
                targetStart += Math.min(PER_STEP, targetSlots - targetStart);
                if (targetStart < targetSlots) return Status.SEARCHING;
                outcome = Status.BLOCKED;
            } else if (status == Status.REJECTED && outcome != Status.BLOCKED) {
                outcome = Status.REJECTED;
            }
            targetStart = 0;
            sourceStart += Math.min(PER_STEP, sourceSlots - sourceStart);
            if (sourceStart < sourceSlots) return Status.SEARCHING;
            sourceStart = 0;
            var completed = outcome;
            outcome = Status.EMPTY;
            return completed;
        }
    }
}
