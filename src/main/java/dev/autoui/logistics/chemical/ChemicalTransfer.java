package dev.autoui.logistics.chemical;

import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.dag.ThresholdRule.Mode;
import dev.autoui.logistics.media.MediaCommitAccess;
import dev.autoui.logistics.media.MediaTransferStatus;
import net.minecraft.resources.ResourceLocation;

import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static dev.autoui.logistics.media.MediaTransferStatus.*;

/** A simulated and accounted long-quantity move between two exact chemical tanks. */
public final class ChemicalTransfer {
    public static final int TANKS_PER_STEP = 64;

    private ChemicalTransfer() {}

    /** Lost also covers quantities at risk after an execute call with an unknowable outcome. */
    public record Result(MediaTransferStatus status, long moved, long returned, long lost, boolean unobserved) {}

    /** A pair of rotating endpoints, without capability or world references. */
    public static final class Cursor {
        private int sources = -1, source, sourceLeft;
        private int target, targetCount, remaining;
        private MediaTransferStatus outcome = EMPTY;
        private ResourceLocation chemical;
        private boolean rejected;

        private void prepareSource(int count) {
            if (sources != count) {
                sources = count;
                source = 0;
                restartSource();
            }
            if (sourceLeft == 0) {
                sourceLeft = count;
                outcome = EMPTY;
            }
        }

        private void completeSource(MediaTransferStatus status) {
            source = next(source, sources);
            sourceLeft--;
            outcome = MediaTransferStatus.merge(outcome, status);
            remaining = 0;
        }

        private void restartSource() {
            sourceLeft = remaining = 0;
        }

        private void completeTarget() {
            target = next(target, targetCount);
            remaining--;
        }

        private Result observed() { return idle(outcome, sourceLeft > 0); }

        private void beginTarget(ResourceLocation id, int count) {
            if (targetCount != count && outcome != EMPTY) {
                // Receiver observations for earlier source tanks no longer establish refusal.
                sourceLeft = sources;
                outcome = EMPTY;
            }
            if (remaining == 0 || !id.equals(chemical) || targetCount != count) {
                chemical = id;
                targetCount = remaining = count;
                rejected = false;
            }
            target = Math.floorMod(target, count);
        }
    }

    /** Limits each side to one tank window. The destination is only opened for a routed sample. */
    public static Result step(ChemicalPort from, Supplier<ChemicalPort> destination, long budget,
                              Predicate<ChemicalStack> route, Cursor cursor, ThresholdRule rule,
                              Consumer<Boolean> accessingSource) {
        return step(from, destination, budget, route, cursor, rule, accessingSource, MediaCommitAccess.UNGUARDED);
    }

    public static Result step(ChemicalPort from, Supplier<ChemicalPort> destination, long budget,
                              Predicate<ChemicalStack> route, Cursor cursor, ThresholdRule rule,
                              Consumer<Boolean> accessingSource, MediaCommitAccess access) {
        if (from == null) {
            cursor.restartSource();
            return idle(UNAVAILABLE, false);
        }
        if (budget <= 0) return idle(EMPTY, false);
        accessingSource.accept(true);
        int tanks = ChemicalStorage.tanks(from);
        cursor.prepareSource(tanks);
        if (tanks == 0) return idle(EMPTY, false);
        ChemicalStorage.Snapshot sourceSnapshot = null;
        if (rule.mode() == Mode.SOURCE_ABOVE) {
            sourceSnapshot = ChemicalStorage.snapshot(from, tanks, rule);
            budget = sourceSnapshot == null ? -1 : sourceSnapshot.clip(rule, budget);
            if (budget <= 0) {
                cursor.restartSource();
                return idle(budget == 0 ? THRESHOLD_MET : UNAVAILABLE, false);
            }
        }

        int sourceLimit = Math.min(cursor.sourceLeft, TANKS_PER_STEP);
        for (int checked = 0; checked < sourceLimit; checked++) {
            int tank = cursor.source;
            var stock = sourceSnapshot == null ? ChemicalStorage.contents(from, tank) : sourceSnapshot.stacks()[tank];
            if (stock.isEmpty() || !route.test(stock)) {
                cursor.completeSource(EMPTY);
                access.beginProbeSequence();
                continue;
            }
            long requested = Math.min(stock.amount(), budget);
            var offered = from.extract(tank, requested, true);
            if (!validReply(stock, requested, offered)) throw new IllegalStateException("Invalid simulated chemical extract");
            if (offered.isEmpty()) {
                cursor.completeSource(EMPTY);
                access.beginProbeSequence();
                continue;
            }
            var result = offerToDestination(from, tank, destination.get(), offered, cursor, rule, accessingSource, access);
            if (result.unobserved()) return result;
            cursor.completeSource(result.status());
            if (result.moved() != 0 || result.returned() != 0 || result.lost() != 0
                    || result.status() == UNAVAILABLE || result.status() == THRESHOLD_MET) {
                cursor.restartSource();
                return result;
            }
            return cursor.observed();
        }
        return cursor.observed();
    }

    private static Result offerToDestination(ChemicalPort from, int sourceTank, ChemicalPort to, ChemicalStack offered,
                                             Cursor cursor, ThresholdRule rule, Consumer<Boolean> accessingSource,
                                             MediaCommitAccess access) {
        if (to == null) return idle(UNAVAILABLE, false);
        accessingSource.accept(true);
        var sourceIdentity = from.backingIdentity();
        accessingSource.accept(false);
        if (sourceIdentity == to.backingIdentity()) return idle(UNAVAILABLE, false);
        int tanks = ChemicalStorage.tanks(to);
        if (tanks == 0) return idle(UNAVAILABLE, false);
        ChemicalStorage.Snapshot snapshot = null;
        if (rule.mode() == Mode.TARGET_BELOW) {
            snapshot = ChemicalStorage.snapshot(to, tanks, rule);
            long allowed = snapshot == null ? -1 : snapshot.clip(rule, offered.amount());
            if (allowed <= 0) return idle(allowed == 0 ? THRESHOLD_MET : UNAVAILABLE, false);
            if (allowed < offered.amount()) offered = offered.withAmount(allowed);
        }
        return offer(from, sourceTank, to, tanks, snapshot, offered, cursor, rule, accessingSource, access);
    }

    private static Result offer(ChemicalPort from, int sourceTank, ChemicalPort to, int tanks,
                                ChemicalStorage.Snapshot snapshot, ChemicalStack offer, Cursor cursor, ThresholdRule rule,
                                Consumer<Boolean> accessingSource, MediaCommitAccess access) {
        accessingSource.accept(true);
        var sourceIdentity = from.tankIdentity(sourceTank);
        if (sourceIdentity == null) return idle(UNAVAILABLE, false);
        accessingSource.accept(false);
        cursor.beginTarget(offer.id(), tanks);
        for (int checked = 0; checked < TANKS_PER_STEP && cursor.remaining > 0;
             checked++, cursor.completeTarget(), access.beginProbeSequence()) {
            int tank = cursor.target;
            var targetIdentity = to.tankIdentity(tank);
            if (targetIdentity == null || targetIdentity == sourceIdentity) {
                if (tanks == 1) return idle(UNAVAILABLE, false);
                continue;
            }
            var stored = snapshot == null ? ChemicalStorage.contents(to, tank) : snapshot.stacks()[tank];
            if (!stored.isEmpty() && !stored.id().equals(offer.id())) continue;
            long capacity = snapshot == null ? ChemicalStorage.capacity(to, tank, stored.amount()) : snapshot.capacities()[tank];
            long limit = Math.min(offer.amount(), capacity - stored.amount());
            if (limit == 0) continue;
            var request = offer.withAmount(limit);
            long fit = accepted(request, to.insert(tank, request, true));
            if (fit == 0) {
                cursor.rejected = true;
                continue;
            }
            if (access.budgeted() && rule.mode() != Mode.NONE) {
                boolean reserve = rule.mode() == Mode.SOURCE_ABOVE;
                accessingSource.accept(reserve);
                if (!access.current(reserve)) return idle(UNAVAILABLE, false);
                var buffer = reserve ? from : to;
                var current = ChemicalStorage.snapshot(buffer, ChemicalStorage.tanks(buffer), rule);
                fit = current == null ? -1 : current.clip(rule, fit);
                if (fit <= 0) return idle(fit == 0 ? THRESHOLD_MET : UNAVAILABLE, false);
            }
            boolean recheckTarget = access.budgeted() && rule.mode() == Mode.TARGET_BELOW;
            if (!access.reserve(3, recheckTarget ? 1 + 2 * tanks : 0)) throw MediaCommitAccess.Deferred.BUDGET;
            Result result;
            try {
                result = commit(from, sourceTank, to, tank, request, fit, accessingSource, access,
                        recheckTarget ? rule : ThresholdRule.NONE, tanks);
            } finally {
                access.settle();
            }
            cursor.completeTarget();
            cursor.remaining = 0;
            return result;
        }
        // The source tank only advances after its receiver sweep completes.
        return idle(cursor.rejected ? REJECTED : BLOCKED, cursor.remaining > 0);
    }

    private static Result commit(ChemicalPort from, int sourceTank, ChemicalPort to, int targetTank, ChemicalStack request,
                                 long fit, Consumer<Boolean> accessingSource, MediaCommitAccess access,
                                 ThresholdRule targetRule, int approvedTanks) {
        ChemicalStack actual;
        accessingSource.accept(true);
        if (!access.beforeExtract()) return idle(UNAVAILABLE, false);
        try {
            actual = from.extract(sourceTank, fit, false);
        } catch (RuntimeException uncertainExtract) {
            return new Result(UNAVAILABLE, 0, 0, fit, false);
        }
        // An over-reported count is not a trustworthy payload to insert or refund.
        if (actual == null || actual.amount() > fit) return new Result(UNAVAILABLE, 0, 0, fit, false);
        if (actual.isEmpty()) return idle(EMPTY, false);
        boolean expected = request.id().equals(actual.id());
        boolean targetCurrent = false;
        long moved = 0;
        if (expected) {
            accessingSource.accept(false);
            long allowed = actual.amount();
            if (targetRule.mode() == Mode.TARGET_BELOW) {
                allowed = 0;
                try {
                    if (access.current(false) && ChemicalStorage.tanks(to) == approvedTanks) {
                        var snapshot = ChemicalStorage.snapshot(to, approvedTanks, targetRule);
                        if (snapshot != null) allowed = snapshot.clip(targetRule, actual.amount());
                    }
                } catch (RuntimeException unreadableStock) {
                    // No delivery has started; the known extraction can still be refunded.
                }
            }
            targetCurrent = allowed > 0 && access.beforeWrite(false);
            if (targetCurrent) {
                try {
                    var delivery = actual.withAmount(allowed);
                    moved = accepted(delivery, to.insert(targetTank, delivery, false));
                } catch (RuntimeException uncertainInsert) {
                    // No refund when the target may already have consumed the material.
                    return new Result(UNAVAILABLE, 0, 0, actual.amount(), false);
                }
            }
        }
        long remainder = actual.amount() - moved;
        long returned = 0;
        if (remainder > 0) {
            accessingSource.accept(true);
            var refund = actual.withAmount(remainder);
            if (!access.beforeWrite(true)) return new Result(UNAVAILABLE, moved, 0, remainder, false);
            try {
                returned = accepted(refund, from.insert(sourceTank, refund, false));
            } catch (RuntimeException uncertainRefund) {
                return new Result(UNAVAILABLE, moved, 0, remainder, false);
            }
        }
        var status = !targetCurrent ? UNAVAILABLE : moved > 0 ? MOVED : BLOCKED;
        return new Result(status, moved, returned, remainder - returned, false);
    }

    private static long accepted(ChemicalStack offer, ChemicalStack remainder) {
        if (!validReply(offer, offer.amount(), remainder)) throw new IllegalStateException("Invalid chemical insert remainder");
        return offer.amount() - remainder.amount();
    }

    private static boolean validReply(ChemicalStack expected, long max, ChemicalStack reply) {
        return reply != null && (reply.isEmpty() || reply.amount() <= max && expected.id().equals(reply.id()));
    }

    private static Result idle(MediaTransferStatus status, boolean unobserved) { return new Result(status, 0, 0, 0, unobserved); }
    private static int next(int tank, int count) { return tank + 1 == count ? 0 : tank + 1; }
}
