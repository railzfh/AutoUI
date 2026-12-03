package dev.autoui.logistics.media;

import java.util.function.Predicate;

import static dev.autoui.logistics.media.MediaTransferStatus.BLOCKED;
import static dev.autoui.logistics.media.MediaTransferStatus.EMPTY;
import static dev.autoui.logistics.media.MediaTransferStatus.MOVED;
import static dev.autoui.logistics.media.MediaTransferStatus.REJECTED;
import static dev.autoui.logistics.media.MediaTransferStatus.UNAVAILABLE;

/** One bounded transfer of an exact fluid variant. */
public final class FluidTransfer {
    public static final int TANKS_PER_STEP = 64;

    private FluidTransfer() {}

    /** Actual drain is the sum of moved, returned and lost. */
    public record Result(MediaTransferStatus status, int moved, int returned, int lost, int nextSourceTank) {}

    public interface Handler<F> {
        int tanks();
        F fluidInTank(int tank);
        int tankCapacity(int tank);
        F drain(F request, boolean simulate);
        int fill(F stack, boolean simulate);
    }

    public interface StackOps<F> {
        int amount(F stack);
        /** Returns a detached stack with the original identity and the requested amount. */
        F withAmount(F stack, int amount);
        /** Compares fluid identity, including any components but excluding the amount. */
        boolean sameFluid(F first, F second);
    }

    /** Inspects at most one window from sourceStart. A null filter accepts all variants. */
    public static <F> Result step(Handler<F> from, Handler<F> to, StackOps<F> stacks, int budget,
                                   Predicate<F> filter, int sourceStart) {
        if (from == null || to == null || from == to) return new Result(UNAVAILABLE, 0, 0, 0, sourceStart);
        if (budget <= 0) return new Result(EMPTY, 0, 0, 0, sourceStart);
        int tankCount = from.tanks();
        if (tankCount <= 0) return new Result(EMPTY, 0, 0, 0, 0);

        var outcome = EMPTY;
        MediaTransferStatus noFill = null;
        int next = Math.floorMod(sourceStart, tankCount);
        for (int checked = 0; checked < Math.min(tankCount, TANKS_PER_STEP); checked++) {
            F sample = from.fluidInTank(next);
            if (++next == tankCount) next = 0;
            if (amount(stacks, sample) == 0) continue;
            F drained = from.drain(stacks.withAmount(sample, budget), true);
            int offered = Math.min(budget, amount(stacks, drained));
            if (offered == 0 || !stacks.sameFluid(sample, drained)) continue;

            // Keep an untouched identity for the commit even if a capability reuses a mutable stack.
            F offer = stacks.withAmount(drained, offered);
            if (filter != null && !filter.test(stacks.withAmount(offer, offered))) {
                outcome = MediaTransferStatus.merge(outcome, REJECTED);
                continue;
            }
            int fit = Math.clamp(to.fill(stacks.withAmount(offer, offered), true), 0, offered);
            if (fit == 0) {
                if (noFill == null) noFill = diagnoseNoFill(to, stacks);
                outcome = MediaTransferStatus.merge(outcome, noFill);
                continue;
            }

            F actual = from.drain(stacks.withAmount(offer, fit), false);
            int extracted = amount(stacks, actual);
            if (extracted == 0) return new Result(outcome, 0, 0, 0, next);
            boolean matches = stacks.sameFluid(offer, actual);
            int deliverable = Math.min(extracted, fit);
            int moved = matches ? Math.clamp(to.fill(stacks.withAmount(actual, deliverable), false), 0, deliverable) : 0;
            int leftover = extracted - moved;
            int returned = leftover == 0 ? 0
                    : Math.clamp(from.fill(stacks.withAmount(actual, leftover), false), 0, leftover);
            var status = matches ? (moved > 0 ? MOVED : BLOCKED) : UNAVAILABLE;
            return new Result(status, moved, returned, leftover - returned, next);
        }
        return new Result(outcome, 0, 0, 0, next);
    }

    private static <F> MediaTransferStatus diagnoseNoFill(Handler<F> to, StackOps<F> stacks) {
        int limit = Math.min(to.tanks(), TANKS_PER_STEP);
        for (int tank = 0; tank < limit; tank++) {
            if (amount(stacks, to.fluidInTank(tank)) == 0 && to.tankCapacity(tank) > 0) return REJECTED;
        }
        return BLOCKED;
    }

    private static <F> int amount(StackOps<F> stacks, F stack) {
        return stack == null ? 0 : Math.max(0, stacks.amount(stack));
    }
}
