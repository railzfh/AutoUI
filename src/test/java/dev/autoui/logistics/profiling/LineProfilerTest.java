package dev.autoui.logistics.profiling;

import dev.autoui.logistics.profiling.LineProfiler.LineKey;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LineProfilerTest {
    private final LineProfiler profiler = new LineProfiler();

    @Test
    void startsWithAnEmptySnapshot() {
        assertEquals(new LineTimingSnapshot(0, 0, 0, 0, 0, 0), profiler.snapshot());
    }

    @Test
    void overwritesTheOldestSampleWithoutLosingTheCycleCount() {
        profiler.recordNanos(100_000);
        for (int i = 0; i < 63; i++) profiler.recordNanos(1_000);
        var before = profiler.snapshot();
        assertEquals(100, before.maxMicros());

        profiler.recordNanos(3_000);
        var after = profiler.snapshot();
        assertEquals(65, after.samples());
        assertEquals(3, after.lastMicros());
        assertEquals(1.03125, after.avgMicros());
        assertEquals(1, after.p95Micros());
        assertEquals(3, after.maxMicros());
        assertEquals(64, before.samples());
        assertEquals(100, before.maxMicros());
    }

    @Test
    void reportsNearestRankP95AndKeepsFractionalMicrosInTheMean() {
        for (int micros = 20; micros >= 1; micros--) profiler.recordNanos(micros * 1_000L + 500);

        var snapshot = profiler.snapshot();
        assertEquals(1, snapshot.lastMicros());
        assertEquals(11.0, snapshot.avgMicros());
        assertEquals(19, snapshot.p95Micros());
        assertEquals(20, snapshot.maxMicros());
    }

    @Test
    void countsNegativeElapsedTimeAsAZeroDurationCycle() {
        profiler.recordNanos(2_000);
        profiler.recordNanos(Long.MIN_VALUE);

        var snapshot = profiler.snapshot();
        assertEquals(2, snapshot.samples());
        assertEquals(0, snapshot.lastMicros());
        assertEquals(1.0, snapshot.avgMicros());
    }

    @Test
    void measuresAverageCycleCostAgainstFiftyMillisecondsWithoutClamping() {
        profiler.recordNanos(25_000_000);
        profiler.recordNanos(100_000_000);

        assertEquals(125.0, profiler.snapshot().tickBudgetPercent());
    }

    @Test
    void averagesDurationsWhoseSumDoesNotFitInALong() {
        profiler.recordNanos(Long.MAX_VALUE);
        profiler.recordNanos(Long.MAX_VALUE);

        var snapshot = profiler.snapshot();
        assertEquals(9_223_372_036_854_775L, snapshot.maxMicros());
        assertEquals(9.223372036854776e15, snapshot.avgMicros(), 2.0);
    }

    @Test
    void clearsOnlyTheSpecifiedDimensionAndLine() {
        var registry = new LineProfiler.Registry();
        var overworld = new LineKey("minecraft:overworld", "line-1");
        var nether = new LineKey("minecraft:the_nether", "line-1");
        var overworldLine = registry.register(overworld).orElseThrow();
        overworldLine.recordNanos(15_000);
        registry.register(nether).orElseThrow().recordNanos(31_000);
        assertEquals(15, registry.snapshot(overworld).lastMicros());

        assertTrue(registry.clear(overworld));
        assertEquals(new LineTimingSnapshot(0, 0, 0, 0, 0, 0), registry.snapshot(overworld));
        assertSame(overworldLine, registry.register(overworld).orElseThrow());
        overworldLine.recordNanos(3_000);
        assertEquals(3, registry.snapshot(overworld).maxMicros());
        assertEquals(31, registry.snapshot(nether).lastMicros());
    }

    @Test
    void refusesNewEntriesAtCapacityAndReusesRemovedCapacity() {
        var registry = new LineProfiler.Registry(1);
        var first = new LineKey("minecraft:overworld", "line-1");
        var next = new LineKey("minecraft:overworld", "line-2");
        var line = registry.register(first).orElseThrow();
        line.recordNanos(10_000);
        assertTrue(registry.register(next).isEmpty());
        assertSame(line, registry.register(new LineKey("minecraft:overworld", "line-1")).orElseThrow());

        assertTrue(registry.remove(first));
        assertFalse(registry.clear(first));
        assertEquals(0, registry.snapshot(first).samples());
        assertEquals(0, registry.register(next).orElseThrow().snapshot().samples());
    }
}
