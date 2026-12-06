package dev.autoui.logistics;

import dev.autoui.logistics.dag.ParallelDispatchMode;

import java.util.Arrays;

/** One logical edge visit may test at most sources + targets - 1 pairs and stops on any commit. */
final class ParallelDispatch {
    enum Outcome { NEXT_SOURCE, NEXT_TARGET, INCOMPATIBLE, USED, REFUNDED, STOP, DEFERRED }

    @FunctionalInterface
    interface Attempt {
        Outcome tryPair(int source, int target);
    }

    private int nextSource, nextTarget, retrySource, retryTarget;
    private boolean retrying;
    private int[] rowTargets;
    private int rowVisits;
    private Sweep suspended;

    void cancelSuspension() { suspended = null; }

    void resetSearch() {
        cancelSuspension();
        retrying = false;
        rowTargets = null;
        rowVisits = 0;
    }

    private enum Pass { PREFERRED, RETRY, MATRIX }

    /** Only compact member IDs and the unfinished pair survive a budget pause. */
    private record Sweep(int[] sources, int[] targets, boolean rotateSource, boolean rotateTarget, Pass pass,
                         int remaining, int source, int target, int sourceVisits, int targetVisits, boolean incompatible) {
        boolean matches(int[] inputs, int[] outputs, boolean roundSource, boolean roundTarget) {
            return rotateSource == roundSource && rotateTarget == roundTarget
                    && Arrays.equals(sources, inputs) && Arrays.equals(targets, outputs);
        }
    }

    void run(int[] sources, ParallelDispatchMode sourceMode, int[] targets, ParallelDispatchMode targetMode, Attempt attempt) {
        boolean escrow = sources[0] < 0;
        boolean rotateSource = !escrow && sourceMode == ParallelDispatchMode.ROUND_ROBIN;
        boolean rotateTarget = targetMode == ParallelDispatchMode.ROUND_ROBIN;
        boolean matrix = rotateSource && rotateTarget && sources.length > 1 && targets.length > 1;
        var partial = suspended;
        suspended = null;
        if (partial != null && !partial.matches(sources, targets, rotateSource, rotateTarget)) partial = null;
        int remaining = partial == null ? sources.length + targets.length - 1 : partial.remaining;
        if (partial == null ? matrix && rowTargets != null : partial.pass == Pass.MATRIX) {
            runMatrix(sources, targets, attempt, remaining, partial == null ? 0 : partial.sourceVisits);
            return;
        }
        int source = rotateSource ? nextSource : 0, firstTarget = nextTarget;
        int target = firstTarget;
        int sourceVisits = 0, targetVisits = 0;
        boolean resume = !escrow && sources.length > 1 && retrying;
        boolean incompatible = false;
        if (partial == null || partial.pass == Pass.PREFERRED) {
            if (partial != null) {
                source = partial.source;
                target = partial.target;
                sourceVisits = partial.sourceVisits;
                targetVisits = partial.targetVisits;
                incompatible = partial.incompatible;
            }
            while (remaining > (resume && incompatible ? 1 : 0) && sourceVisits < sources.length && targetVisits < targets.length) {
                var outcome = attempt.tryPair(sources[source], targets[target]);
                switch (outcome) {
                    case DEFERRED -> {
                        suspended = new Sweep(sources, targets, rotateSource, rotateTarget, Pass.PREFERRED,
                                remaining, source, target, sourceVisits, targetVisits, incompatible);
                        return;
                    }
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
                remaining--;
            }
            if (escrow || sources.length == 1) return;
            boolean exhausted = sourceVisits == sources.length || targetVisits == targets.length;
            if (!incompatible && (!resume || exhausted)) {
                retrying = false;
                return;
            }

            // Only a pair-specific miss justifies trying earlier receivers with a different source.
            if (!resume) {
                retrySource = after(source, sources.length);
                retryTarget = firstTarget;
            }
            retrying = true;
        }
        for (; remaining > 0; remaining--) {
            var outcome = attempt.tryPair(sources[retrySource], targets[retryTarget]);
            if (outcome == Outcome.DEFERRED) {
                suspended = new Sweep(sources, targets, rotateSource, rotateTarget, Pass.RETRY,
                        remaining, 0, 0, 0, 0, false);
                return;
            }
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

    private void runMatrix(int[] sources, int[] targets, Attempt attempt, int remaining, int rows) {
        // A success on one row must not rewind another row's receiver search.
        for (; rows < sources.length && remaining > 0; remaining--) {
            int source = nextSource, target = rowTargets[source];
            var outcome = attempt.tryPair(sources[source], targets[target]);
            if (outcome == Outcome.DEFERRED) {
                suspended = new Sweep(sources, targets, true, true, Pass.MATRIX, remaining, 0, 0, rows, 0, false);
                return;
            }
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
