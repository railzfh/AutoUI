package dev.autoui.logistics.telemetry;

/** Tracks the feed and output legs of a line on the same tick clock. */
public final class LineTelemetry {
    /** Idle age since either leg last moved an item, or -1 if neither has moved. */
    public record RateSnapshot(double feedPerMin, double outputPerMin, int idleTicks) {
        public static final RateSnapshot EMPTY = new RateSnapshot(0, 0, -1);
    }

    private final ThroughputTracker feed = new ThroughputTracker();
    private final ThroughputTracker output = new ThroughputTracker();

    public void recordFeed(long nowTick, int movedItems) {
        feed.record(nowTick, movedItems);
        output.advance(nowTick);
    }

    public void recordOutput(long nowTick, int movedItems) {
        output.record(nowTick, movedItems);
        feed.advance(nowTick);
    }

    public RateSnapshot snapshot(long nowTick) {
        double feedRate = feed.itemsPerMinute(nowTick);
        double outputRate = output.itemsPerMinute(nowTick);
        long feedIdle = feed.ticksSinceLastMove(nowTick);
        long outputIdle = output.ticksSinceLastMove(nowTick);
        long idle = feedIdle < 0 ? outputIdle : outputIdle < 0 ? feedIdle : Math.min(feedIdle, outputIdle);

        return new RateSnapshot(feedRate, outputRate, (int) Math.min(idle, Integer.MAX_VALUE));
    }

    public void reset() {
        feed.reset();
        output.reset();
    }
}
