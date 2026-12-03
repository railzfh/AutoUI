package dev.autoui.logistics;

import dev.autoui.logistics.dag.ParallelDispatchMode;

/** One logical edge visit may test at most sources + targets - 1 pairs and stops on any commit. */
final class ParallelDispatch {
    enum Outcome { NEXT_SOURCE, NEXT_TARGET, INCOMPATIBLE, USED, STOP }

    @FunctionalInterface
    interface Attempt {
        Outcome tryPair(int source, int target);
    }

    private int nextSource, nextTarget, retrySource, retryTarget;
    private boolean retrying;

    void run(int[] sources, ParallelDispatchMode sourceMode, int[] targets, ParallelDispatchMode targetMode, Attempt attempt) {
        boolean escrow = sources[0] < 0;
        boolean rotateSource = !escrow && sourceMode == ParallelDispatchMode.ROUND_ROBIN;
        boolean rotateTarget = targetMode == ParallelDispatchMode.ROUND_ROBIN;
        int source = rotateSource ? nextSource : 0, firstTarget = rotateTarget ? nextTarget : 0;
        int target = firstTarget;
        int sourceVisits = 0, targetVisits = 0, remaining = sources.length + targets.length - 1;
        boolean resume = !escrow && sources.length > 1 && retrying;
        boolean incompatible = false;
        while (remaining > (resume && incompatible ? 1 : 0) && sourceVisits < sources.length && targetVisits < targets.length) {
            remaining--;
            var outcome = attempt.tryPair(sources[source], targets[target]);
            switch (outcome) {
                case USED -> {
                    used(escrow, rotateSource ? after(source, sources.length) : 0,
                            rotateTarget ? after(target, targets.length) : 0);
                    return;
                }
                case STOP -> { return; }
                case NEXT_SOURCE -> {
                    sourceVisits++;
                    source = after(source, sources.length);
                }
                case NEXT_TARGET, INCOMPATIBLE -> {
                    incompatible |= outcome == Outcome.INCOMPATIBLE;
                    targetVisits++;
                    target = after(target, targets.length);
                }
            }
        }
        if (escrow || sources.length == 1) return;
        boolean exhausted = sourceVisits == sources.length || targetVisits == targets.length;
        if (!incompatible && (!resume || exhausted)) {
            retrying = false;
            return;
        }

        // Only a pair-specific miss justifies trying earlier receivers with a different source.
        // Preserve the preferred pass and continue the search across visits with the same linear quota.
        if (!resume) {
            retrySource = after(source, sources.length);
            retryTarget = firstTarget;
        }
        retrying = true;
        for (; remaining > 0; remaining--) {
            var outcome = attempt.tryPair(sources[retrySource], targets[retryTarget]);
            if (outcome == Outcome.USED) {
                used(false, rotateSource ? after(retrySource, sources.length) : 0,
                        rotateTarget ? after(retryTarget, targets.length) : 0);
                return;
            }
            if (outcome == Outcome.STOP) return;
            retryTarget = outcome == Outcome.NEXT_SOURCE ? firstTarget : after(retryTarget, targets.length);
            if (retryTarget == firstTarget) retrySource = after(retrySource, sources.length);
        }
    }

    private void used(boolean escrow, int source, int target) {
        if (!escrow) {
            nextSource = source;
            retrying = false;
        }
        nextTarget = target;
    }

    private static int after(int index, int length) { return index + 1 == length ? 0 : index + 1; }
}
