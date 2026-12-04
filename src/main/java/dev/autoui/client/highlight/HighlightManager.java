package dev.autoui.client.highlight;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

/** Holds recent position-based pins for a single client world. */
final class HighlightManager {
    private static final long DEFAULT_DURATION_MS = 15_000;
    private static final int MAX_TARGETS = 16;

    private record Location(String dimensionId, int x, int y, int z) {}

    private final LongSupplier clock;
    private final LinkedHashMap<Location, HighlightTarget> targets = new LinkedHashMap<>();

    HighlightManager(LongSupplier clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Refreshes the location and evicts the least recently pinned location if full. */
    void pin(HighlightTarget target) {
        Objects.requireNonNull(target, "target");
        long now = clock.getAsLong();
        pruneExpired(now);
        long expiry = now > Long.MAX_VALUE - DEFAULT_DURATION_MS ? Long.MAX_VALUE : now + DEFAULT_DURATION_MS;

        targets.putLast(location(target), new HighlightTarget(target.dimensionId(), target.x(), target.y(), target.z(),
                target.kind(), target.label(), expiry, target.rgb()));
        if (targets.size() > MAX_TARGETS) targets.pollFirstEntry();
    }

    void clear() { targets.clear(); }

    void pruneExpired() {
        if (!targets.isEmpty()) pruneExpired(clock.getAsLong());
    }

    private void pruneExpired(long now) {
        targets.values().removeIf(target -> target.expiresAtMs() <= now);
    }

    List<HighlightTarget> activeForDimension(String dimensionId) {
        pruneExpired();
        return targets.values().stream().filter(target -> target.dimensionId().equals(dimensionId)).toList();
    }

    private static Location location(HighlightTarget target) {
        return new Location(target.dimensionId(), target.x(), target.y(), target.z());
    }

    /** Removes reached device pins; a controller can also be located while standing beside it. */
    void pruneReached(String dimensionId, double playerX, double playerY, double playerZ, double radius) {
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
        return targets.isEmpty();
    }
}
