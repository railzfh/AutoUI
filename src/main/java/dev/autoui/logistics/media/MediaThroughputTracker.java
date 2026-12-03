package dev.autoui.logistics.media;

import dev.autoui.logistics.telemetry.ThroughputTracker;

import java.util.Objects;

/** Rolling rate for one media link, in the kind's units per game second. */
public final class MediaThroughputTracker {
    private final MediaKind kind;
    private final ThroughputTracker throughput;

    public MediaThroughputTracker(MediaKind kind) {
        this(kind, ThroughputTracker.DEFAULT_WINDOW_TICKS);
    }

    public MediaThroughputTracker(MediaKind kind, int windowTicks) {
        this.kind = Objects.requireNonNull(kind, "kind");
        throughput = new ThroughputTracker(windowTicks);
    }

    public MediaKind kind() { return kind; }

    public void record(long nowTick, int moved) { throughput.record(nowTick, moved); }
    public double unitsPerSecond(long nowTick) { return throughput.itemsPerSecond(nowTick); }
    public long totalMovedInWindow(long nowTick) { return throughput.totalMovedInWindow(nowTick); }
    public long ticksSinceLastMove(long nowTick) { return throughput.ticksSinceLastMove(nowTick); }
    public void reset() { throughput.reset(); }
}
