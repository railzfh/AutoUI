package dev.autoui.client.dag;

import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.dag.ThresholdRule.Mode;
import dev.autoui.logistics.dag.ThresholdRule.Unit;

import java.util.List;

import static dev.autoui.logistics.dag.DagGraph.MAX_PRIORITY;

/** Local choices until a single ADD_EDGE or SET_POLICY request is ready. */
final class DagPolicyDraft {
    private EdgeRole role;
    private int priority;
    private Mode mode;
    private Unit unit;
    private String amount;

    DagPolicyDraft(EdgeRole role) { this(role, 0, ThresholdRule.NONE); }

    DagPolicyDraft(EdgeView edge) { this(edge.role(), edge.priority(), edge.threshold()); }

    private DagPolicyDraft(EdgeRole role, int priority, ThresholdRule rule) {
        this.role = role;
        this.priority = priority;
        mode = rule.mode();
        unit = enabled() ? rule.unit() : Unit.PERCENT;
        amount = enabled() ? Integer.toString(rule.value()) : "50";
    }

    EdgeRole role() { return role; }
    int priority() { return priority; }
    Mode mode() { return mode; }
    Unit unit() { return unit; }
    String amount() { return amount; }
    boolean enabled() { return mode != Mode.NONE; }

    void cycleRole(List<EdgeRole> roles) {
        if (!roles.isEmpty()) role = roles.get((roles.indexOf(role) + 1) % roles.size());
    }

    void cyclePriority() { priority = (priority + 1) % (MAX_PRIORITY + 1); }

    void cycleMode() {
        mode = switch (mode) {
            case NONE -> Mode.TARGET_BELOW;
            case TARGET_BELOW -> Mode.SOURCE_ABOVE;
            case SOURCE_ABOVE -> Mode.NONE;
        };
    }

    void cycleUnit(MediaType type) {
        unit = unit == Unit.PERCENT ? Unit.ABSOLUTE : Unit.PERCENT;
        amount = presets(type).get(1).toString();
    }

    List<Integer> presets(MediaType type) {
        if (unit == Unit.PERCENT) return List.of(25, 50, 75);
        return switch (type) {
            case ITEM -> List.of(16, 32, 64);
            case FLUID, CHEMICAL -> List.of(250, 500, 1000);
            case ENERGY -> List.of(256, 1024, 4096);
        };
    }

    private int minimum() { return unit == Unit.PERCENT ? 1 : 0; }
    private int maximum() { return unit == Unit.PERCENT ? 99 : Integer.MAX_VALUE; }

    boolean acceptsAmount(String text) {
        if (text.isEmpty()) return true;
        if (!text.chars().allMatch(ch -> ch >= '0' && ch <= '9')) return false;
        try {
            int value = Integer.parseInt(text);
            return value >= minimum() && value <= maximum();
        } catch (NumberFormatException overflow) {
            return false;
        }
    }

    void amount(String text) {
        if (acceptsAmount(text)) amount = text;
    }

    void adjust(int delta) {
        long value = amount.isEmpty() ? minimum() : Integer.parseInt(amount);
        amount = Long.toString(Math.clamp(value + delta, minimum(), maximum()));
    }

    ThresholdRule threshold() {
        if (!enabled()) return ThresholdRule.NONE;
        return amount.isEmpty() ? null : new ThresholdRule(mode, unit, Integer.parseInt(amount));
    }
}
