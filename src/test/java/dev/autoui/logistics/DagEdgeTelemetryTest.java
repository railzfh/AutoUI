package dev.autoui.logistics;

import org.junit.jupiter.api.Test;

import static dev.autoui.logistics.EdgeDiagnostic.State.*;
import static org.junit.jupiter.api.Assertions.*;

class DagEdgeTelemetryTest {
    @Test
    void addsSameTickDeliveriesAndExpiresByWorldTimeWithoutMoreAttempts() {
        var telemetry = new EdgeTelemetry();
        assertEquals(-1, telemetry.sample(9).windowUnits(), "no attempts, no measured rate");
        telemetry.record(10, FLOWING, 4, -1);
        telemetry.record(10, FLOWING, 3, -1);
        telemetry.record(30, STARVED, 0, 0);
        assertEquals(7, telemetry.sample(109).windowUnits());
        assertEquals(STARVED, telemetry.sample(109).state());
        assertEquals(0, telemetry.sample(110).windowUnits());
        assertNull(telemetry.sample(130).state(), "old causes are not presented as present evidence");
        assertEquals(0, telemetry.sample(100_000).windowUnits());
    }

    @Test
    void elapsedWindowIsNotRestoredByClockRewind() {
        var telemetry = new EdgeTelemetry();
        telemetry.record(10, FLOWING, 5, -1);
        telemetry.sample(110);
        assertEquals(-1, telemetry.sample(10).windowUnits());
        telemetry.record(10, BACKPRESSURED, 0, 7);
        assertEquals(new EdgeTelemetry.Sample(BACKPRESSURED, 0, 7), telemetry.sample(10));
    }

    @Test
    void classifiesTheOutcomeNotTheAllowanceOrAnIncompleteScan() {
        assertEquals(FLOWING, EdgeTelemetry.classify("held", 2, false));
        assertEquals(STARVED, EdgeTelemetry.classify("empty", 0, false));
        assertEquals(BACKPRESSURED, EdgeTelemetry.classify("blocked", 0, false));
        assertEquals(BACKPRESSURED, EdgeTelemetry.classify("rejected", 0, false));
        assertEquals(BACKPRESSURED, EdgeTelemetry.classify("held", 0, false));
        assertEquals(THRESHOLD_IDLE, EdgeTelemetry.classify("threshold_met", 0, false));
        assertEquals(GATED_OFF, EdgeTelemetry.classify("gated", 0, false));
        assertEquals(FAULTED, EdgeTelemetry.classify("unavailable", 0, false));
        assertEquals(FAULTED, EdgeTelemetry.classify("running", 2, true));
        assertNull(EdgeTelemetry.classify("waiting", 0, false));
    }
}
