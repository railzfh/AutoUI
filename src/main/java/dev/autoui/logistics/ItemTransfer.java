package dev.autoui.logistics;

import java.util.function.Predicate;
import java.util.function.ToIntFunction;

final class ItemTransfer {
    enum Status { MOVED, EMPTY, BLOCKED, REJECTED }
    record Result<S>(Status status, int moved, S pending) {}
    @FunctionalInterface interface Extract<S> { S from(int slot, int count, boolean simulate); }
    @FunctionalInterface interface Insert<S> { S into(S stack, boolean simulate); }

    static <S> Result<S> step(int sourceSlots, Extract<S> extract, Insert<S> insert, Predicate<S> accepts,
                              ToIntFunction<S> count, S pending, int budget) {
        if (count.applyAsInt(pending) > 0) {
            return accepts.test(pending) ? deliver(insert, count, pending) : new Result<>(Status.REJECTED, 0, pending);
        }
        boolean valid = false, rejected = false;
        for (int slot = 0; slot < sourceSlots; slot++) {
            S offer = extract.from(slot, budget, true);
            int offered = count.applyAsInt(offer);
            if (offered == 0) continue;
            if (!accepts.test(offer)) {
                rejected = true;
                continue;
            }
            valid = true;
            int room = offered - count.applyAsInt(insert.into(offer, true));
            if (room <= 0) continue;
            S extracted = extract.from(slot, room, false);
            if (count.applyAsInt(extracted) > 0) return deliver(insert, count, extracted);
        }
        return new Result<>(valid ? Status.BLOCKED : rejected ? Status.REJECTED : Status.EMPTY, 0, pending);
    }

    private static <S> Result<S> deliver(Insert<S> insert, ToIntFunction<S> count, S stack) {
        int offered = count.applyAsInt(stack);
        S leftover = insert.into(stack, false);
        int moved = offered - count.applyAsInt(leftover);
        return new Result<>(moved > 0 ? Status.MOVED : Status.BLOCKED, moved, leftover);
    }
}
