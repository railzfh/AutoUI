package dev.autoui.logistics;

import java.util.Arrays;
import java.util.BitSet;

/** Server-thread backoff indexed by positions in the graph's dispatch schedule. */
final class AdaptiveEdgeBackoff {
    private static final byte CHECKING = -1;
    private final byte[] multipliers, idleReasons;
    private final long[] nextProbe, wakeAt;
    private final BitSet deferred, queued;
    private long tick;

    AdaptiveEdgeBackoff(int edges) {
        multipliers = new byte[edges];
        idleReasons = new byte[edges];
        nextProbe = new long[edges];
        wakeAt = new long[edges];
        deferred = new BitSet(edges);
        queued = new BitSet(edges);
    }

    long nextTick(int interval) { return tick + interval; }

    BitSet begin(long now) {
        tick = now;
        var woken = new BitSet();
        for (int edge = queued.nextSetBit(0); edge >= 0; edge = queued.nextSetBit(edge + 1)) {
            if (wakeAt[edge] <= now) woken.set(edge);
        }
        wake(woken);
        return woken;
    }

    int multiplier(int edge) {
        return edge >= 0 && deferred.get(edge) ? multipliers[edge] : 1;
    }

    int deferredCount() { return deferred.cardinality(); }

    boolean isDeferred(int edge) { return deferred.get(edge); }

    boolean due(int edge) { return !deferred.get(edge) || tick >= nextProbe[edge]; }

    void observe(int edge, String state, boolean canIdle, int max, int interval) {
        byte reason = canIdle ? switch (state) {
            case "empty" -> 1;
            case "blocked", "held" -> 2;
            case "rejected" -> 3;
            case "threshold_met" -> 4;
            case "gated" -> 5;
            case "waiting" -> CHECKING;
            default -> 0;
        } : 0;
        if (reason <= 0) {
            // An incomplete bounded scan continues at base frequency, without inventing an idle result.
            if (reason != CHECKING) idleReasons[edge] = 0;
            deferred.clear(edge);
            return;
        }
        int multiplier = idleReasons[edge] != reason ? 1 : Math.min(multipliers[edge] * 2, Integer.highestOneBit(max));
        idleReasons[edge] = reason;
        multipliers[edge] = (byte) multiplier;
        if (multiplier > 1) {
            nextProbe[edge] = tick + (long) interval * multiplier;
            deferred.set(edge);
        } else {
            deferred.clear(edge);
        }
    }

    void wakeNext(int edge, long writeTick) {
        // A later dispatch in the same scheduler interval must not consume this wakeup.
        long next = writeTick + 1;
        wakeAt[edge] = queued.get(edge) ? Math.min(wakeAt[edge], next) : next;
        queued.set(edge);
    }

    void wake(int edge) {
        idleReasons[edge] = 0;
        deferred.clear(edge);
        queued.clear(edge);
    }

    void wake(BitSet edges) {
        for (int edge = edges.nextSetBit(0); edge >= 0; edge = edges.nextSetBit(edge + 1)) wake(edge);
    }

    void clear() {
        Arrays.fill(idleReasons, (byte) 0);
        deferred.clear();
        queued.clear();
    }
}
