package dev.autoui.logistics;

import dev.autoui.logistics.profiling.LineTimingSnapshot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** Read-only graph observations and timing controls for the operator command. */
public final class FactoryProfiles {
    public record LineView(ResourceLocation dimension, UUID owner, BlockPos anchor, String id, String name,
                           boolean ownerOnline, boolean running, int activeEdges, int deferredEdges,
                           EdgeDiagnostic.State bottleneck, LineTimingSnapshot timing) {
        public String qualifiedId() { return dimension + "/" + owner + "/" + id; }
    }

    public record EdgeView(int id, String media, int from, int to, int backoffMultiplier, long lastAttemptNanos,
                           EdgeDiagnostic diagnostic, String lastResult) {}

    private FactoryProfiles() {}

    public static List<LineView> lines(MinecraftServer server) {
        var lines = new ArrayList<LineView>();
        for (var level : server.getAllLevels()) {
            var data = LiveLineData.existing(level);
            if (data == null) continue;
            var dimension = level.dimension().location();
            data.forEachOwner((owner, owned) -> {
                boolean online = server.getPlayerList().getPlayer(owner) != null;
                for (var line : owned.all()) {
                    int active = 0;
                    EdgeDiagnostic.State worst = null;
                    for (var edge : line.dag.graph.edges()) {
                        var transit = line.dag.transit.get(edge.id());
                        var state = transit != null && transit.fault != null ? EdgeDiagnostic.State.FAULTED
                                : !line.running || !edge.enabled() ? EdgeDiagnostic.State.GATED_OFF
                                : line.dag.edgeTelemetry(edge.id()).sample(level.getGameTime(), line.dag.backoffMultiplier(edge.id()) > 1).state();
                        if (state == EdgeDiagnostic.State.FLOWING) active++;
                        else if (severity(state) > severity(worst)) worst = state;
                    }
                    lines.add(new LineView(dimension, owner, owned.controllerPos, line.id, line.name, online, line.running,
                            active, Long.bitCount(line.dag.backoff.deferred()), worst, line.timingSnapshot()));
                }
            });
        }
        return lines;
    }

    private static int severity(EdgeDiagnostic.State state) {
        if (state == null) return 0;
        return switch (state) {
            case FLOWING -> 0;
            case GATED_OFF -> 1;
            case THRESHOLD_IDLE -> 2;
            case STARVED -> 3;
            case BACKPRESSURED -> 4;
            case FAULTED -> 5;
        };
    }

    public static List<EdgeView> edges(MinecraftServer server, LineView view) {
        var level = server.getLevel(ResourceKey.create(Registries.DIMENSION, view.dimension()));
        if (level == null) return List.of();
        var data = LiveLineData.existing(level);
        var line = data == null ? null : data.find(view.owner(), view.id());
        if (line == null) return List.of();
        // No port or visibility checks in an operator report. Follow only locally established graph evidence.
        var diagnostics = BottleneckAnalyzer.analyze(line, level.getGameTime(), (peer, node) -> List.of(), (peer, edge) -> false);
        return line.dag.graph.edges().stream().map(edge -> {
                    var transit = line.dag.transit.get(edge.id());
                    return new EdgeView(edge.id(), edge.type().name(), edge.from(), edge.to(),
                            line.dag.backoffMultiplier(edge.id()), transit == null ? -1 : transit.lastAttemptNanos,
                            diagnostics.get(edge.id()), transit == null ? null : transit.state);
                })
                .sorted(Comparator.comparingInt(EdgeView::id)).toList();
    }

    public static double dispatchMicrosPerTick(MinecraftServer server) { return FactoryScheduler.dispatchMicrosPerTick(server); }

    public static int resetTiming(MinecraftServer server) {
        for (var level : server.getAllLevels()) {
            var data = LiveLineData.existing(level);
            if (data != null) data.forEachOwner((owner, lines) -> lines.all().forEach(line ->
                    line.dag.transit.values().forEach(edge -> edge.lastAttemptNanos = -1)));
        }
        return FactoryScheduler.resetTiming(server);
    }
}
