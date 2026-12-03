package dev.autoui.logistics.media;

import static dev.autoui.logistics.media.MediaTransferStatus.BLOCKED;
import static dev.autoui.logistics.media.MediaTransferStatus.EMPTY;
import static dev.autoui.logistics.media.MediaTransferStatus.MOVED;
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
    }

    /** The optional return callback is the source's receive operation, not the target's. */
    public static Result step(int budget, boolean canExtract, boolean canReceive, Extract extract, Receive receive,
                              Receive returnToSource) {
        if (budget <= 0) return new Result(EMPTY, 0, 0, 0);
        if (!canExtract) return new Result(UNAVAILABLE, 0, 0, 0);
        if (!canReceive) return new Result(BLOCKED, 0, 0, 0);

        int offered = Math.clamp(extract.extract(budget, true), 0, budget);
        if (offered == 0) return new Result(EMPTY, 0, 0, 0);
        int fit = Math.clamp(receive.receive(offered, true), 0, offered);
        if (fit == 0) return new Result(BLOCKED, 0, 0, 0);

        int extracted = extract.extract(fit, false);
        if (extracted <= 0) return new Result(EMPTY, 0, 0, 0);
        int deliverable = Math.min(extracted, fit);
        int moved = Math.clamp(receive.receive(deliverable, false), 0, deliverable);
        int leftover = extracted - moved;
        int returned = leftover > 0 && returnToSource != null
                ? Math.clamp(returnToSource.receive(leftover, false), 0, leftover) : 0;
        return new Result(moved > 0 ? MOVED : BLOCKED, moved, returned, leftover - returned);
    }
}
