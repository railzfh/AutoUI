package dev.autoui.logistics.dag;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** A candidate may consume neither an unbounded amount of work nor an unbounded elapsed slice. */
public final class CompileBudget {
    static final CompileBudget UNMETERED = new CompileBudget();
    private static final long EDIT_WORK_LIMIT = 2_000_000;
    static final long EDIT_TIMEOUT_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    private static final int CLOCK_INTERVAL = 64;

    private final LongSupplier clock;
    private final long started;
    private final long timeoutNanos;
    private final long limit;
    private long remaining;
    private int untilClock;

    private CompileBudget() {
        clock = null;
        started = timeoutNanos = limit = 0;
    }

    CompileBudget(long workLimit, long timeoutNanos, LongSupplier clock) {
        if (workLimit < 0 || timeoutNanos < 0) throw new IllegalArgumentException("Invalid graph compile budget");
        this.clock = clock;
        this.started = clock.getAsLong();
        this.timeoutNanos = timeoutNanos;
        remaining = limit = workLimit;
    }

    public static CompileBudget candidate() {
        return new CompileBudget(EDIT_WORK_LIMIT, EDIT_TIMEOUT_NANOS, System::nanoTime);
    }

    public long used() { return limit - remaining; }

    public void work(long units) {
        if (clock == null) return;
        if (units >= untilClock) checkpoint();
        else untilClock -= (int) units;
        charge(units);
    }

    public void checkpoint() {
        if (clock == null) return;
        if (clock.getAsLong() - started >= timeoutNanos) {
            throw new DagGraph.CompileLimitExceeded("Graph compile deadline exceeded");
        }
        untilClock = CLOCK_INTERVAL;
    }

    /** Pre-charge size-dependent allocations and copies before the JVM performs them. */
    public void reserve(long size) {
        if (clock == null) return;
        checkpoint();
        charge(size);
    }

    int[] ints(int size) {
        reserve(size);
        var values = new int[size];
        checkpoint();
        return values;
    }

    private void charge(long units) {
        if (units < 0) throw new IllegalArgumentException("Negative graph work");
        if (units > remaining) throw new DagGraph.CompileLimitExceeded("Graph compile work budget exhausted");
        remaining -= units;
    }
}
