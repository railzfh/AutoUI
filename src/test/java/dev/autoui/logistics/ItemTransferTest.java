package dev.autoui.logistics;

import org.junit.jupiter.api.Test;

import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

class ItemTransferTest {
    record Stack(String kind, int count) {
        Stack limit(int count) { return new Stack(kind, count); }
    }

    private static final Stack EMPTY = new Stack("", 0);

    @Test
    void oneCycleRespectsItsBudget() {
        var from = new Inventory(32, new Stack("iron", 32));
        var to = new Inventory(64, EMPTY);
        var result = step(from, to, EMPTY);
        assertEquals(ItemTransfer.Status.MOVED, result.status());
        assertEquals(8, result.moved());
        assertEquals(24, from.stacks[0].count());
        assertEquals(8, to.stacks[0].count());
        assertEquals(0, result.pending().count());
    }

    @Test
    void fullTargetDoesNotExtractAndEmptySourceIsDistinguishable() {
        var from = new Inventory(64, new Stack("iron", 8));
        var to = new Inventory(64, new Stack("stone", 64));
        assertEquals(ItemTransfer.Status.BLOCKED, step(from, to, EMPTY).status());
        assertEquals(8, from.stacks[0].count());
        from.stacks[0] = EMPTY;
        assertEquals(ItemTransfer.Status.EMPTY, step(from, to, EMPTY).status());
    }

    @Test
    void aRejectedFirstStackDoesNotBlockAnAcceptableLaterItem() {
        var from = new Inventory(64, new Stack("iron", 12), new Stack("stone", 12));
        var to = new Inventory(64, new Stack("stone", 61));
        assertEquals(3, step(from, to, EMPTY).moved());
        assertEquals(12, from.stacks[0].count());
        assertEquals(9, from.stacks[1].count());
        assertEquals(64, to.stacks[0].count());
    }

    @Test
    void allInvalidOffersAreRejectedButAValidFullSlotIsBlocked() {
        var from = new Inventory(64, new Stack("iron", 8), EMPTY);
        var to = new Inventory(64, new Stack("stone", 64));
        Predicate<Stack> accepts = stack -> stack.kind().equals("stone");
        var rejected = ItemTransfer.step(2, from::extract, to::insert, accepts, Stack::count, EMPTY, 8);
        assertEquals(ItemTransfer.Status.REJECTED, rejected.status());
        assertEquals(8, from.stacks[0].count());
        from.stacks[1] = new Stack("stone", 4);
        var blocked = ItemTransfer.step(2, from::extract, to::insert, accepts, Stack::count, EMPTY, 8);
        assertEquals(ItemTransfer.Status.BLOCKED, blocked.status());
        assertEquals(4, from.stacks[1].count());
        assertEquals(0, blocked.pending().count());
    }

    @Test
    void aShortWriteRetainsRemainderAndRetriesBeforeExtractingAgain() {
        var from = new Inventory(64, new Stack("iron", 16));
        var to = new Inventory(64, EMPTY);
        to.writeLimit = 2;
        var first = step(from, to, EMPTY);
        assertEquals(2, first.moved());
        assertEquals(6, first.pending().count());
        assertEquals(16, from.stacks[0].count() + to.stacks[0].count() + first.pending().count());
        to.writeLimit = 64;
        var retry = step(from, to, first.pending());
        assertEquals(6, retry.moved());
        assertEquals(0, retry.pending().count());
        assertEquals(8, from.stacks[0].count());
    }

    private static ItemTransfer.Result<Stack> step(Inventory from, Inventory to, Stack pending) {
        return ItemTransfer.step(from.stacks.length, from::extract, to::insert, stack -> true, Stack::count, pending, 8);
    }

    private static final class Inventory {
        final int capacity;
        final Stack[] stacks;
        int writeLimit = Integer.MAX_VALUE;

        Inventory(int capacity, Stack... stacks) {
            this.capacity = capacity;
            this.stacks = stacks;
        }

        Stack extract(int slot, int max, boolean simulate) {
            var current = stacks[slot];
            int count = Math.min(max, current.count());
            if (!simulate) stacks[slot] = current.limit(current.count() - count);
            return current.limit(count);
        }

        Stack insert(Stack stack, boolean simulate) {
            var current = stacks[0];
            if (current.count() != 0 && !current.kind().equals(stack.kind())) return stack;
            int fit = Math.min(capacity - current.count(), stack.count());
            if (!simulate) {
                fit = Math.min(fit, writeLimit);
                stacks[0] = stack.limit(current.count() + fit);
            }
            return stack.limit(stack.count() - fit);
        }
    }
}
