package dev.autoui.logistics.dag;

import java.util.function.LongSupplier;

/** A candidate may consume neither an unbounded amount of work nor an unbounded elapsed slice. */
final class CompileBudget {
    static final CompileBudget UNMETERED = new CompileBudget();
    private static final int CLOCK_INTERVAL = 64;

    private final LongSupplier clock;
    private final long started;
    private final long timeoutNanos;
    private long remaining;
    private int untilClock;

    private CompileBudget() {
        clock = null;
        started = timeoutNanos = 0;
    }

    CompileBudget(long workLimit, long timeoutNanos, LongSupplier clock) {
        if (workLimit < 0 || timeoutNanos < 0) throw new IllegalArgumentException("Invalid graph compile budget");
        this.clock = clock;
        this.started = clock.getAsLong();
        this.timeoutNanos = timeoutNanos;
        remaining = workLimit;
    }

    void work(long units) {
        if (clock == null) return;
        charge(units);
        if (units >= untilClock) checkpoint();
        else untilClock -= (int) units;
    }

    void checkpoint() {
        if (clock == null) return;
        if (clock.getAsLong() - started >= timeoutNanos) {
            throw new DagGraph.CompileLimitExceeded("Graph compile deadline exceeded");
        }
        untilClock = CLOCK_INTERVAL;
    }

    /** Pre-charge size-dependent allocations and copies before the JVM performs them. */
    void reserve(long size) {
        if (clock == null) return;
        charge(size);
        checkpoint();
    }

    int[] ints(int size) {
        reserve(size);
        var values = new int[size];
        checkpoint();
        return values;
    }

    private void charge(long units) {
        if (units > remaining) throw new DagGraph.CompileLimitExceeded("Graph compile work budget exhausted");
        remaining -= units;
    }
}
