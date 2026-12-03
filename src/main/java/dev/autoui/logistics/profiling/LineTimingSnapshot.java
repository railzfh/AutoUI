package dev.autoui.logistics.profiling;

/** Immutable observations of a line's scheduling cost. Durations are in microseconds. */
public record LineTimingSnapshot(
        long samples,
        long lastMicros,
        double avgMicros,
        long p95Micros,
        long maxMicros,
        double tickBudgetPercent
) {
    public static final LineTimingSnapshot EMPTY = new LineTimingSnapshot(0, 0, 0, 0, 0, 0);

    public boolean sampled() { return samples > 0; }
}
