package dev.autoui.logistics;

import dev.autoui.logistics.profiling.LineTimingSnapshot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;

import java.util.ArrayList;
import java.util.Map;
import java.util.List;
import java.util.UUID;

/** Read-only graph observations and timing controls for the operator command. */
public final class FactoryProfiles {
    public record LineView(ResourceLocation dimension, UUID owner, UUID controllerId, BlockPos anchor, String id, String name,
                           boolean ownerOnline, boolean running, int edgeCount, int deferredEdges, LineTimingSnapshot timing) {
        public String qualifiedId() { return dimension + "/" + controllerId + "/" + id; }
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
            for (var owned : data.controllers()) {
                boolean online = server.getPlayerList().getPlayer(owned.ownerId) != null;
                for (var line : owned.all()) {
                    lines.add(new LineView(dimension, owned.ownerId, owned.controllerId, owned.controllerPos, line.id, line.name,
                            online, line.running, line.dag.graph.edges().size(), line.dag.backoff.deferredCount(), line.timingSnapshot()));
                }
            }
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
            case FAULTED, OUT_OF_RANGE -> 5;
        };
    }

    public static final int PAGE_SIZE = 50;

    public record EdgePage(List<EdgeView> rows, int number, int totalPages, int active, EdgeDiagnostic.State worst) {}

    public static EdgePage edges(MinecraftServer server, LineView view, int number, boolean withCauses) {
        var level = server.getLevel(ResourceKey.create(Registries.DIMENSION, view.dimension()));
        var data = level == null ? null : LiveLineData.existing(level);
        var owned = data == null ? null : data.findController(view.controllerId());
        var line = owned != null && owned.matches(view.controllerId(), view.owner(), view.anchor()) ? owned.byId(view.id()) : null;
        int pages = Math.max(1, Math.ceilDiv(line == null ? view.edgeCount() : line.dag.graph.edges().size(), PAGE_SIZE));
        if (line == null || number < 1 || number > pages) return new EdgePage(List.of(), number, pages, 0, null);
        var edges = line.dag.graph.edges();
        // Long operator listings must not run full-graph root analysis or touch endpoint capabilities.
        var causes = withCauses && edges.size() <= PAGE_SIZE
                ? BottleneckAnalyzer.analyze(line, level.getGameTime(), (peer, node) -> List.of(), (peer, edge) -> false)
                : Map.<Integer, EdgeDiagnostic>of();
        int first = (number - 1) * PAGE_SIZE, count = Math.min(PAGE_SIZE, edges.size() - first);
        var rows = new ArrayList<EdgeView>(count);
        int active = 0;
        EdgeDiagnostic.State worst = null;
        for (int i = 0; i < count; i++) {
            var edge = edges.get(first + i);
            var transit = line.dag.transit.get(edge.id());
            var backoff = line.dag.backoffMultiplier(edge.id());
            var diagnostic = causes.get(edge.id());
            if (diagnostic == null) {
                var sample = line.dag.edgeTelemetry(edge.id()).sample(level.getGameTime(), backoff > 1);
                var state = transit != null && transit.fault != null ? EdgeDiagnostic.State.FAULTED
                        : !line.running || !edge.enabled() ? EdgeDiagnostic.State.GATED_OFF : sample.state();
                diagnostic = new EdgeDiagnostic(state, sample.windowUnits(), null, backoff);
            }
            if (diagnostic.state() == EdgeDiagnostic.State.FLOWING) active++;
            else if (severity(diagnostic.state()) > severity(worst)) worst = diagnostic.state();
            rows.add(new EdgeView(edge.id(), edge.type().name(), edge.from(), edge.to(), backoff,
                    transit == null ? -1 : transit.lastAttemptNanos, diagnostic, transit == null ? null : transit.state));
        }
        return new EdgePage(List.copyOf(rows), number, pages, active, worst);
    }

    public static double dispatchMicrosPerTick(MinecraftServer server) { return FactoryScheduler.dispatchMicrosPerTick(server); }

    public static int resetTiming(MinecraftServer server) {
        for (var level : server.getAllLevels()) {
            var data = LiveLineData.existing(level);
            if (data == null) continue;
            for (var owned : data.controllers()) {
                owned.all().forEach(line -> line.dag.transit.values().forEach(edge -> edge.lastAttemptNanos = -1));
            }
        }
        return FactoryScheduler.resetTiming(server);
    }
}
