package dev.autoui.logistics;

import dev.autoui.logistics.dag.ParallelDispatchMode;

import java.util.Arrays;

/** One logical edge visit may test at most sources + targets - 1 pairs and stops on any commit. */
final class ParallelDispatch {
    enum Outcome { NEXT_SOURCE, NEXT_TARGET, INCOMPATIBLE, USED, REFUNDED, STOP }

    @FunctionalInterface
    interface Attempt {
        Outcome tryPair(int source, int target);
    }

    private int nextSource, nextTarget, retrySource, retryTarget;
    private boolean retrying;
    private int[] rowTargets;
    private int rowVisits;

    void run(int[] sources, ParallelDispatchMode sourceMode, int[] targets, ParallelDispatchMode targetMode, Attempt attempt) {
        boolean escrow = sources[0] < 0;
        boolean rotateSource = !escrow && sourceMode == ParallelDispatchMode.ROUND_ROBIN;
        boolean rotateTarget = targetMode == ParallelDispatchMode.ROUND_ROBIN;
        boolean matrix = rotateSource && rotateTarget && sources.length > 1 && targets.length > 1;
        if (matrix && rowTargets != null) {
            runMatrix(sources, targets, attempt);
            return;
        }
        int source = rotateSource ? nextSource : 0, firstTarget = nextTarget;
        int target = firstTarget;
        int sourceVisits = 0, targetVisits = 0, remaining = sources.length + targets.length - 1;
        boolean resume = !escrow && sources.length > 1 && retrying;
        boolean incompatible = false;
        while (remaining > (resume && incompatible ? 1 : 0) && sourceVisits < sources.length && targetVisits < targets.length) {
            remaining--;
            var outcome = attempt.tryPair(sources[source], targets[target]);
            switch (outcome) {
                case USED, REFUNDED -> {
                    int following = after(target, targets.length);
                    if (matrix && outcome == Outcome.REFUNDED) trackRows(sources.length, firstTarget);
                    if (matrix && rowTargets != null) rowTargets[source] = following;
                    used(escrow, rotateSource ? after(source, sources.length) : 0,
                            rotateTarget || outcome == Outcome.REFUNDED ? following : 0);
                    return;
                }
                case STOP -> { return; }
                case NEXT_SOURCE -> {
                    sourceVisits++;
                    source = after(source, sources.length);
                }
                case NEXT_TARGET, INCOMPATIBLE -> {
                    if (outcome == Outcome.INCOMPATIBLE) {
                        incompatible = true;
                        if (matrix) trackRows(sources.length, firstTarget);
                    }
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
            if (outcome == Outcome.USED || outcome == Outcome.REFUNDED) {
                int following = after(retryTarget, targets.length);
                if (matrix && rowTargets != null) rowTargets[retrySource] = following;
                used(false, rotateSource ? after(retrySource, sources.length) : 0,
                        rotateTarget || outcome == Outcome.REFUNDED ? following : 0);
                return;
            }
            if (outcome == Outcome.STOP) return;
            retryTarget = outcome == Outcome.NEXT_SOURCE ? firstTarget : after(retryTarget, targets.length);
            if (retryTarget == firstTarget) retrySource = after(retrySource, sources.length);
        }
    }

    private void trackRows(int count, int firstTarget) {
        if (rowTargets != null) return;
        rowTargets = new int[count];
        Arrays.fill(rowTargets, firstTarget);
    }

    private void runMatrix(int[] sources, int[] targets, Attempt attempt) {
        // A success on one row must not rewind another row's receiver search.
        int remaining = sources.length + targets.length - 1;
        for (int rows = 0; rows < sources.length && remaining > 0; remaining--) {
            int source = nextSource, target = rowTargets[source];
            var outcome = attempt.tryPair(sources[source], targets[target]);
            if (outcome == Outcome.STOP) return;
            if (outcome != Outcome.NEXT_SOURCE) rowTargets[source] = after(target, targets.length);
            if (outcome == Outcome.USED || outcome == Outcome.REFUNDED) {
                rowVisits = 0;
                used(false, after(source, sources.length), rowTargets[source]);
                return;
            }
            if (outcome == Outcome.NEXT_SOURCE || ++rowVisits == targets.length) {
                rowVisits = 0;
                nextSource = after(source, sources.length);
                rows++;
            }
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
