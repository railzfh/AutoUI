package dev.autoui.logistics;

import java.util.ArrayList;
import java.util.List;

/** One immutable, validated snapshot of the server's factory progression rules. */
public record FactoryBalance(List<Integer> intervals, List<Integer> multipliers, List<Integer> members,
                             List<Integer> radii, List<Integer> speedCosts, List<Integer> throughputCosts,
                             List<Integer> arrayCosts, boolean powerEnabled, int capacityFe, int idleFe,
                             int operationFe, int upgradeSurchargeFe) {
    public static final int MIN_SPEED_TICKS = 2, MAX_SPEED_TICKS = 1200, MAX_THROUGHPUT_MULTIPLIER = 16;
    static final int MAX_COST = 36 * 64, MAX_FE = 1_000_000_000;
    public static final FactoryBalance DEFAULT = new FactoryBalance(List.of(20, 15, 10, 6, 4), List.of(1, 2, 4, 8),
            List.of(16, 32, 48, 64), List.of(16, 32, 64), List.of(1, 2, 4, 8), List.of(1, 3, 6),
            List.of(1, 2, 4), false, 100_000, 1, 4, 1);

    public FactoryBalance {
        intervals = curve(intervals, 5, MIN_SPEED_TICKS, MAX_SPEED_TICKS, -1);
        multipliers = curve(multipliers, 4, 1, MAX_THROUGHPUT_MULTIPLIER, 1);
        members = curve(members, 4, 1, 64, 1);
        radii = curve(radii, 3, 1, 64, 1);
        speedCosts = curve(speedCosts, 4, 1, MAX_COST, 0);
        throughputCosts = curve(throughputCosts, 3, 1, MAX_COST, 0);
        arrayCosts = curve(arrayCosts, 3, 1, MAX_COST, 0);
        capacityFe = Math.clamp(capacityFe, 1, MAX_FE);
        idleFe = Math.clamp(idleFe, 0, MAX_FE);
        operationFe = Math.clamp(operationFe, 0, MAX_FE);
        upgradeSurchargeFe = Math.clamp(upgradeSurchargeFe, 0, MAX_FE);
    }

    private static List<Integer> curve(List<Integer> values, int size, int min, int max, int direction) {
        if (values.size() != size) throw new IllegalArgumentException("Wrong number of factory tiers");
        var result = new ArrayList<Integer>(size);
        for (int raw : values) {
            int bounded = Math.clamp(raw, min, max);
            if (!result.isEmpty() && direction != 0)
                bounded = direction < 0 ? Math.min(result.getLast(), bounded) : Math.max(result.getLast(), bounded);
            result.add(bounded);
        }
        return List.copyOf(result);
    }

    public static FactoryBalance current() { return FactoryServerConfig.current(); }
    public int speedTicks(int level) { return intervals.get(level); }
    public int throughputMultiplier(int level) { return multipliers.get(level); }
    public int arrayMembers(int level) { return members.get(level); }
    public int radius(int tier) { return radii.get(tier); }
    public int speedCost(int currentLevel) { return speedCosts.get(currentLevel); }
    public int throughputCost(int currentLevel) { return throughputCosts.get(currentLevel); }
    public int arrayCost(int currentLevel) { return arrayCosts.get(currentLevel); }
}
