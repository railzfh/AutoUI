package dev.autoui.logistics.telemetry;

import java.util.Arrays;

/**
 * Tracks positive item transfers per tick over a fixed trailing window, including the current tick.
 * Rates are normalized over the full window at 20 ticks/second. Use a single clock and owning thread:
 * every call with a tick advances the tracker, and a backwards tick starts a fresh epoch.
 */
public final class ThroughputTracker {
    private static final int TICKS_PER_SECOND = 20;
    private static final int TICKS_PER_MINUTE = 60 * TICKS_PER_SECOND;
    public static final int DEFAULT_WINDOW_TICKS = TICKS_PER_MINUTE;

    private final long[] buckets;
    private long total;
    private long latestTick;
    private long lastMoveTick;
    private boolean initialized;
    private boolean hasMoved;

    public ThroughputTracker() {
        this(DEFAULT_WINDOW_TICKS);
    }

    public ThroughputTracker(int windowTicks) {
        if (windowTicks <= 0) throw new IllegalArgumentException("windowTicks must be positive");
        buckets = new long[windowTicks];
    }

    public void record(long nowTick, int movedItems) {
        advance(nowTick);
        if (movedItems <= 0) return;

        int index = Math.floorMod(nowTick, buckets.length);
        buckets[index] = saturatedAdd(buckets[index], movedItems);
        total = saturatedAdd(total, movedItems);
        lastMoveTick = nowTick;
        hasMoved = true;
    }

    public double itemsPerMinute(long nowTick) {
        return totalMovedInWindow(nowTick) * ((double) TICKS_PER_MINUTE / buckets.length);
    }

    public double itemsPerSecond(long nowTick) {
        return totalMovedInWindow(nowTick) * ((double) TICKS_PER_SECOND / buckets.length);
    }

    public long totalMovedInWindow(long nowTick) {
        advance(nowTick);
        return total;
    }

    /** Last positive transfer age, even after it leaves the window; returns -1 before any move. */
    public long ticksSinceLastMove(long nowTick) {
        advance(nowTick);
        if (!hasMoved) return -1;
        long elapsed = nowTick - lastMoveTick;
        return elapsed < 0 ? Long.MAX_VALUE : elapsed;
    }

    public void reset() {
        clearWindow();
        initialized = false;
        hasMoved = false;
    }

    // LineTelemetry advances both legs together so a rewind cannot split their epochs.
    void advance(long nowTick) {
        if (initialized && nowTick == latestTick) return;
        if (!initialized || nowTick < latestTick) {
            reset();
            initialized = true;
        } else if (total != 0) {
            long elapsed = nowTick - latestTick;
            if (elapsed < 0 || elapsed >= buckets.length) {
                clearWindow();
            } else {
                expireSlots((int) elapsed);
            }
        }
        latestTick = nowTick;
    }

    private void expireSlots(int elapsed) {
        int index = Math.floorMod(latestTick, buckets.length);
        boolean recomputeTotal = false;
        for (int i = 0; i < elapsed; i++) {
            if (++index == buckets.length) index = 0;
            long expired = buckets[index];
            if (expired == 0) continue;
            buckets[index] = 0;
            if (total == Long.MAX_VALUE) recomputeTotal = true;
            else total -= expired;
        }
        if (recomputeTotal) {
            // Subtraction from a saturated total could undercount the buckets that remain.
            total = 0;
            for (long bucket : buckets) total = saturatedAdd(total, bucket);
        }
    }

    private void clearWindow() {
        if (total != 0) Arrays.fill(buckets, 0);
        total = 0;
    }

    private static long saturatedAdd(long left, long right) {
        return left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
    }
}
