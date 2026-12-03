package dev.autoui.logistics.chemical;

import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.dag.ThresholdRule.Mode;
import dev.autoui.logistics.dag.ThresholdRule.Unit;

import java.util.function.Predicate;

/** Bounded read-only storage checks. A partial window is never a threshold snapshot. */
public final class ChemicalStorage {
    private ChemicalStorage() {}

    public static boolean present(ChemicalPort port) {
        int count = tanks(port);
        if (count > ChemicalTransfer.TANKS_PER_STEP) return true; // The rotating transfer window decides.
        for (int tank = 0; tank < count; tank++) {
            if (capacity(port, tank, 0) > 0) return true;
        }
        return false;
    }

    /** Rules out proven material incompatibility without making any write or drain simulation. */
    public static boolean feedbackEligible(ChemicalPort source, ChemicalPort target, Predicate<ChemicalStack> route) {
        int count = tanks(source);
        ChemicalStack only = ChemicalStack.EMPTY;
        if (count <= ChemicalTransfer.TANKS_PER_STEP) {
            for (int tank = 0; tank < count; tank++) {
                var sample = contents(source, tank);
                if (sample.isEmpty() || !route.test(sample)) continue;
                // For mixed or unobserved stock, prove storage here and defer per-variant checks to transfer.
                if (!only.isEmpty() && !only.id().equals(sample.id())) {
                    only = ChemicalStack.EMPTY;
                    break;
                }
                only = sample;
            }
        }
        int targetCount = tanks(target);
        if (targetCount > ChemicalTransfer.TANKS_PER_STEP) return true;
        for (int tank = 0; tank < Math.min(targetCount, ChemicalTransfer.TANKS_PER_STEP); tank++) {
            if (capacity(target, tank, 0) > 0 && (only.isEmpty() || target.accepts(tank, only))) return true;
        }
        return false;
    }

    static int tanks(ChemicalPort port) {
        int tanks = port.tanks();
        if (tanks < 0) throw new IllegalStateException("Invalid chemical tank count");
        return tanks;
    }

    static ChemicalStack contents(ChemicalPort port, int tank) {
        var stack = port.contents(tank);
        if (stack == null) throw new IllegalStateException("Missing chemical tank contents");
        return stack;
    }

    static long capacity(ChemicalPort port, int tank, long stored) {
        long capacity = port.capacity(tank);
        if (capacity < stored) throw new IllegalStateException("Invalid chemical tank capacity");
        return capacity;
    }

    record Snapshot(ChemicalStack[] stacks, long[] capacities, long stored, long capacity) {
        long clip(ThresholdRule rule, long budget) {
            boolean reserve = rule.mode() == Mode.SOURCE_ABOVE;
            long limit = rule.value();
            if (rule.unit() == Unit.PERCENT) {
                if (capacity == 0) return -1;
                limit = capacity / 100 * limit + (capacity % 100 * limit + (reserve ? 99 : 0)) / 100;
            }
            return Math.clamp(reserve ? stored - limit : limit - stored, 0, budget);
        }
    }

    static Snapshot snapshot(ChemicalPort port, int tanks, ThresholdRule rule) {
        if (tanks <= 0 || tanks > ChemicalTransfer.TANKS_PER_STEP) return null;
        boolean percent = rule.unit() == Unit.PERCENT;
        var stacks = new ChemicalStack[tanks];
        var capacities = percent || rule.mode() == Mode.TARGET_BELOW ? new long[tanks] : null;
        long stored = 0, capacity = 0;
        for (int tank = 0; tank < tanks; tank++) {
            var sample = stacks[tank] = contents(port, tank);
            if (Long.MAX_VALUE - stored < sample.amount()) return null;
            stored += sample.amount();
            if (capacities != null) {
                long limit = capacities[tank] = capacity(port, tank, sample.amount());
                if (percent) {
                    if (Long.MAX_VALUE - capacity < limit) return null;
                    capacity += limit;
                }
            }
        }
        return new Snapshot(stacks, capacities, stored, capacity);
    }
}
