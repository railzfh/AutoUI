package dev.autoui.logistics.dag;

import java.util.Arrays;
import java.util.BitSet;
import java.util.function.IntPredicate;

/** Per-line admission state over the immutable endpoint rows of one compiled generation. */
public final class DagContention {
    private static final int NONE = Integer.MAX_VALUE;
    private final int[] fromRows, toRows, firstFrom, firstTo;

    DagContention(int[] fromRows, int[] toRows, int rows) {
        this.fromRows = fromRows;
        this.toRows = toRows;
        firstFrom = new int[rows];
        firstTo = new int[rows];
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
}
