package dev.autoui.logistics;

import dev.autoui.logistics.DagLineState.Transit;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.model.Status;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.function.Predicate;

final class DagItemExecution {
    private static final int PACKET_LIMIT = 64;

    private DagItemExecution() {}

    interface Destination {
        IItemHandler open();
        boolean accepts(ItemStack stack);
        TransferSlots.TargetCursor slots();
        void accessing(boolean source);
        void failed();
        default boolean portCurrent(boolean source) { return true; }

        /** Called immediately before a real capability write, whatever it eventually returns. */
        default void attemptedWrite(boolean sourcePort) {}
    }

    static int deliverPending(LiveLineData data, Transit transit, Destination destination, int budget, ThresholdRule rule) {
        transit.moved = 0;
        if (budget <= 0) return 0;
        destination.accessing(false);
        try {
            var target = destination.open();
            if (target == null) return 0;
            if (!destination.accepts(transit.pending)) {
                transit.state = "rejected";
                return 0;
            }
            // A source reserve only constrains extraction, not delivery from the existing escrow.
            if (rule.mode() == ThresholdRule.Mode.TARGET_BELOW) {
                budget = BufferCapacity.clipItems(target, rule, budget);
                if (budget <= 0) return waitForThreshold(transit, budget);
            }
            var cursor = destination.slots();
            int slots = target.getSlots();
            if (slots <= 0) return waitForThreshold(transit, -1);
            cursor.prepareDelivery(slots);
            int start = cursor.deliveryStart;
            var outputs = TransferSlots.contiguous(slots, start);
            var delivered = deliver(data, transit, target, outputs, budget, destination, rule);
            int next = start + outputs.width();
            if (transit.pending.isEmpty()) cursor.deliveryStart = 0;
            else cursor.deliveryStart = delivered.moved() > 0 ? start : next == slots ? 0 : next;
            return delivered.moved() + delivered.unknown();
        } catch (RuntimeException unusableProbe) {
            destination.failed();
            transit.state = "unavailable";
            return 0;
        }
    }

    static int transfer(LiveLineData data, Transit transit, IItemHandler source, Destination destination,
                        Predicate<ItemStack> routed, int budget, ThresholdRule rule, TransferSlots.Cursor cursor) {
        return transfer(data, transit, source, destination, routed, budget, rule, cursor, null, null);
    }

    static int transfer(LiveLineData data, Transit transit, IItemHandler source, Destination destination,
                        Predicate<ItemStack> routed, int budget, ThresholdRule rule, TransferSlots.Cursor cursor,
                        DagSourceRound.Source observations, TransferSlots.HintScope hint) {
        transit.moved = 0;
        transit.partialScan = false;
        if (budget <= 0) return 0;
        destination.accessing(true);
        try {
            int slots = observations == null ? source.getSlots() : observations.itemSlots(source);
            if (slots <= 0) {
                cursor.prepareHints(source, slots, null);
                return waitForThreshold(transit, -1);
            }
            cursor.prepareSource(slots);
            cursor.prepareHints(source, slots, hint);
        } catch (RuntimeException unusableProbe) {
            destination.failed();
            transit.state = "unavailable";
            return 0;
        }
        var inputs = cursor.sources();
        IItemHandler target = null;
        TransferSlots outputs = null;
        int offset = cursor.sourceOffset(), inspected = 0, spent = 0;
        int bestMove = 0, bestSource = -1, bestTarget = -1;
        int productive = cursor.productiveSource();
        boolean testedProductive = productive < 0;
        boolean probedTarget = false, retryTarget = false;
        int extraPackets = TransferSlots.PER_STEP - 1;
        var outcome = Status.EMPTY;
        try {
            scan:
            for (int attempt = 0; attempt < inputs.size() && spent < budget; attempt++) {
                if (offset + attempt < inputs.width()) inspected++;
                int slot = inputs.sourceSlot(attempt, offset);
                testedProductive |= slot == productive;
                boolean repeat = false;
                do {
                    int remaining = budget - spent;
                    int request = Math.min(PACKET_LIMIT, remaining);
                    destination.accessing(true);
                    if (!destination.portCurrent(true)) throw new IllegalStateException("Source capability invalidated");
                    if (!repeat && cursor.skipRejected(slot, source, hint)) continue scan;
                    var observed = observations == null ? null : observations.item(slot, request, false);
                    var offer = observed == null ? simulate(source, slot, request) : observed.stack();
                    if (offer.isEmpty()) continue scan;
                    if (!routed.test(offer)) {
                        if (observed == null || !observed.reused()) cursor.rememberRejected(slot, source, offer);
                        continue scan;
                    }
                    if (observed != null && observed.reused()) {
                        // A sibling may have committed after the sweep. Cached stock only selects candidates.
                        offer = observations.item(slot, request, true).stack();
                        if (offer.isEmpty()) continue scan;
                        if (!routed.test(offer)) {
                            cursor.rememberRejected(slot, source, offer);
                            continue scan;
                        }
                    }
                    if (target == null) {
                        destination.accessing(false);
                        target = destination.open();
                        if (target == null || target == source) return 0;
                        if (rule.mode() != ThresholdRule.Mode.NONE) {
                            boolean reserve = rule.mode() == ThresholdRule.Mode.SOURCE_ABOVE;
                            destination.accessing(reserve);
                            budget = BufferCapacity.clipItems(reserve ? source : target, rule, budget);
                            if (budget <= 0) return waitForThreshold(transit, budget);
                            remaining = budget;
                        }
                        destination.accessing(false);
                        int slots = target.getSlots();
                        if (slots <= 0) return waitForThreshold(transit, -1);
                        cursor.prepareTarget(slots);
                        outputs = cursor.targets();
                    }
                    if (offer.getCount() > remaining) offer = offer.copyWithCount(remaining);
                    destination.accessing(false);
                    if (!destination.accepts(offer)) {
                        if (outcome == Status.EMPTY) outcome = Status.REJECTED;
                        continue scan;
                    }
                    probedTarget = true;
                    var simulation = insert(target, outputs, offer, true, destination, rule);
                    int room = simulation.moved();
                    if (room <= 0) {
                        retryTarget = true;
                        if (simulation.valid()) outcome = Status.BLOCKED;
                        else if (outcome == Status.EMPTY) outcome = Status.REJECTED;
                        continue scan;
                    }
                    // Other slots can change inside a provider callback, even with the same sided handle.
                    if (rule.mode() != ThresholdRule.Mode.NONE) {
                        boolean reserve = rule.mode() == ThresholdRule.Mode.SOURCE_ABOVE;
                        destination.accessing(reserve);
                        if (!destination.portCurrent(reserve)) throw new IllegalStateException("Threshold access revoked");
                        room = BufferCapacity.clipItems(reserve ? source : target, rule, room);
                        if (room <= 0) {
                            if (spent == 0) return waitForThreshold(transit, room);
                            if (room < 0) outcome = Status.UNAVAILABLE;
                            break scan;
                        }
                    }
                    destination.accessing(false);
                    if (!destination.portCurrent(false)) throw new IllegalStateException("Destination capability invalidated");
                    destination.accessing(true);
                    if (!destination.portCurrent(true)) throw new IllegalStateException("Source capability invalidated");
                    var expected = offer.copy();
                    ItemStack extracted;
                    try {
                        destination.attemptedWrite(true);
                        extracted = source.extractItem(slot, room, false);
                    } catch (RuntimeException unknownCommit) {
                        extracted = null;
                    }
                    if (extracted == null) {
                        destination.failed();
                        spent += room;
                        fault(data, transit, "lost", room);
                        break scan;
                    }
                    if (extracted.isEmpty()) continue scan;
                    transit.pending = extracted.copy();
                    data.setDirty();
                    if (!matchesExtraction(expected, extracted, room)) {
                        // The real extraction disagreed with simulation. Never deliver it under a different rule.
                        destination.failed();
                        spent += room;
                        fault(data, transit, "rejected", 0);
                        break scan;
                    }
                    int amount = extracted.getCount();
                    spent += amount;
                    destination.accessing(false);
                    var delivered = deliver(data, transit, target, outputs, amount, destination, rule);
                    if (delivered.moved() > bestMove || (slot == productive && delivered.moved() == remaining)) {
                        bestMove = delivered.moved();
                        bestSource = slot;
                        bestTarget = delivered.productiveSlot();
                    }
                    if (!transit.pending.isEmpty() || transit.fault != null) break scan;
                    repeat = spent < budget && extraPackets > 0 && amount == Math.min(request, expected.getMaxStackSize());
                    if (repeat) extraPackets--;
                } while (repeat);
            }
        } catch (RuntimeException unusableProbe) {
            // A later probe failing must not refund earlier extractions to sibling edges.
            destination.failed();
            outcome = Status.UNAVAILABLE;
        }
        // A fair slot spending the whole allowance is not evidence that the old fallback dried up.
        if (testedProductive && bestMove > 0) cursor.remember(bestSource, bestTarget);
        var observed = cursor.advance(inspected, probedTarget, retryTarget, spent > 0 ? Status.MOVED : outcome);
        if (outcome == Status.UNAVAILABLE) transit.state = "unavailable";
        else if (spent == 0) {
            transit.partialScan = observed == Status.SEARCHING;
            transit.state = switch (observed) {
                case BLOCKED -> "blocked";
                case REJECTED -> "rejected";
                case SEARCHING -> "waiting";
                default -> "empty";
            };
        }
        return spent;
    }

    static ItemStack simulate(IItemHandler source, int slot, int request) {
        var offer = source.extractItem(slot, request, true);
        if (offer == null || !offer.isEmpty() && offer.getCount() > Math.min(request, offer.getMaxStackSize())) {
            throw new IllegalStateException("Invalid simulated item extraction");
        }
        return offer;
    }

    private static boolean matchesExtraction(ItemStack expected, ItemStack extracted, int limit) {
        try {
            return extracted.getCount() <= limit && ItemStack.isSameItemSameComponents(expected, extracted);
        } catch (RuntimeException unreadableVariant) {
            return false;
        }
    }

    private static int waitForThreshold(Transit transit, int allowance) {
        transit.state = allowance == 0 ? "threshold_met" : "unavailable";
        return 0;
    }

    private static Delivery deliver(LiveLineData data, Transit transit, IItemHandler target, TransferSlots outputs,
                                    int budget, Destination destination, ThresholdRule rule) {
        var pending = transit.pending;
        int amount = Math.min(pending.getCount(), budget);
        var result = insert(target, outputs, pending.copyWithCount(amount), false, destination, rule);
        int accounted = result.moved() + result.unknown();
        transit.moved += result.moved();
        if (accounted > 0) {
            transit.pending = pending.copyWithCount(pending.getCount() - accounted);
            data.setDirty();
        }
        if (result.unknown() > 0) fault(data, transit, "lost", result.unknown());
        else transit.state = transit.pending.isEmpty() ? "running" : "held";
        return result;
    }

    private static void fault(LiveLineData data, Transit transit, String reason, int lost) {
        transit.fault = reason;
        transit.lost = lost;
        data.setDirty();
    }

    private record Delivery(int moved, int unknown, boolean valid, int productiveSlot) {}

    private static Delivery insert(IItemHandler target, TransferSlots outputs, ItemStack stack, boolean simulate,
                                   Destination destination, ThresholdRule rule) {
        int remaining = stack.getCount(), productiveSlot = -1, bestCount = 0;
        boolean valid = false;
        for (int attempt = 0; remaining > 0 && attempt < outputs.size(); attempt++) {
            int slot = outputs.targetSlot(attempt);
            int request = remaining;
            try {
                if (!destination.portCurrent(false)) throw new IllegalStateException("Destination capability invalidated");
                if (!target.isItemValid(slot, stack)) continue;
                if (!simulate && rule.mode() == ThresholdRule.Mode.TARGET_BELOW) {
                    request = BufferCapacity.clipItems(target, rule, remaining);
                    if (request <= 0) break; // Retain anything already extracted in escrow.
                }
                if (!simulate && !destination.portCurrent(false)) throw new IllegalStateException("Destination access revoked");
            } catch (RuntimeException unavailableSlot) {
                if (simulate) throw unavailableSlot;
                destination.failed();
                break;
            }
            int leftover;
            try {
                var offered = stack.copyWithCount(request);
                if (!simulate) destination.attemptedWrite(false);
                var rest = target.insertItem(slot, offered, simulate);
                if (rest == null || !rest.isEmpty() && (!ItemStack.isSameItemSameComponents(stack, rest)
                        || rest.getCount() > request)) {
                    throw new IllegalStateException("Invalid item insertion remainder");
                }
                leftover = rest.getCount();
            } catch (RuntimeException unknownCommit) {
                if (simulate) throw unknownCommit;
                // A mutating call may already have accepted these items. They cannot be retried safely.
                destination.failed();
                return new Delivery(stack.getCount() - remaining, request, valid, productiveSlot);
            }
            // Some sided wrappers defer recipe validation to insertion even for an empty slot.
            int inserted = request - leftover;
            valid |= !simulate || inserted > 0 || !target.getStackInSlot(slot).isEmpty() || target.getSlotLimit(slot) <= 0;
            if (!simulate && inserted > bestCount) {
                bestCount = inserted;
                productiveSlot = slot;
            }
            remaining -= inserted;
        }
        return new Delivery(stack.getCount() - remaining, 0, valid, productiveSlot);
    }
}
