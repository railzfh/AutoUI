package dev.autoui.logistics.dag;

/** Clips one transfer against the visible contents of its source or target buffer. */
public record ThresholdRule(Mode mode, Unit unit, int value) {
    public enum Mode { NONE, TARGET_BELOW, SOURCE_ABOVE }
    public enum Unit { ABSOLUTE, PERCENT }

    public static final ThresholdRule NONE = new ThresholdRule(Mode.NONE, Unit.ABSOLUTE, 0);

    public ThresholdRule {
        if (mode == null || unit == null || value < 0
                || mode == Mode.NONE && (unit != Unit.ABSOLUTE || value != 0)
                || unit == Unit.PERCENT && (value < 1 || value > 99)) {
            throw new IllegalArgumentException("Invalid threshold");
        }
    }

    /** Returns zero at the threshold, or -1 when the required sample is unavailable. */
    public int clip(int budget, long amount, long capacity) {
        if (budget <= 0 || mode == Mode.NONE) return Math.max(0, budget);
        if (amount < 0 || unit == Unit.PERCENT && capacity <= 0) return -1;
        boolean reserve = mode == Mode.SOURCE_ABOVE;
        long limit = value;
        if (unit == Unit.PERCENT) {
            // Divide first so the multiplication is safe even for an aggregate capacity.
            limit = capacity / 100 * value + (capacity % 100 * value + (reserve ? 99 : 0)) / 100;
        }
        return Math.clamp(reserve ? amount - limit : limit - amount, 0, budget);
    }
}
