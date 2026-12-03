package dev.autoui.logistics;

import dev.autoui.logistics.model.Status;

/** A bounded range of slot indices with room for one productive slot outside it. */
record TransferSlots(int start, int width, int extra) {
    static final int PER_STEP = 8;

    static TransferSlots contiguous(int slots, int start) {
        return new TransferSlots(start, Math.min(PER_STEP, slots - start), -1);
    }

    private static int scanWidth(int slots, int start) {
        return Math.min(slots > PER_STEP ? PER_STEP - 1 : PER_STEP, slots - start);
    }

    private static TransferSlots scanning(int slots, int start, int productive) {
        int width = scanWidth(slots, start);
        int end = start + width;
        int extra = productive >= 0 && (productive < start || productive >= end) ? productive : end < slots ? end : -1;
        return new TransferSlots(start, width, extra);
    }

    int size() { return width + (extra < 0 ? 0 : 1); }

    int sourceSlot(int attempt, int offset) {
        return attempt < width ? start + (offset + attempt) % width : extra;
    }

    int targetSlot(int attempt) {
        if (extra >= 0 && extra < start) return attempt == 0 ? extra : start + attempt - 1;
        return attempt < width ? start + attempt : extra;
    }

    static final class Cursor {
        private int sourceSlots = -1, targetSlots;
        private int sourceStart, sourceOffset, targetStart;
        private int productiveSource = -1, productiveTarget = -1;
        private boolean retryTargets;
        private Status outcome = Status.EMPTY;

        void prepareSource(int sources) {
            if (sources == sourceSlots) return;
            sourceStart = sourceOffset = targetStart = 0;
            productiveSource = productiveTarget = -1;
            retryTargets = false;
            sourceSlots = sources;
            outcome = Status.EMPTY;
        }

        void prepareTarget(int targets) {
            if (targets == targetSlots) return;
            targetStart = 0;
            productiveTarget = -1;
            retryTargets = false;
            targetSlots = targets;
            outcome = Status.EMPTY;
        }

        TransferSlots sources() { return scanning(sourceSlots, sourceStart, productiveSource); }
        TransferSlots targets() { return scanning(targetSlots, targetStart, productiveTarget); }
        int sourceOffset() { return sourceOffset; }
        int productiveSource() { return productiveSource; }

        void remember(int source, int target) {
            productiveSource = source;
            productiveTarget = target;
        }

        Status advance(int inspected, boolean retry, Status status) {
            if (status == Status.MOVED) outcome = Status.EMPTY;
            else if (status == Status.BLOCKED || (status == Status.REJECTED && outcome != Status.BLOCKED)) outcome = status;

            // The next turn starts at the first unprobed source in this range. Older or pinned
            // slots may spend leftovers, but cannot prevent this prefix from advancing.
            retryTargets |= retry;
            int width = scanWidth(sourceSlots, sourceStart);
            sourceOffset += inspected;
            if (sourceOffset < width) return searching(status);

            // Sweep target ranges for unserved offers even if other sources transferred.
            int nextTarget = targetStart + scanWidth(targetSlots, targetStart);
            boolean nextWindow = retryTargets && nextTarget < targetSlots;
            sourceOffset = 0;
            retryTargets = false;
            if (nextWindow) {
                targetStart = nextTarget;
                return searching(status);
            }
            targetStart = 0;
            sourceStart += width;
            if (sourceStart < sourceSlots) return searching(status);
            sourceStart = 0;
            var completed = outcome;
            outcome = Status.EMPTY;
            return completed;
        }

        private static Status searching(Status status) { return status == Status.EMPTY ? Status.SEARCHING : status; }
    }
}
