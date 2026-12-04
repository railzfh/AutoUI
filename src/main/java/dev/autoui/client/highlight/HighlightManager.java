package dev.autoui.client.highlight;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

/** Holds recent pins and the current registrar display for a single client world. */
public final class HighlightManager {
    private static final long DEFAULT_DURATION_MS = 15_000;
    private static final long MAX_DURATION_MS = 60_000;
    private static final int MAX_TARGETS = 16;

    private record Location(String dimensionId, int x, int y, int z) {}

    private final LongSupplier clock;
    private final LinkedHashMap<Location, HighlightTarget> targets = new LinkedHashMap<>();
    private List<HighlightTarget> registry = List.of();

    public HighlightManager() {
        this(System::currentTimeMillis);
    }

    public HighlightManager(LongSupplier clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public void pin(HighlightTarget target) {
        pin(target, DEFAULT_DURATION_MS);
    }

    /** Refreshes the location and evicts the least recently pinned location if full. */
    public void pin(HighlightTarget target, long durationMs) {
        Objects.requireNonNull(target, "target");
        long now = clock.getAsLong();
        pruneExpired(now);
        long duration = durationMs <= 0 ? DEFAULT_DURATION_MS : Math.min(durationMs, MAX_DURATION_MS);
        long expiry = now > Long.MAX_VALUE - duration ? Long.MAX_VALUE : now + duration;

        targets.putLast(location(target), new HighlightTarget(target.dimensionId(), target.x(), target.y(), target.z(),
                target.kind(), target.label(), expiry, target.rgb()));
        if (targets.size() > MAX_TARGETS) targets.pollFirstEntry();
    }

    public void showRegistry(List<HighlightTarget> targets) { registry = List.copyOf(targets); }

    public void clear() {
        clearPins();
        registry = List.of();
    }

    void clearPins() { targets.clear(); }

    public void clearAt(String dimensionId, int x, int y, int z) {
        targets.remove(new Location(dimensionId, x, y, z));
    }

    public void pruneExpired() {
        if (!targets.isEmpty()) pruneExpired(clock.getAsLong());
    }

    private void pruneExpired(long now) {
        targets.values().removeIf(target -> target.expiresAtMs() <= now);
    }

    /** Pins take precedence at overlapping positions, and only pins expire. */
    public List<HighlightTarget> activeForDimension(String dimensionId) {
        pruneExpired();
        return java.util.stream.Stream.concat(targets.values().stream(),
                        registry.stream().filter(target -> !targets.containsKey(location(target))))
                .filter(target -> target.dimensionId().equals(dimensionId)).toList();
    }

    private static Location location(HighlightTarget target) {
        return new Location(target.dimensionId(), target.x(), target.y(), target.z());
    }

    /** Removes reached device pins; a controller can also be located while standing beside it. */
    public void pruneReached(String dimensionId, double playerX, double playerY, double playerZ, double radius) {
        if (!Double.isFinite(radius) || radius < 0) return;
        targets.values().removeIf(target -> {
            if (target.kind() == HighlightTarget.Kind.CONTROLLER || !target.dimensionId().equals(dimensionId)) return false;
            double dx = target.x() + 0.5 - playerX;
            double dy = target.y() + 0.5 - playerY;
            double dz = target.z() + 0.5 - playerZ;
            return Math.hypot(Math.hypot(dx, dy), dz) <= radius;
        });
    }

    boolean isEmpty() {
        return targets.isEmpty() && registry.isEmpty();
    }
}
