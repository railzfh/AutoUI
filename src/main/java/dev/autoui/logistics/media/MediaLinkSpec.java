package dev.autoui.logistics.media;

import java.util.regex.Pattern;

/** A link and its runtime enable state; the owning world supplies the dimension. */
public record MediaLinkSpec(String id, MediaKind kind, Endpoint source, Endpoint target, boolean enabled,
                            int budget, FluidFilter fluidFilter) {
    public static final int MAX_ID_LENGTH = 24;
    public static final int MAX_RANGE = 128;

    public enum Side { DOWN, UP, NORTH, SOUTH, WEST, EAST }
    public record Endpoint(int x, int y, int z, Side side) {}

    public enum Validation {
        VALID, INVALID_ID, INVALID_KIND, INVALID_ENDPOINT, SAME_BLOCK, OUT_OF_RANGE, INVALID_FILTER
    }

    public MediaLinkSpec {
        if (kind != null) budget = kind.clampBudget(budget);
    }

    public Validation validate() {
        if (id == null || id.length() > MAX_ID_LENGTH || id.isBlank()) return Validation.INVALID_ID;
        if (kind == null) return Validation.INVALID_KIND;
        if (source == null || target == null || source.side() == null || target.side() == null) {
            return Validation.INVALID_ENDPOINT;
        }
        long dx = (long) source.x() - target.x();
        long dy = (long) source.y() - target.y();
        long dz = (long) source.z() - target.z();
        if (dx == 0 && dy == 0 && dz == 0) return Validation.SAME_BLOCK;
        if (Math.abs(dx) > MAX_RANGE || Math.abs(dy) > MAX_RANGE || Math.abs(dz) > MAX_RANGE
                || dx * dx + dy * dy + dz * dz > MAX_RANGE * MAX_RANGE) {
            return Validation.OUT_OF_RANGE;
        }
        if (kind == MediaKind.ENERGY && fluidFilter != null) return Validation.INVALID_FILTER;
        return Validation.VALID;
    }

    /** Single allow rule, either an exact fluid ID or an {@code @namespace}. */
    public record FluidFilter(String rule) {
        public static final int MAX_LENGTH = 256;
        private static final Pattern RULE = Pattern.compile("@[a-z0-9_.-]+|[a-z0-9_.-]+:[a-z0-9_./-]+");

        public FluidFilter {
            if (rule == null || rule.length() > MAX_LENGTH || !RULE.matcher(rule).matches()) {
                throw new IllegalArgumentException("Expected a fluid ID or @namespace");
            }
        }

        /** Matches a canonical registry ID (namespace:path), independent of fluid stack components. */
        public boolean matches(String fluidId) {
            if (fluidId == null) return false;
            if (rule.charAt(0) != '@') return rule.equals(fluidId);
            return fluidId.indexOf(':') == rule.length() - 1 && fluidId.length() > rule.length()
                    && fluidId.regionMatches(0, rule, 1, rule.length() - 1);
        }
    }
}
