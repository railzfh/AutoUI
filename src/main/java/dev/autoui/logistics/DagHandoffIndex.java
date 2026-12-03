package dev.autoui.logistics;

import dev.autoui.logistics.DagHandoffBuffer.Storage;
import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.DagNetwork.PeerDirection;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Private buckets of explicitly marked primary bindings, scoped to an owner and dimension. */
final class DagHandoffIndex {
    private final Map<BlockPos, Map<Line, Endpoint>> positions = new HashMap<>();

    record PortUse(MediaType type, Direction face, boolean output) {}

    record Endpoint(Line line, int node, Device device, List<Edge> edges, Map<PortUse, Long> ports, int reads, int writes) {}

    record Link(Endpoint endpoint, long downstream, long upstream) {
        PeerDirection direction() {
            if (downstream != 0 && upstream != 0) return PeerDirection.BIDIRECTIONAL;
            return downstream != 0 ? PeerDirection.DOWNSTREAM : PeerDirection.UPSTREAM;
        }

        boolean uses(Edge edge) {
            return ((downstream | upstream) & (1L << edge.id())) != 0;
        }
    }

    void add(Line line, DagLineState graph) {
        if (!graph.valid() || !line.profile.allowCrossCanvasHandoff() || line.profile.maxHandoffPeersPerBuffer() == 0) return;
        for (int node : graph.graph.nodes()) {
            if (!graph.graph.policy(node).handoff()) continue;
            var device = graph.devices.get(node);
            var edges = graph.graph.edges().stream().filter(edge -> edge.from() == node || edge.to() == node).toList();
            var ports = new HashMap<PortUse, Long>();
            int reads = 0, writes = 0;
            for (var edge : edges) {
                boolean output = edge.from() == node;
                if (output) reads |= medium(edge.type());
                else writes |= medium(edge.type());
                var port = new PortUse(edge.type(), DagDeviceAccess.side(device, edge, output), output);
                ports.merge(port, 1L << edge.id(), (left, right) -> left | right);
            }
            if (reads == 0 && writes == 0) continue;
            positions.computeIfAbsent(device.pos(), at -> new HashMap<>())
                    .put(line, new Endpoint(line, node, device, edges, Map.copyOf(ports), reads, writes));
        }
    }

    void remove(Line line, DagLineState graph) {
        for (int node : graph.graph.nodes()) {
            if (!graph.graph.policy(node).handoff()) continue;
            var pos = graph.devices.get(node).pos();
            var bucket = positions.get(pos);
            if (bucket == null) continue;
            bucket.remove(line);
            if (bucket.isEmpty()) positions.remove(pos);
        }
    }

    List<Link> peers(Line line, int node, Function<Endpoint, Map<PortUse, Storage>> probe) {
        var device = line.dag.devices.get(node);
        var bucket = device == null ? null : positions.get(device.pos());
        var source = bucket == null ? null : bucket.get(line);
        if (source == null || source.node() != node) return List.of();

        var peers = new ArrayList<Link>();
        Map<PortUse, Storage> sourcePorts = null;
        // Buckets are limited to the owner's canvases; each endpoint has at most two uses per declared port.
        for (var target : bucket.values()) {
            if (target.line() == line || ((source.writes() & target.reads()) | (source.reads() & target.writes())) == 0) continue;
            if (sourcePorts == null) {
                sourcePorts = probe.apply(source);
                if (sourcePorts.isEmpty()) return List.of();
            }
            var targetPorts = probe.apply(target);
            long downstream = 0, upstream = 0;
            for (var entry : targetPorts.entrySet()) {
                var use = entry.getKey();
                if (!matches(sourcePorts, use, entry.getValue())) continue;
                long matchingEdges = target.ports().get(use);
                if (use.output()) downstream |= matchingEdges;
                else upstream |= matchingEdges;
            }
            if (downstream != 0 || upstream != 0) peers.add(new Link(target, downstream, upstream));
        }
        peers.sort(Comparator.comparing(peer -> peer.endpoint().line().id));
        return List.copyOf(peers.subList(0, Math.min(peers.size(), line.profile.maxHandoffPeersPerBuffer())));
    }

    private static boolean matches(Map<PortUse, Storage> source, PortUse target, Storage storage) {
        for (var entry : source.entrySet()) {
            var use = entry.getKey();
            if (use.type() == target.type() && use.output() != target.output()
                    && (use.face() == target.face() || storage.sharesBacking(entry.getValue()))) return true;
        }
        return false;
    }

    private static int medium(MediaType type) { return 1 << type.ordinal(); }
}
