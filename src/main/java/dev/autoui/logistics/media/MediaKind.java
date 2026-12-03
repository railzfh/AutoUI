package dev.autoui.logistics.media;

public enum MediaKind {
    ENERGY(4096, "FE"),
    FLUID(1000, "mB");

    private final int defaultBudget;
    private final String unit;

    MediaKind(int defaultBudget, String unit) {
        this.defaultBudget = defaultBudget;
        this.unit = unit;
    }

    public int defaultBudget() { return defaultBudget; }
    public String slotId() { return this == ENERGY ? "energy-1" : "fluid-1"; }
    public String unit() { return unit; }
    public String rateUnit() { return unit + "/s"; }

    public int clampBudget(int budget) {
        return Math.clamp(budget, 0, defaultBudget);
    }
}
