package dev.autoui.logistics;

import java.util.Arrays;

/** Server-thread scheduling state indexed by the graph's stable edge IDs. */
final class AdaptiveEdgeBackoff {
    private static final byte CHECKING = -1;
    private final byte[] multipliers, idleReasons;
    private final long[] nextProbe, wakeAt;
    private long tick, deferred, queued;

    AdaptiveEdgeBackoff(int edgeSlots) {
        multipliers = new byte[edgeSlots];
        idleReasons = new byte[edgeSlots];
        nextProbe = new long[edgeSlots];
        wakeAt = new long[edgeSlots];
    }

    long nextTick(int interval) { return tick + interval; }

    long begin(long now) {
        tick = now;
        long woken = 0;
        for (long rest = queued; rest != 0; rest &= rest - 1) {
            int edge = Long.numberOfTrailingZeros(rest);
            if (wakeAt[edge] <= now) woken |= 1L << edge;
        }
        wake(woken);
        return woken;
    }

    int multiplier(int edge) {
        return edge >= 0 && edge < multipliers.length && (deferred & (1L << edge)) != 0 ? multipliers[edge] : 1;
    }

    long deferred() { return deferred; }

    boolean due(int edge) { return (deferred & (1L << edge)) == 0 || tick >= nextProbe[edge]; }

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
            deferred &= ~bit;
            return;
        }
        int multiplier = idleReasons[edge] != reason ? 1 : Math.min(multipliers[edge] * 2, Integer.highestOneBit(max));
        idleReasons[edge] = reason;
        multipliers[edge] = (byte) multiplier;
        if (multiplier > 1) {
            nextProbe[edge] = tick + (long) interval * multiplier;
            deferred |= bit;
        } else {
            deferred &= ~bit;
        }
    }

    void wakeNext(long edges, long writeTick) {
        // A later dispatch in the same scheduler interval must not consume this wakeup.
        for (long rest = edges; rest != 0; rest &= rest - 1) {
            int edge = Long.numberOfTrailingZeros(rest);
            long bit = 1L << edge;
            long next = writeTick + 1;
            wakeAt[edge] = (queued & bit) == 0 ? next : Math.min(wakeAt[edge], next);
        }
        queued |= edges;
    }

    void wake(long edges) {
        for (long rest = edges; rest != 0; rest &= rest - 1) idleReasons[Long.numberOfTrailingZeros(rest)] = 0;
        deferred &= ~edges;
        queued &= ~edges;
    }

    void clear() {
        Arrays.fill(idleReasons, (byte) 0);
        deferred = queued = 0;
    }
}
