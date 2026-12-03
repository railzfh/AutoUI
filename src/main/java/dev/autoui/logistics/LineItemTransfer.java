package dev.autoui.logistics;

import dev.autoui.logistics.LiveLineData.Leg;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineNetwork.Result;
import dev.autoui.logistics.LiveLineNetwork.Status;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;

import java.util.function.Predicate;

final class LineItemTransfer {
    static final int ITEMS_PER_CYCLE = 8;

    private LineItemTransfer() {}

    static void transfer(LiveLineData data, Line line, Leg leg, long tick, BlockPos source, IItemHandler from,
                         BlockPos target, IItemHandler to, int budget, Predicate<ItemStack> inputFilter) {
        if (from == to || (from == null && leg.pending.isEmpty())) {
            leg.result = new Result(Status.UNAVAILABLE, 0);
            return;
        }
        boolean delivering = !leg.pending.isEmpty();
        int sourceSlots = delivering ? 0 : from.getSlots(), targetSlots = to.getSlots();
        TransferSlots.Cursor cursor = null;
        if (sourceSlots > TransferSlots.PER_STEP || targetSlots > TransferSlots.PER_STEP) {
            cursor = delivering ? leg.pendingSlotsByTarget.computeIfAbsent(target, key -> new TransferSlots.Cursor())
                    : leg.slotsByPair.computeIfAbsent(new Leg.SlotPair(source, target), key -> new TransferSlots.Cursor());
            cursor.prepare(sourceSlots, targetSlots);
        }
        int firstSource = cursor == null ? 0 : cursor.sourceStart;
        int firstTarget = cursor == null ? 0 : cursor.targetStart;
        var targetWindow = targetSlots <= TransferSlots.PER_STEP ? to
                : new TransferSlots(to, firstTarget, Math.min(TransferSlots.PER_STEP, targetSlots - firstTarget));
        var pending = leg.pending;
        int deferred = Math.max(0, pending.getCount() - budget);
        var result = ItemTransfer.step(Math.min(TransferSlots.PER_STEP, sourceSlots - firstSource),
                (slot, count, simulate) -> from.extractItem(firstSource + slot, count, simulate),
                (stack, simulate) -> ItemHandlerHelper.insertItemStacked(targetWindow, stack.copy(), simulate),
                stack -> (inputFilter == null || inputFilter.test(stack)) && LiveLineService.accepts(targetWindow, stack),
                ItemStack::getCount, deferred == 0 ? pending : pending.copyWithCount(budget), budget);
        var remainder = deferred == 0 ? result.pending() : pending.copyWithCount(deferred + result.pending().getCount());
        if (!ItemStack.matches(pending, remainder)) {
            leg.pending = remainder;
            if (delivering && remainder.isEmpty()) leg.pendingSlotsByTarget.clear();
            data.setDirty();
        }
        var status = switch (result.status()) {
            case MOVED -> Status.MOVED;
            case EMPTY -> Status.EMPTY;
            case BLOCKED -> Status.BLOCKED;
            case REJECTED -> Status.REJECTED;
        };
        if (cursor != null) status = cursor.advance(status);
        leg.result = new Result(status, result.moved());
        if (result.moved() > 0) {
            if (leg == line.feed) line.telemetry.recordFeed(tick, result.moved());
            else line.telemetry.recordOutput(tick, result.moved());
        }
    }

}
