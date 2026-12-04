package dev.autoui.logistics;

import java.util.Arrays;
import java.util.BitSet;

/** Server-thread backoff indexed by positions in the graph's dispatch schedule. */
final class AdaptiveEdgeBackoff {
    private static final byte CHECKING = -1;
    private final byte[] multipliers, idleReasons;
    private final long[] nextProbe, wakeAt;
    private final BitSet deferred, queued;
    private int deferredCount;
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

    void advance(long now) { tick = now; }

    boolean applyWake(int edge, long now) {
        if (!queued.get(edge) || wakeAt[edge] > now) return false;
        wake(edge);
        return true;
    }

    BitSet begin(long now) {
        advance(now);
        var woken = new BitSet();
        for (int edge = queued.nextSetBit(0); edge >= 0; edge = queued.nextSetBit(edge + 1)) {
            if (applyWake(edge, now)) woken.set(edge);
        }
        return woken;
    }

    int multiplier(int edge) {
        return edge >= 0 && deferred.get(edge) ? multipliers[edge] : 1;
    }

    int deferredCount() { return deferredCount; }

    boolean isDeferred(int edge) { return deferred.get(edge); }

    boolean due(int edge) { return !deferred.get(edge) || tick >= nextProbe[edge]; }

    void observe(int edge, String state, boolean canIdle, int max, int interval) {
        observe(edge, state, canIdle, max, interval, tick);
    }

    void observe(int edge, String state, boolean canIdle, int max, int interval, long now) {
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
            setDeferred(edge, false);
            return;
        }
        int multiplier = idleReasons[edge] != reason ? 1 : Math.min(multipliers[edge] * 2, Integer.highestOneBit(max));
        idleReasons[edge] = reason;
        multipliers[edge] = (byte) multiplier;
        if (multiplier > 1) {
            nextProbe[edge] = now + (long) interval * multiplier;
            setDeferred(edge, true);
        } else {
            setDeferred(edge, false);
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
        setDeferred(edge, false);
        queued.clear(edge);
    }

    private void setDeferred(int edge, boolean value) {
        if (deferred.get(edge) == value) return;
        deferred.set(edge, value);
        deferredCount += value ? 1 : -1;
    }

    void clear() {
        Arrays.fill(idleReasons, (byte) 0);
        deferred.clear();
        queued.clear();
        deferredCount = 0;
    }
}
