package dev.autoui.logistics.profiling;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Server-thread confined sampler with allocation-free recording and on-demand snapshots. */
public final class LineProfiler {
    private static final int WINDOW_SIZE = 64;
    private static final long NANOS_PER_MICRO = 1_000;
    private static final double TICK_MICROS = 50_000.0;

    private final long[] window = new long[WINDOW_SIZE];
    private long samples;
    private int next;

    public void recordNanos(long elapsedNanos) {
        window[next] = Math.max(0, elapsedNanos);
        if (++next == window.length) next = 0;
        if (samples < Long.MAX_VALUE) samples++;
    }

    public LineTimingSnapshot snapshot() {
        if (samples == 0) return LineTimingSnapshot.EMPTY;

        int count = (int) Math.min(samples, window.length);
        long last = window[next == 0 ? window.length - 1 : next - 1];
        var sorted = Arrays.copyOf(window, count);
        Arrays.sort(sorted);

        double totalNanos = 0;
        for (long nanos : sorted) totalNanos += nanos;
        double averageMicros = totalNanos / (count * (double) NANOS_PER_MICRO);
        int p95Index = (95 * count + 99) / 100 - 1;
        return new LineTimingSnapshot(samples, last / NANOS_PER_MICRO, averageMicros,
                sorted[p95Index] / NANOS_PER_MICRO, sorted[count - 1] / NANOS_PER_MICRO,
                averageMicros * (100.0 / TICK_MICROS));
    }

    private void clear() {
        samples = 0;
        next = 0;
    }

    public record LineKey(String dimension, String lineId) {
        public LineKey {
            Objects.requireNonNull(dimension, "dimension");
            Objects.requireNonNull(lineId, "lineId");
        }
    }

    /** A server-owned registry. Register outside the tick path and retain the returned sampler. */
    public static final class Registry {
        public static final int DEFAULT_MAX_LINES = 1024;

        private final Map<LineKey, LineProfiler> lines = new HashMap<>();
        private final int maxLines;

        public Registry() {
            this(DEFAULT_MAX_LINES);
        }

        public Registry(int maxLines) {
            if (maxLines <= 0) throw new IllegalArgumentException("maxLines must be positive");
            this.maxLines = maxLines;
        }

        /** Returns the existing sampler, a new sampler, or empty if admission would exceed the cap. */
        public Optional<LineProfiler> register(LineKey key) {
            Objects.requireNonNull(key, "key");
            var profiler = lines.get(key);
            if (profiler != null) return Optional.of(profiler);
            if (lines.size() >= maxLines) return Optional.empty();
            profiler = new LineProfiler();
            lines.put(key, profiler);
            return Optional.of(profiler);
        }

        public LineTimingSnapshot snapshot(LineKey key) {
            var profiler = lines.get(key);
            return profiler == null ? LineTimingSnapshot.EMPTY : profiler.snapshot();
        }

        public boolean clear(LineKey key) {
            var profiler = lines.get(key);
            if (profiler == null) return false;
            profiler.clear();
            return true;
        }

        /** Releases the entry. The owner must also stop using any retained sampler for this key. */
        public boolean remove(LineKey key) {
            return lines.remove(key) != null;
        }
    }
}
