package dev.autoui.logistics.media;

import java.util.function.IntUnaryOperator;

import static dev.autoui.logistics.media.MediaTransferStatus.BLOCKED;
import static dev.autoui.logistics.media.MediaTransferStatus.EMPTY;
import static dev.autoui.logistics.media.MediaTransferStatus.MOVED;
import static dev.autoui.logistics.media.MediaTransferStatus.THRESHOLD_MET;
import static dev.autoui.logistics.media.MediaTransferStatus.UNAVAILABLE;

/** One bounded energy transfer between a source and a target. */
public final class EnergyTransfer {
    private EnergyTransfer() {}

    /** Actual extraction is the sum of moved, returned and lost. */
    public record Result(MediaTransferStatus status, int moved, int returned, int lost) {}

    @FunctionalInterface
    public interface Extract {
        int extract(int maxExtract, boolean simulate);
    }

    @FunctionalInterface
    public interface Receive {
        int receive(int maxReceive, boolean simulate);
        /** Optional capability probe used only before a refund. */
        default boolean canReceive() { return true; }
    }

    /** The optional return callback is the source's receive operation, not the target's. */
    public static Result step(int budget, boolean canExtract, boolean canReceive, Extract extract, Receive receive,
                              Receive returnToSource) {
        return step(budget, canExtract, canReceive, extract, receive, returnToSource, MediaCommitAccess.UNGUARDED);
    }

    static Result step(int budget, boolean canExtract, boolean canReceive, Extract extract, Receive receive,
                       Receive returnToSource, MediaCommitAccess access) {
        return step(budget, canExtract, canReceive, extract, receive, returnToSource, access, null, null, 0);
    }

    static Result step(int budget, boolean canExtract, boolean canReceive, Extract extract, Receive receive,
                       Receive returnToSource, MediaCommitAccess access, IntUnaryOperator extractionLimit,
                       IntUnaryOperator deliveryLimit, int deliveryProbes) {
        if (budget <= 0) return new Result(EMPTY, 0, 0, 0);
        if (!canExtract) return new Result(UNAVAILABLE, 0, 0, 0);
        int offered = Math.clamp(extract.extract(budget, true), 0, budget);
        if (offered == 0) return new Result(EMPTY, 0, 0, 0);
        if (!canReceive) return new Result(BLOCKED, 0, 0, 0);
        int fit = Math.clamp(receive.receive(offered, true), 0, offered);
        if (fit == 0) return new Result(BLOCKED, 0, 0, 0);
        if (extractionLimit != null) {
            fit = extractionLimit.applyAsInt(fit);
            if (fit <= 0) return new Result(fit == 0 ? THRESHOLD_MET : UNAVAILABLE, 0, 0, 0);
        }

        if (!access.reserve(returnToSource == null ? 2 : 3, deliveryProbes + (returnToSource == null ? 0 : 1))) {
            throw MediaCommitAccess.Deferred.BUDGET;
        }
        try {
            return commit(fit, extract, receive, returnToSource, access, deliveryLimit);
        } finally {
            access.settle();
        }
    }

    private static Result commit(int fit, Extract extract, Receive receive, Receive returnToSource,
                                 MediaCommitAccess access, IntUnaryOperator deliveryLimit) {
        if (!access.beforeExtract()) return new Result(UNAVAILABLE, 0, 0, 0);
        int extracted;
        try {
            extracted = extract.extract(fit, false);
        } catch (RuntimeException uncertainExtract) {
            return new Result(UNAVAILABLE, 0, 0, fit);
        }
        if (extracted < 0 || extracted > fit) return new Result(UNAVAILABLE, 0, 0, fit);
        if (extracted == 0) return new Result(EMPTY, 0, 0, 0);
        int deliverable = extracted;
        boolean targetCurrent = true;
        if (deliveryLimit != null) {
            targetCurrent = access.current(false);
            if (targetCurrent) {
                try {
                    deliverable = Math.max(0, deliveryLimit.applyAsInt(deliverable));
                } catch (RuntimeException unreadableStock) {
                    targetCurrent = false;
                }
            }
        }
        int moved = 0;
        try {
            if (targetCurrent && deliverable > 0) {
                targetCurrent = access.beforeWrite(false);
                if (targetCurrent) moved = receive.receive(deliverable, false);
            }
        } catch (RuntimeException uncertainReceive) {
            return new Result(UNAVAILABLE, 0, 0, extracted);
        }
        if (moved < 0 || moved > deliverable) return new Result(UNAVAILABLE, 0, 0, extracted);
        int leftover = extracted - moved;
        int returned = 0;
        if (leftover > 0 && returnToSource != null) {
            if (!access.current(true)) return new Result(UNAVAILABLE, moved, 0, leftover);
            try {
                if (returnToSource.canReceive()) {
                    // The eligibility query itself can call back into the world.
                    if (!access.beforeWrite(true)) return new Result(UNAVAILABLE, moved, 0, leftover);
                    returned = returnToSource.receive(leftover, false);
                }
            } catch (RuntimeException uncertainRefund) {
                return new Result(UNAVAILABLE, moved, 0, leftover);
            }
        }
        if (returned < 0 || returned > leftover) return new Result(UNAVAILABLE, moved, 0, leftover);
        var status = !targetCurrent ? UNAVAILABLE : moved > 0 ? MOVED : BLOCKED;
        return new Result(status, moved, returned, leftover - returned);
    }
}
