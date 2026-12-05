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

    /** Both scan windows, scoped to one pair of endpoints. */
    public static final class TargetCursor<F> {
        private int sourceCount = -1, sourceNext, sourceLeft;
        private int tanks = -1, next, remaining;
        private F targetVariant;
        private MediaTransferStatus outcome = EMPTY;
        private boolean searching, rejected;

        public boolean searching() { return searching; }
        public int nextSourceTank() { return sourceNext; }

        private void prepareSource(int count, int start) {
            if (count != sourceCount || start != sourceNext) {
                sourceCount = count;
                restartSource(start);
            }
            if (sourceLeft == 0) {
                sourceLeft = count;
                outcome = EMPTY;
            }
        }

        private void prepareTarget(int count) {
            if (count == tanks) return;
            if (outcome != EMPTY) {
                // Receiver observations for earlier source tanks no longer establish refusal.
                sourceLeft = sourceCount;
                outcome = EMPTY;
            }
            tanks = count;
            next = 0;
            clearTarget();
        }

        private void beginTarget(F variant, StackOps<F> stacks) {
            if (targetVariant != null && stacks.sameFluid(targetVariant, variant)) return;
            targetVariant = variant;
            remaining = tanks;
            rejected = false;
        }

        private void completeTarget() {
            next = after(next, tanks);
            remaining--;
        }

        private void clearTarget() {
            targetVariant = null;
            remaining = 0;
            rejected = false;
        }

        private void completeSource(int nextSource, MediaTransferStatus status) {
            sourceNext = nextSource;
            sourceLeft--;
            outcome = MediaTransferStatus.merge(outcome, status);
            clearTarget();
        }

        private void restartSource(int nextSource) {
            sourceNext = nextSource;
            sourceLeft = 0;
            searching = false;
            clearTarget();
        }

        private Result observed(MediaTransferStatus current) {
            searching = sourceLeft > 0;
            return new Result(MediaTransferStatus.merge(outcome, current), 0, 0, 0, sourceNext);
        }

        private Result stop(MediaTransferStatus status, int nextSource) {
            restartSource(nextSource);
            return new Result(status, 0, 0, 0, nextSource);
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
        return step(from, to, stacks, budget, filter, sourceStart, rule, new TargetCursor<>());
    }

    public static <F> Result step(Handler<F> from, Handler<F> to, StackOps<F> stacks, int budget,
                                  Predicate<F> filter, int sourceStart, ThresholdRule rule, TargetCursor<F> cursor) {
        if (to == null || from == to) return cursor.stop(UNAVAILABLE, sourceStart);
        return step(from, stacks, budget, filter, sourceStart, () -> to, rule, cursor);
    }

    /** Resolves the gated destination only after a concrete source sample belongs to this edge. */
    static <F> Result step(Handler<F> from, StackOps<F> stacks, int budget, Predicate<F> filter,
                           int sourceStart, Supplier<Handler<F>> destination, ThresholdRule rule) {
        return step(from, stacks, budget, filter, sourceStart, destination, rule, new TargetCursor<>());
    }

    static <F> Result step(Handler<F> from, StackOps<F> stacks, int budget, Predicate<F> filter, int sourceStart,
                           Supplier<Handler<F>> destination, ThresholdRule rule, TargetCursor<F> cursor) {
        return step(from, stacks, budget, filter, sourceStart, destination, rule, cursor, MediaCommitAccess.UNGUARDED);
    }

    static <F> Result step(Handler<F> from, StackOps<F> stacks, int budget, Predicate<F> filter, int sourceStart,
                           Supplier<Handler<F>> destination, ThresholdRule rule, TargetCursor<F> cursor,
                           MediaCommitAccess access) {
        cursor.searching = false;
        if (from == null) return cursor.stop(UNAVAILABLE, sourceStart);
        if (budget <= 0) return new Result(EMPTY, 0, 0, 0, sourceStart);
        int tankCount = from.tanks();
        if (tankCount == 0) return cursor.stop(EMPTY, 0);
        boolean indexedSource = from.indexed();
        if (tankCount < 0 || tankCount > TANKS_PER_STEP && !indexedSource) return cursor.stop(UNAVAILABLE, sourceStart);

        cursor.prepareSource(tankCount, Math.floorMod(sourceStart, tankCount));
        Handler<F> to = null;
        boolean indexedTarget = false;
        boolean aggregateSource = !indexedSource && tankCount > 1;
        int sourceLimit = Math.min(cursor.sourceLeft, TANKS_PER_STEP), targetLeft = TANKS_PER_STEP;
        for (int checked = 0; checked < sourceLimit; checked++) {
            int source = cursor.sourceNext;
            int next = after(source, tankCount);
            F sample = from.fluidInTank(source);
            int sampledAmount = amount(stacks, sample);
            if (sampledAmount == 0) {
                cursor.completeSource(next, EMPTY);
                access.beginProbeSequence();
                continue;
            }
            // Keep this routed identity private, even if a provider reuses its simulated reply on execute.
            F identity = stacks.withAmount(sample, sampledAmount);
            if (filter != null && !filter.test(identity)) {
                cursor.completeSource(next, EMPTY);
                access.beginProbeSequence();
                continue;
            }
            if (to == null) {
                to = destination.get();
                if (to == null || to == from) return cursor.stop(UNAVAILABLE, next);
                int targetCount = to.tanks();
                indexedTarget = to.indexed();
                if (targetCount <= 0 || targetCount > TANKS_PER_STEP && !indexedTarget) {
                    return cursor.stop(UNAVAILABLE, next);
                }
                cursor.prepareTarget(targetCount);
                if (rule.mode() != ThresholdRule.Mode.NONE) {
                    boolean reserve = rule.mode() == ThresholdRule.Mode.SOURCE_ABOVE;
                    budget = clip(reserve ? from : to, stacks, rule, budget, reserve ? tankCount : targetCount);
                    if (budget <= 0) return cursor.stop(budget == 0 ? THRESHOLD_MET : UNAVAILABLE, next);
                }
            }
            int request = aggregateSource ? budget : Math.min(sampledAmount, budget);
            F drained = drain(from, indexedSource, source, stacks.withAmount(identity, request), true);
            int offered = amount(stacks, drained);
            if (offered == 0) {
                cursor.completeSource(next, EMPTY);
                access.beginProbeSequence();
                if (aggregateSource) break;
                continue;
            }
            if (offered > request || !stacks.sameFluid(identity, drained)) {
                throw new IllegalStateException("Invalid simulated fluid extraction");
            }
            cursor.beginTarget(identity, stacks);
            boolean aggregateTarget = !indexedTarget && cursor.tanks > 1;
            while (cursor.remaining > 0 && targetLeft > 0) {
                int target = cursor.next;
                targetLeft--;
                int fit = fill(to, indexedTarget, target, stacks.withAmount(identity, offered), true);
                if (fit < 0 || fit > offered) throw new IllegalStateException("Invalid simulated fluid insertion");
                if (fit > 0) {
                    if (access.budgeted() && rule.mode() != ThresholdRule.Mode.NONE) {
                        boolean reserve = rule.mode() == ThresholdRule.Mode.SOURCE_ABOVE;
                        if (!access.current(reserve)) return cursor.stop(UNAVAILABLE, next);
                        var buffer = reserve ? from : to;
                        fit = clip(buffer, stacks, rule, fit, buffer.tanks());
                        if (fit <= 0) return cursor.stop(fit == 0 ? THRESHOLD_MET : UNAVAILABLE, next);
                    }
                    boolean recheckTarget = access.budgeted() && rule.mode() == ThresholdRule.Mode.TARGET_BELOW;
                    int probes = recheckTarget ? 1 + cursor.tanks * (rule.unit() == ThresholdRule.Unit.PERCENT ? 2 : 1) : 0;
                    if (!access.reserve(3, probes)) throw MediaCommitAccess.Deferred.BUDGET;
                    Result result;
                    try {
                        result = commit(from, indexedSource, source, to, indexedTarget, target, stacks, identity, fit,
                                next, access, recheckTarget ? rule : ThresholdRule.NONE, cursor.tanks);
                    } finally {
                        access.settle();
                    }
                    cursor.completeTarget();
                    if (result.status() == EMPTY) {
                        cursor.completeSource(next, EMPTY);
                        return cursor.observed(EMPTY);
                    }
                    cursor.restartSource(next);
                    return result;
                }
                access.endProbeSequence();
                if (aggregateTarget) {
                    cursor.remaining = 0;
                    // This typed simulation covered the whole face. Do not repeat it for each tank.
                    for (int i = 0; !access.budgeted() && i < cursor.tanks; i++) {
                        if (amount(stacks, to.fluidInTank(i)) == 0 && to.tankCapacity(i) > 0) {
                            cursor.rejected = true;
                            break;
                        }
                    }
                } else {
                    cursor.completeTarget();
                    if (amount(stacks, to.fluidInTank(target)) == 0 && to.tankCapacity(target) > 0) {
                        cursor.rejected = true;
                    }
                }
                access.beginProbeSequence();
            }
            var refusal = cursor.rejected ? REJECTED : BLOCKED;
            // Keep the candidate pinned until its receiver sweep is complete.
            if (cursor.remaining > 0) return cursor.observed(refusal);
            cursor.completeSource(next, refusal);
            if (aggregateSource || aggregateTarget || targetLeft == 0) break;
        }
        return cursor.observed(EMPTY);
    }

    private static <F> int clip(Handler<F> buffer, StackOps<F> stacks, ThresholdRule rule, int budget, int tanks) {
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

    private static <F> Result commit(Handler<F> from, boolean indexedSource, int source,
                                    Handler<F> to, boolean indexedTarget, int target, StackOps<F> stacks, F identity,
                                    int fit, int next, MediaCommitAccess access, ThresholdRule targetRule, int approvedTanks) {
        F request = stacks.withAmount(identity, fit);
        if (!access.beforeExtract()) return new Result(UNAVAILABLE, 0, 0, 0, next);
        F actual;
        int extracted;
        try {
            actual = drain(from, indexedSource, source, request, false);
            extracted = amount(stacks, actual);
        } catch (RuntimeException uncertainDrain) {
            return new Result(UNAVAILABLE, 0, 0, fit, next);
        }
        if (extracted > fit) return new Result(UNAVAILABLE, 0, 0, fit, next);
        if (extracted == 0) return new Result(EMPTY, 0, 0, 0, next);
        F delivery = null;
        int deliverable = 0;
        try {
            if (stacks.sameFluid(identity, actual)) {
                int allowed = extracted;
                if (targetRule.mode() == ThresholdRule.Mode.TARGET_BELOW) {
                    allowed = 0;
                    if (access.current(false)) {
                        int tanks = to.tanks();
                        if (tanks == approvedTanks) allowed = clip(to, stacks, targetRule, extracted, tanks);
                    }
                }
                if (allowed > 0) {
                    delivery = stacks.withAmount(actual, allowed);
                    deliverable = allowed;
                }
            }
        } catch (RuntimeException unreadableVariant) {
            // The amount is known, so only the original tank may receive a refund.
        }
        boolean targetCurrent = delivery != null && access.beforeWrite(false);
        int moved = 0;
        try {
            if (targetCurrent) moved = fill(to, indexedTarget, target, delivery, false);
        } catch (RuntimeException uncertainFill) {
            // Retrying or refunding an unaccounted write could duplicate fluid.
            return new Result(UNAVAILABLE, 0, 0, extracted, next);
        }
        if (moved < 0 || moved > deliverable) {
            return new Result(UNAVAILABLE, 0, 0, extracted, next);
        }
        int leftover = extracted - moved;
        int returned = 0;
        try {
            if (leftover > 0) {
                F refund = stacks.withAmount(actual, leftover);
                if (!access.beforeWrite(true)) return new Result(UNAVAILABLE, moved, 0, leftover, next);
                returned = fill(from, indexedSource, source, refund, false);
            }
        } catch (RuntimeException uncertainRefund) {
            return new Result(UNAVAILABLE, moved, 0, leftover, next);
        }
        if (returned < 0 || returned > leftover) return new Result(UNAVAILABLE, moved, 0, leftover, next);
        var status = !targetCurrent ? UNAVAILABLE : moved > 0 ? MOVED : BLOCKED;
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
