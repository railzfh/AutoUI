package dev.autoui.logistics;

import java.util.Arrays;

/** Server-thread scheduling state indexed by the graph's stable edge IDs. */
final class AdaptiveEdgeBackoff {
    private static final byte CHECKING = -1;
    private final byte[] multipliers, idleReasons;
    private final long[] nextProbe, wakeAt;
    private long tick, deferredIds, queuedIds;

    AdaptiveEdgeBackoff(int edgeIdSlots) {
        multipliers = new byte[edgeIdSlots];
        idleReasons = new byte[edgeIdSlots];
        nextProbe = new long[edgeIdSlots];
        wakeAt = new long[edgeIdSlots];
    }

    long nextTick(int interval) { return tick + interval; }

    long begin(long now) {
        tick = now;
        long woken = 0;
        for (long rest = queuedIds; rest != 0; rest &= rest - 1) {
            int edge = Long.numberOfTrailingZeros(rest);
            if (wakeAt[edge] <= now) woken |= 1L << edge;
        }
        wake(woken);
        return woken;
    }

    int multiplier(int edge) {
        return edge >= 0 && edge < multipliers.length && (deferredIds & (1L << edge)) != 0 ? multipliers[edge] : 1;
    }

    long deferred() { return deferredIds; }

    boolean due(int edge) { return (deferredIds & (1L << edge)) == 0 || tick >= nextProbe[edge]; }

    void observe(int edge, String state, boolean canIdle, int max, int interval) {
        long bit = 1L << edge;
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
            deferredIds &= ~bit;
            return;
        }
        int multiplier = idleReasons[edge] != reason ? 1 : Math.min(multipliers[edge] * 2, Integer.highestOneBit(max));
        idleReasons[edge] = reason;
        multipliers[edge] = (byte) multiplier;
        if (multiplier > 1) {
            nextProbe[edge] = tick + (long) interval * multiplier;
            deferredIds |= bit;
        } else {
            deferredIds &= ~bit;
        }
    }

    void wakeNext(long edgeIds, long writeTick) {
        // A later dispatch in the same scheduler interval must not consume this wakeup.
        for (long rest = edgeIds; rest != 0; rest &= rest - 1) {
            int edge = Long.numberOfTrailingZeros(rest);
            long bit = 1L << edge;
            long next = writeTick + 1;
            wakeAt[edge] = (queuedIds & bit) == 0 ? next : Math.min(wakeAt[edge], next);
        }
        queuedIds |= edgeIds;
    }

    void wake(long edgeIds) {
        for (long rest = edgeIds; rest != 0; rest &= rest - 1) idleReasons[Long.numberOfTrailingZeros(rest)] = 0;
        deferredIds &= ~edgeIds;
        queuedIds &= ~edgeIds;
    }

    void clear() {
        Arrays.fill(idleReasons, (byte) 0);
        deferredIds = queuedIds = 0;
    }
}
