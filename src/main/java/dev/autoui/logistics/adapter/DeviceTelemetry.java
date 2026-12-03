package dev.autoui.logistics.adapter;

import java.util.OptionalDouble;

/**
 * Immutable read-only device telemetry snapshot covering inventory slots, energy, and fluids.
 * <p>
 * Every metric uses {@code -1} ({@link #UNKNOWN_SLOTS} / {@link #UNKNOWN_AMOUNT}) to explicitly
 * distinguish "unsupported or unavailable" from a genuine {@code 0} reading.
 */
public record DeviceTelemetry(
        int occupiedSlots,
        int totalSlots,
        long energyStored,
        long energyCapacity,
        long fluidAmount,
        long fluidCapacity
) {
    public static final int UNKNOWN_SLOTS = -1;
    public static final long UNKNOWN_AMOUNT = -1L;

    /** Snapshot with all metrics marked unsupported/unknown. */
    public static final DeviceTelemetry UNKNOWN = new DeviceTelemetry(
            UNKNOWN_SLOTS, UNKNOWN_SLOTS,
            UNKNOWN_AMOUNT, UNKNOWN_AMOUNT,
            UNKNOWN_AMOUNT, UNKNOWN_AMOUNT
    );

    public DeviceTelemetry {
        if (occupiedSlots < 0 || totalSlots < 0) {
            occupiedSlots = UNKNOWN_SLOTS;
            totalSlots = UNKNOWN_SLOTS;
        } else if (occupiedSlots > totalSlots) {
            occupiedSlots = totalSlots;
        }

        if (energyStored < 0L || energyCapacity < 0L) {
            energyStored = UNKNOWN_AMOUNT;
            energyCapacity = UNKNOWN_AMOUNT;
        }

        if (fluidAmount < 0L || fluidCapacity < 0L) {
            fluidAmount = UNKNOWN_AMOUNT;
            fluidCapacity = UNKNOWN_AMOUNT;
        }
    }

    public boolean hasInventory() {
        return occupiedSlots >= 0 && totalSlots >= 0;
    }

    public boolean hasEnergy() {
        return energyStored >= 0L && energyCapacity >= 0L;
    }

    public boolean hasFluid() {
        return fluidAmount >= 0L && fluidCapacity >= 0L;
    }

    public boolean isFullyUnknown() {
        return !hasInventory() && !hasEnergy() && !hasFluid();
    }

    /**
     * Returns inventory occupancy ratio in {@code [0.0, 1.0]}, or empty when unknown or zero-slot.
     */
    public OptionalDouble inventoryFillRatio() {
        if (!hasInventory() || totalSlots == 0) return OptionalDouble.empty();
        return OptionalDouble.of(Math.clamp((double) occupiedSlots / totalSlots, 0.0, 1.0));
    }

    /**
     * Returns energy fill ratio in {@code [0.0, 1.0]}, or empty when unknown or zero-capacity.
     */
    public OptionalDouble energyFillRatio() {
        if (!hasEnergy() || energyCapacity == 0L) return OptionalDouble.empty();
        return OptionalDouble.of(Math.clamp((double) energyStored / energyCapacity, 0.0, 1.0));
    }

    /**
     * Returns fluid fill ratio in {@code [0.0, 1.0]}, or empty when unknown or zero-capacity.
     */
    public OptionalDouble fluidFillRatio() {
        if (!hasFluid() || fluidCapacity == 0L) return OptionalDouble.empty();
        return OptionalDouble.of(Math.clamp((double) fluidAmount / fluidCapacity, 0.0, 1.0));
    }

    /**
     * Returns rounded inventory fill percentage in {@code [0, 100]}, or {@code -1} when unavailable.
     */
    public int inventoryFillPercent() {
        return ratioToPercent(inventoryFillRatio());
    }

    /**
     * Returns rounded energy fill percentage in {@code [0, 100]}, or {@code -1} when unavailable.
     */
    public int energyFillPercent() {
        return ratioToPercent(energyFillRatio());
    }

    /**
     * Returns rounded fluid fill percentage in {@code [0, 100]}, or {@code -1} when unavailable.
     */
    public int fluidFillPercent() {
        return ratioToPercent(fluidFillRatio());
    }

    private static int ratioToPercent(OptionalDouble ratio) {
        if (ratio.isEmpty()) return UNKNOWN_SLOTS;
        return Math.clamp((int) Math.round(ratio.getAsDouble() * 100.0), 0, 100);
    }
}
