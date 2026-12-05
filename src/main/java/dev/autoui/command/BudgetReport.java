package dev.autoui.command;

import dev.autoui.logistics.WorkBudgetGovernor;
import dev.autoui.logistics.WorkBudgetGovernor.Context;
import dev.autoui.logistics.WorkBudgetGovernor.Endpoint;
import dev.autoui.logistics.WorkBudgetGovernor.SlowEndpoint;
import dev.autoui.logistics.WorkBudgetGovernor.Snapshot;
import dev.autoui.logistics.WorkBudgetGovernor.Usage;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** One bounded, read-only observation for an operator command. */
record BudgetReport(Snapshot server, Map<Context, Snapshot> lines, Map<Endpoint, SlowEndpoint> slow) {
    static BudgetReport read(WorkBudgetGovernor governor) {
        return new BudgetReport(governor.snapshot(), governor.profiles(), governor.slowEndpoints());
    }

    static String usage(Snapshot snapshot) {
        if (snapshot == null || snapshot.tick() == Long.MIN_VALUE) return "Budget: no retained sample.";
        var tick = snapshot.current();
        var limits = snapshot.limits();
        return "Budget tick=" + snapshot.tick() + " [units/server limit; us; denials]: "
                + lane("probe", tick.probe(), limits.probes()) + lane("recheck", tick.recheck(), limits.rechecks())
                + lane("commit", tick.commit(), limits.commits()) + lane("compile", tick.compile(), limits.compile())
                + lane("maintenance", tick.maintenance(), limits.maintenance()) + "deferred=" + tick.deferred()
                + " slow=" + tick.slowCalls() + " cooldown skips=" + tick.cooldownSkips();
    }

    private static String lane(String name, Usage use, int maximum) {
        return String.format(Locale.ROOT, "%s=%d/%d;%.2f;%d ", name, use.units(), maximum, use.nanos()/1000.0, use.denied());
    }

    static String totals(Snapshot snapshot) {
        if (snapshot == null) return "No retained totals.";
        var t = snapshot.total();
        return "Retained totals [units/denials]: probe=" + total(t.probe()) + " recheck=" + total(t.recheck())
                + " commit=" + total(t.commit()) + " compile=" + total(t.compile()) + " maintenance=" + total(t.maintenance())
                + " deferred=" + t.deferred() + " slow calls=" + t.slowCalls() + " cooldown skips=" + t.cooldownSkips()
                + String.format(Locale.ROOT, " max provider call=%.2f us", t.maxCallNanos()/1000.0);
    }

    private static String total(Usage usage) { return usage.units() + "/" + usage.denied(); }

    List<String> warnings(Context filter, int count) {
        return slow.entrySet().stream().filter(e -> filter == null || filter.equals(e.getValue().lastContext()))
                .sorted(Map.Entry.<Endpoint, SlowEndpoint>comparingByValue(Comparator.comparingLong(SlowEndpoint::maxNanos))
                        .reversed().thenComparing(e -> e.getKey().dimension()).thenComparingLong(e -> e.getKey().position())
                        .thenComparingInt(e -> e.getKey().face()).thenComparing(e -> e.getKey().media()))
                .limit(count).map(e -> endpoint(e.getKey(), e.getValue(), server.tick())).toList();
    }

    static String endpoint(Endpoint p, SlowEndpoint s, long tick) {
        String face = p.face() >= 0 && p.face() < 6 ? Direction.from3DDataValue(p.face()).getName() : "unsided";
        return String.format(Locale.ROOT, "Slow %s %s %s/%s: last %s %.2f us, peak %.2f us, slow calls=%d, retry in %d ticks",
                p.dimension(), BlockPos.of(p.position()).toShortString(), face, p.media(), s.commit() ? "commit" : "probe",
                s.lastNanos()/1000.0, s.maxNanos()/1000.0, s.slowCalls(), Math.max(0, s.retryAtTick()-tick));
    }
}
