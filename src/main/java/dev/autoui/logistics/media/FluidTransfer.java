package dev.autoui.logistics.media;

import dev.autoui.logistics.dag.ThresholdRule;

import java.util.function.Predicate;
import java.util.function.Supplier;

import static dev.autoui.logistics.media.MediaTransferStatus.BLOCKED;
import static dev.autoui.logistics.media.MediaTransferStatus.EMPTY;
import static dev.autoui.logistics.media.MediaTransferStatus.MOVED;
import static dev.autoui.logistics.media.MediaTransferStatus.REJECTED;
import static dev.autoui.logistics.media.MediaTransferStatus.THRESHOLD_MET;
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
        return step(from, to, stacks, budget, filter, sourceStart, ThresholdRule.NONE);
    }

    public static <F> Result step(Handler<F> from, Handler<F> to, StackOps<F> stacks, int budget,
                                  Predicate<F> filter, int sourceStart, ThresholdRule rule) {
        if (from == null || to == null || from == to) return new Result(UNAVAILABLE, 0, 0, 0, sourceStart);
        return step(from, stacks, budget, filter, sourceStart, () -> to, rule);
    }

    /** Resolves the gated destination only after a concrete source sample belongs to this edge. */
    static <F> Result step(Handler<F> from, StackOps<F> stacks, int budget, Predicate<F> filter,
                           int sourceStart, Supplier<Handler<F>> destination, ThresholdRule rule) {
        if (budget <= 0) return new Result(EMPTY, 0, 0, 0, sourceStart);
        int tankCount = from.tanks();
        if (tankCount <= 0) return new Result(EMPTY, 0, 0, 0, 0);

        var outcome = EMPTY;
        Handler<F> to = null;
        MediaTransferStatus noFill = null;
        int next = Math.floorMod(sourceStart, tankCount);
        for (int checked = 0; checked < Math.min(tankCount, TANKS_PER_STEP); checked++) {
            F sample = from.fluidInTank(next);
            if (++next == tankCount) next = 0;
            int sampledAmount = amount(stacks, sample);
            if (sampledAmount == 0) continue;
            F identity = stacks.withAmount(sample, sampledAmount);
            if (filter != null && !filter.test(identity)) {
                outcome = MediaTransferStatus.merge(outcome, REJECTED);
                continue;
            }
            if (to == null) {
                to = destination.get();
                if (to == null || to == from) return new Result(UNAVAILABLE, 0, 0, 0, next);
                if (rule.mode() != ThresholdRule.Mode.NONE) {
                    budget = clip(rule.mode() == ThresholdRule.Mode.TARGET_BELOW ? to : from, stacks, rule, budget);
                    if (budget <= 0) return new Result(budget == 0 ? THRESHOLD_MET : UNAVAILABLE, 0, 0, 0, next);
                }
            }
            F drained = from.drain(stacks.withAmount(identity, budget), true);
            int offered = Math.min(budget, amount(stacks, drained));
            if (offered == 0 || !stacks.sameFluid(identity, drained)) continue;

            F offer = stacks.withAmount(drained, offered);
            int fit = Math.clamp(to.fill(stacks.withAmount(offer, offered), true), 0, offered);
            if (fit == 0) {
                if (noFill == null) noFill = diagnoseNoFill(to, stacks);
                outcome = MediaTransferStatus.merge(outcome, noFill);
                continue;
            }

            return commit(from, to, stacks, offer, fit, next, outcome);
        }
        return new Result(outcome, 0, 0, 0, next);
    }

    private static <F> int clip(Handler<F> buffer, StackOps<F> stacks, ThresholdRule rule, int budget) {
        int tanks = buffer.tanks();
        if (tanks <= 0 || tanks > TANKS_PER_STEP) return -1;
        long contents = 0, capacity = 0;
        for (int tank = 0; tank < tanks; tank++) {
            F fluid = buffer.fluidInTank(tank);
            if (fluid == null) return -1;
            int amount = amount(stacks, fluid);
            contents += amount;
            if (rule.unit() == ThresholdRule.Unit.PERCENT) {
                int limit = buffer.tankCapacity(tank);
                if (limit < 0 || limit == 0 && amount > 0) return -1;
                capacity += limit;
            }
        }
        return rule.clip(budget, contents, capacity);
    }

    private static <F> Result commit(Handler<F> from, Handler<F> to, StackOps<F> stacks, F offer, int fit,
                                    int next, MediaTransferStatus outcome) {
        F actual;
        try {
            actual = from.drain(stacks.withAmount(offer, fit), false);
        } catch (RuntimeException uncertainDrain) {
            return new Result(UNAVAILABLE, 0, 0, fit, next);
        }
        if (actual == null) return new Result(UNAVAILABLE, 0, 0, fit, next);
        int extracted = amount(stacks, actual);
        if (extracted == 0) return new Result(outcome, 0, 0, 0, next);
        boolean matches = stacks.sameFluid(offer, actual);
        int deliverable = Math.min(extracted, fit);
        int moved = 0;
        try {
            if (matches) moved = to.fill(stacks.withAmount(actual, deliverable), false);
        } catch (RuntimeException uncertainFill) {
            // Retrying or refunding an unaccounted write could duplicate fluid.
            return new Result(UNAVAILABLE, 0, 0, extracted, next);
        }
        if (moved < 0 || moved > deliverable) return new Result(UNAVAILABLE, 0, 0, extracted, next);
        int leftover = extracted - moved;
        int returned = 0;
        try {
            if (leftover > 0) returned = from.fill(stacks.withAmount(actual, leftover), false);
        } catch (RuntimeException uncertainRefund) {
            return new Result(UNAVAILABLE, moved, 0, leftover, next);
        }
        if (returned < 0 || returned > leftover) return new Result(UNAVAILABLE, moved, 0, leftover, next);
        var status = matches ? (moved > 0 ? MOVED : BLOCKED) : UNAVAILABLE;
        return new Result(status, moved, returned, leftover - returned, next);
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
