package dev.autoui.logistics;

import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.DagNetwork.PeerDirection;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** Private buckets of explicitly marked primary bindings, scoped to an owner and dimension. */
final class DagHandoffIndex {
    private final Map<BlockPos, Map<Line, Endpoint>> positions = new HashMap<>();

    record Endpoint(Line line, int node, Device device, List<Edge> edges, int reads, int writes) {}

    record Link(Endpoint endpoint, int downstream, int upstream) {
        PeerDirection direction() {
            if (downstream != 0 && upstream != 0) return PeerDirection.BIDIRECTIONAL;
            return downstream != 0 ? PeerDirection.DOWNSTREAM : PeerDirection.UPSTREAM;
        }

        boolean uses(Edge edge) {
            int media = medium(edge.type());
            return (edge.from() == endpoint.node() && (downstream & media) != 0)
                    || (edge.to() == endpoint.node() && (upstream & media) != 0);
        }
    }

    void add(Line line, DagLineState graph) {
        if (!graph.valid() || !line.profile.allowCrossCanvasHandoff() || line.profile.maxHandoffPeersPerBuffer() == 0) return;
        for (int node : graph.graph.nodes()) {
            if (!graph.graph.policy(node).handoff()) continue;
            var device = graph.devices.get(node);
            var edges = graph.graph.edges().stream().filter(edge -> edge.from() == node || edge.to() == node).toList();
            int reads = 0, writes = 0;
            for (var edge : edges) {
                if (edge.from() == node) reads |= medium(edge.type());
                else writes |= medium(edge.type());
            }
            if (reads == 0 && writes == 0) continue;
            positions.computeIfAbsent(device.pos(), at -> new HashMap<>())
                    .put(line, new Endpoint(line, node, device, edges, reads, writes));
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

    List<Link> peers(Line line, int node, Predicate<Endpoint> authorized) {
        var device = line.dag.devices.get(node);
        var bucket = device == null ? null : positions.get(device.pos());
        var source = bucket == null ? null : bucket.get(line);
        if (source == null || source.node() != node || !authorized.test(source)) return List.of();

        var peers = new ArrayList<Link>();
        for (var target : bucket.values()) {
            if (target.line() == line || !authorized.test(target)) continue;
            int downstream = source.writes() & target.reads(), upstream = source.reads() & target.writes();
            if (downstream != 0 || upstream != 0) peers.add(new Link(target, downstream, upstream));
        }
        peers.sort(Comparator.comparing(peer -> peer.endpoint().line().id));
        return List.copyOf(peers.subList(0, Math.min(peers.size(), line.profile.maxHandoffPeersPerBuffer())));
    }

    private static int medium(MediaType type) { return 1 << type.ordinal(); }
}
