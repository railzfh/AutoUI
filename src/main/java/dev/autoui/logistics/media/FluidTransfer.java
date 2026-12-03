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

    /** Receiver rotation and an incomplete search, scoped to one pair of endpoints. */
    public static final class TargetCursor {
        private int tanks = -1, next, remaining, sourceTank = -1;
        private boolean searching;

        public boolean searching() { return searching; }

        private void prepare(int count) {
            if (count == tanks) return;
            tanks = count;
            next = 0;
            clearSearch();
        }

        private void begin(int source) {
            if (sourceTank == source) return;
            sourceTank = source;
            remaining = tanks;
        }

        private int nextTank() {
            int tank = next;
            next = after(tank, tanks);
            remaining--;
            return tank;
        }

        private void clearSearch() {
            sourceTank = -1;
            remaining = 0;
        }
    }

    public interface Handler<F> {
        int tanks();
        F fluidInTank(int tank);
        int tankCapacity(int tank);
        F drain(F request, boolean simulate);
        int fill(F stack, boolean simulate);

        /** Banks larger than one scan window must provide bounded, tank-local operations. */
        default boolean indexed() { return false; }
        default F drainTank(int tank, F request, boolean simulate) { throw new UnsupportedOperationException(); }
        default int fillTank(int tank, F stack, boolean simulate) { throw new UnsupportedOperationException(); }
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
        return step(from, to, stacks, budget, filter, sourceStart, rule, new TargetCursor());
    }

    public static <F> Result step(Handler<F> from, Handler<F> to, StackOps<F> stacks, int budget,
                                  Predicate<F> filter, int sourceStart, ThresholdRule rule, TargetCursor cursor) {
        if (to == null || from == to) {
            cursor.searching = false;
            return new Result(UNAVAILABLE, 0, 0, 0, sourceStart);
        }
        return step(from, stacks, budget, filter, sourceStart, () -> to, rule, cursor);
    }

    /** Resolves the gated destination only after a concrete source sample belongs to this edge. */
    static <F> Result step(Handler<F> from, StackOps<F> stacks, int budget, Predicate<F> filter,
                           int sourceStart, Supplier<Handler<F>> destination, ThresholdRule rule) {
        return step(from, stacks, budget, filter, sourceStart, destination, rule, new TargetCursor());
    }

    static <F> Result step(Handler<F> from, StackOps<F> stacks, int budget, Predicate<F> filter, int sourceStart,
                           Supplier<Handler<F>> destination, ThresholdRule rule, TargetCursor cursor) {
        cursor.searching = false;
        if (from == null) return new Result(UNAVAILABLE, 0, 0, 0, sourceStart);
        if (budget <= 0) return new Result(EMPTY, 0, 0, 0, sourceStart);
        int tankCount = from.tanks();
        if (tankCount == 0) return new Result(EMPTY, 0, 0, 0, 0);
        boolean indexedSource = from.indexed();
        if (tankCount < 0 || tankCount > TANKS_PER_STEP && !indexedSource) return new Result(UNAVAILABLE, 0, 0, 0, sourceStart);

        var outcome = EMPTY;
        Handler<F> to = null;
        boolean indexedTarget = false;
        if (cursor.sourceTank >= tankCount) cursor.clearSearch();
        int next = cursor.sourceTank >= 0 ? cursor.sourceTank : Math.floorMod(sourceStart, tankCount);
        int sourceLimit = Math.min(tankCount, TANKS_PER_STEP), targetLeft = TANKS_PER_STEP;
        for (int checked = 0; checked < sourceLimit; checked++) {
            int source = next;
            next = after(source, tankCount);
            F sample = from.fluidInTank(source);
            int sampledAmount = amount(stacks, sample);
            if (sampledAmount == 0) {
                cursor.clearSearch();
                continue;
            }
            F identity = stacks.withAmount(sample, sampledAmount);
            if (filter != null && !filter.test(identity)) {
                cursor.clearSearch();
                continue;
            }
            if (to == null) {
                to = destination.get();
                if (to == null || to == from) return new Result(UNAVAILABLE, 0, 0, 0, next);
                int targetCount = to.tanks();
                indexedTarget = to.indexed();
                if (targetCount <= 0 || targetCount > TANKS_PER_STEP && !indexedTarget) {
                    return new Result(UNAVAILABLE, 0, 0, 0, next);
                }
                cursor.prepare(targetCount);
                if (rule.mode() != ThresholdRule.Mode.NONE) {
                    boolean reserve = rule.mode() == ThresholdRule.Mode.SOURCE_ABOVE;
                    budget = clip(reserve ? from : to, stacks, rule, budget, reserve ? tankCount : targetCount);
                    if (budget <= 0) return new Result(budget == 0 ? THRESHOLD_MET : UNAVAILABLE, 0, 0, 0, next);
                }
            }
            int request = Math.min(sampledAmount, budget);
            F drained = drain(from, indexedSource, source, stacks.withAmount(identity, request), true);
            int offered = amount(stacks, drained);
            if (offered == 0) {
                cursor.clearSearch();
                if (!indexedSource && tankCount > 1) return new Result(outcome, 0, 0, 0, next);
                continue;
            }
            if (offered > request || !stacks.sameFluid(identity, drained)) {
                throw new IllegalStateException("Invalid simulated fluid extraction");
            }
            cursor.begin(source);
            var refusal = BLOCKED;
            while (cursor.remaining > 0 && targetLeft > 0) {
                int target = cursor.nextTank();
                targetLeft--;
                int fit = fill(to, indexedTarget, target, stacks.withAmount(drained, offered), true);
                if (fit < 0 || fit > offered) throw new IllegalStateException("Invalid simulated fluid insertion");
                if (fit > 0) {
                    cursor.clearSearch();
                    return commit(from, indexedSource, source, to, indexedTarget, target, stacks, drained, fit, next, outcome);
                }
                if (!indexedTarget && cursor.tanks > 1) {
                    // This typed simulation covered the whole face. Do not repeat it for each tank.
                    for (int i = 0; i < cursor.tanks; i++) {
                        if (amount(stacks, to.fluidInTank(i)) == 0 && to.tankCapacity(i) > 0) {
                            refusal = REJECTED;
                            break;
                        }
                    }
                    cursor.clearSearch();
                    return new Result(MediaTransferStatus.merge(outcome, refusal), 0, 0, 0, next);
                }
                if (amount(stacks, to.fluidInTank(target)) == 0 && to.tankCapacity(target) > 0) refusal = REJECTED;
            }
            outcome = MediaTransferStatus.merge(outcome, refusal);
            if (cursor.remaining > 0) {
                // Finish this source tank's receiver sweep before trying a different source tank.
                // Advancing both in lockstep could repeatedly miss the only compatible pair.
                cursor.searching = true;
                return new Result(outcome, 0, 0, 0, source);
            }
            cursor.clearSearch();
            if (!indexedSource && tankCount > 1) return new Result(outcome, 0, 0, 0, next);
            if (targetLeft == 0 && checked + 1 < sourceLimit) {
                cursor.searching = true;
                return new Result(outcome, 0, 0, 0, next);
            }
        }
        cursor.searching = tankCount > sourceLimit;
        return new Result(outcome, 0, 0, 0, next);
    }

    private static <F> int clip(Handler<F> buffer, StackOps<F> stacks, ThresholdRule rule, int budget, int tanks) {
        if (tanks > TANKS_PER_STEP) return -1;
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

    private static <F> Result commit(Handler<F> from, boolean indexedSource, int source,
                                    Handler<F> to, boolean indexedTarget, int target, StackOps<F> stacks, F offer, int fit,
                                    int next, MediaTransferStatus outcome) {
        F actual;
        int extracted;
        try {
            actual = drain(from, indexedSource, source, stacks.withAmount(offer, fit), false);
            extracted = amount(stacks, actual);
        } catch (RuntimeException uncertainDrain) {
            return new Result(UNAVAILABLE, 0, 0, fit, next);
        }
        if (extracted == 0) return new Result(outcome, 0, 0, 0, next);
        boolean matches;
        try {
            matches = extracted <= fit && stacks.sameFluid(offer, actual);
        } catch (RuntimeException unreadableVariant) {
            matches = false; // The amount is known, so only the original tank may receive a refund.
        }
        int moved = 0;
        try {
            if (matches) moved = fill(to, indexedTarget, target, stacks.withAmount(actual, extracted), false);
        } catch (RuntimeException uncertainFill) {
            // Retrying or refunding an unaccounted write could duplicate fluid.
            return new Result(UNAVAILABLE, 0, 0, extracted, next);
        }
        if (moved < 0 || moved > extracted) return new Result(UNAVAILABLE, 0, 0, extracted, next);
        int leftover = extracted - moved;
        int returned = 0;
        try {
            if (leftover > 0) returned = fill(from, indexedSource, source, stacks.withAmount(actual, leftover), false);
        } catch (RuntimeException uncertainRefund) {
            return new Result(UNAVAILABLE, moved, 0, leftover, next);
        }
        if (returned < 0 || returned > leftover) return new Result(UNAVAILABLE, moved, 0, leftover, next);
        var status = matches ? (moved > 0 ? MOVED : BLOCKED) : UNAVAILABLE;
        return new Result(status, moved, returned, leftover - returned, next);
    }

    private static <F> F drain(Handler<F> handler, boolean indexed, int tank, F stack, boolean simulate) {
        return indexed ? handler.drainTank(tank, stack, simulate) : handler.drain(stack, simulate);
    }

    private static <F> int fill(Handler<F> handler, boolean indexed, int tank, F stack, boolean simulate) {
        return indexed ? handler.fillTank(tank, stack, simulate) : handler.fill(stack, simulate);
    }

    private static <F> int amount(StackOps<F> stacks, F stack) {
        int amount = stack == null ? -1 : stacks.amount(stack);
        if (amount < 0) throw new IllegalStateException("Invalid fluid sample");
        return amount;
    }

    private static int after(int index, int count) { return index + 1 == count ? 0 : index + 1; }
}
