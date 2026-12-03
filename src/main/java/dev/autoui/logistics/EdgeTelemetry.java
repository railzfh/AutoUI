package dev.autoui.logistics;

import dev.autoui.logistics.EdgeDiagnostic.State;
import dev.autoui.logistics.telemetry.ThroughputTracker;

import static dev.autoui.logistics.EdgeDiagnostic.WINDOW_TICKS;
import static dev.autoui.logistics.EdgeDiagnostic.State.*;

/** Prepared with the graph; recording only touches the primitive ring and the last attempt. */
final class EdgeTelemetry {
    private final ThroughputTracker tracker = new ThroughputTracker(WINDOW_TICKS);
    private long clock, lastAttempt;
    private boolean observed;
    private State state;
    private int node, member;

    void record(long tick, State state, int delivered, int node) {
        record(tick, state, delivered, node, 0);
    }

    void record(long tick, State state, int delivered, int node, int member) {
        advanceClock(tick);
        tracker.record(tick, delivered);
        observed = true;
        lastAttempt = tick;
        this.state = state;
        this.node = node;
        this.member = member;
    }

    Sample sample(long tick) {
        return sample(tick, false);
    }

    Sample sample(long tick, boolean preserveIdleState) {
        advanceClock(tick);
        if (!observed) return new Sample(null, -1, -1);
        long age = tick - lastAttempt;
        boolean current = age >= 0 && (age < WINDOW_TICKS || preserveIdleState);
        return new Sample(current ? state : null, tracker.totalMovedInWindow(tick), current ? node : -1,
                current ? member : 0);
    }

    private void advanceClock(long tick) {
        if (observed && tick < clock) {
            observed = false;
            tracker.reset();
        }
        clock = tick;
    }

    static State classify(String state, int moved, boolean fault) {
        if (fault || "unavailable".equals(state) || "denied".equals(state)) return FAULTED;
        if (moved > 0) return FLOWING;
        return switch (state) {
            case "empty" -> STARVED;
            case "blocked", "rejected", "held" -> BACKPRESSURED;
            case "threshold_met" -> THRESHOLD_IDLE;
            case "gated" -> GATED_OFF;
            default -> null;
        };
    }

    record Sample(State state, long windowUnits, int node, int member) {
        Sample(State state, long windowUnits, int node) { this(state, windowUnits, node, 0); }
    }
}
