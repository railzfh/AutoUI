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
                           boolean running, int deferredEdges, LineTimingSnapshot timing) {
        public String qualifiedId() { return dimension + "/" + owner + "/" + id; }
    }

    public record EdgeView(int id, String media, int from, int to, int backoffMultiplier, EdgeDiagnostic diagnostic) {}

    private FactoryProfiles() {}

    public static List<LineView> lines(MinecraftServer server) {
        var lines = new ArrayList<LineView>();
        for (var level : server.getAllLevels()) {
            var data = LiveLineData.existing(level);
            if (data == null) continue;
            var dimension = level.dimension().location();
            data.forEachOwner((owner, owned) -> {
                for (var line : owned.all()) {
                    lines.add(new LineView(dimension, owner, owned.controllerPos, line.id, line.name, line.running,
                            Long.bitCount(line.dag.backoff.deferred()), line.timingSnapshot()));
                }
            });
        }
        return lines;
    }

    public static List<EdgeView> edges(MinecraftServer server, LineView view) {
        var level = server.getLevel(ResourceKey.create(Registries.DIMENSION, view.dimension()));
        if (level == null) return List.of();
        var data = LiveLineData.existing(level);
        var line = data == null ? null : data.find(view.owner(), view.id());
        if (line == null) return List.of();
        // No port or visibility checks in an operator report. Follow only locally established graph evidence.
        var diagnostics = BottleneckAnalyzer.analyze(line, level.getGameTime(), (peer, node) -> List.of(), (peer, edge) -> false);
        return line.dag.graph.edges().stream().map(edge -> new EdgeView(edge.id(), edge.type().name(), edge.from(), edge.to(),
                line.dag.backoffMultiplier(edge.id()), diagnostics.get(edge.id())))
                .sorted(Comparator.comparingInt(EdgeView::id)).toList();
    }

    public static double dispatchMicrosPerTick(MinecraftServer server) { return FactoryScheduler.dispatchMicrosPerTick(server); }

    public static int resetTiming(MinecraftServer server) { return FactoryScheduler.resetTiming(server); }
}
