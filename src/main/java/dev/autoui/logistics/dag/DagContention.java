package dev.autoui.logistics.dag;

import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.IntPredicate;

/** Per-line admission state over the immutable endpoint rows of one compiled generation. */
public final class DagContention {
    private static final int NONE = Integer.MAX_VALUE;
    private final int[] fromRows, toRows, firstFrom, firstTo;
    private final int[] headFrom, headTo, nextFrom, nextTo, fromEpoch, toEpoch;
    private int epoch;

    DagContention(List<DagGraph.Edge> ordered, int[] fromRows, int[] toRows, int rows) {
        this.fromRows = fromRows;
        this.toRows = toRows;
        firstFrom = new int[rows];
        firstTo = new int[rows];
        headFrom = new int[rows];
        headTo = new int[rows];
        fromEpoch = new int[rows];
        toEpoch = new int[rows];
        nextFrom = new int[ordered.size()];
        nextTo = new int[ordered.size()];
        Arrays.fill(headFrom, NONE);
        Arrays.fill(headTo, NONE);
        for (int i = ordered.size() - 1; i >= 0; i--) {
            if (!ordered.get(i).enabled()) continue;
            int from = fromRows[i], to = toRows[i];
            nextFrom[i] = headFrom[from];
            nextTo[i] = headTo[to];
            headFrom[from] = headTo[to] = i;
        }
    }

    public void refresh(BitSet blocking, IntPredicate suppressed) {
        Arrays.fill(firstFrom, NONE);
        Arrays.fill(firstTo, NONE);
        // Unattempted and incomplete scans both protect lower-priority routes during this turn.
        for (int i = blocking.nextSetBit(0); i >= 0; i = blocking.nextSetBit(i + 1)) {
            int from = fromRows[i], to = toRows[i];
            if (firstFrom[from] != NONE && firstTo[to] != NONE || suppressed.test(i)) continue;
            if (firstFrom[from] == NONE) firstFrom[from] = i;
            if (firstTo[to] == NONE) firstTo[to] = i;
        }
    }

    public boolean hasHigher(int index, int bucketStart) {
        return firstFrom[fromRows[index]] < bucketStart || firstTo[toRows[index]] < bucketStart;
    }

    public enum Admission { OPEN, BLOCKED, PAUSED }

    public void startTurn() {
        if (++epoch == 0) {
            Arrays.fill(fromEpoch, 0);
            Arrays.fill(toEpoch, 0);
            epoch = 1;
        }
    }

    /** In a turn, blockers can only be removed. Each row advances through rejected blockers at most once. */
    public Admission higher(int index, int bucketStart, IntPredicate blocking, BooleanSupplier unit) {
        var source = higher(fromRows[index], bucketStart, blocking, unit, headFrom, nextFrom, firstFrom, fromEpoch);
        return source != Admission.OPEN ? source
                : higher(toRows[index], bucketStart, blocking, unit, headTo, nextTo, firstTo, toEpoch);
    }

    private Admission higher(int row, int bucketStart, IntPredicate blocking, BooleanSupplier unit,
                             int[] heads, int[] links, int[] cursors, int[] epochs) {
        if (epochs[row] != epoch) {
            epochs[row] = epoch;
            cursors[row] = heads[row];
        }
        for (int at = cursors[row]; at < bucketStart; at = cursors[row]) {
            if (!unit.getAsBoolean()) return Admission.PAUSED;
            if (blocking.test(at)) return Admission.BLOCKED;
            cursors[row] = links[at];
        }
        return Admission.OPEN;
    }
}
