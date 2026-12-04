package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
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

    record Link(Endpoint endpoint, long downstream, long upstream, Map<PortUse, Long> matchesBySource) {
        Link { matchesBySource = Map.copyOf(matchesBySource); }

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
            if (device.lost() || device.deviceId() != null && !device.shared()) continue;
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

    void written(ProbeScope scope, Line writer, Edge edge, long tick) {
        if (!writer.dag.graph.policy(edge.to()).handoff()) return;
        var device = writer.dag.devices.get(edge.to());
        var bucket = positions.get(device.pos());
        if (bucket == null || bucket.size() < 2 || !bucket.containsKey(writer)) return;
        var face = DagDeviceAccess.side(device, edge, false);
        Storage written = null;
        int checkedFaces = 1 << face.ordinal(), sharedFaces = checkedFaces;
        boolean checkedWriter = false;
        for (var reader : bucket.values()) {
            var line = reader.line();
            if (line == writer || !line.running || line.dag.devices.get(reader.node()).lost()
                    || !device.block().equals(reader.device().block())
                    || !sameIdentity(device, reader.device())
                    || (reader.reads() & medium(edge.type())) == 0) continue;
            long deferred = line.dag.waitingEdgeIds();
            if (deferred == 0) continue;
            long wake = 0;
            for (var entry : reader.ports().entrySet()) {
                var use = entry.getKey();
                long edges = entry.getValue() & deferred;
                if (!use.output() || use.type() != edge.type() || edges == 0) continue;
                int faceBit = 1 << use.face().ordinal();
                if ((checkedFaces & faceBit) == 0) {
                    checkedFaces |= faceBit;
                    // Different sides may expose independent stores. Prove each face only once per real write.
                    if (!checkedWriter) {
                        written = DagHandoffBuffer.backing(scope, writer.dag, edge, false);
                        checkedWriter = true;
                    }
                    if (written != null) {
                        var backing = DagHandoffBuffer.backing(scope, writer.dag, device, edge.type(), use.face());
                        if (backing != null && written.sharesBacking(backing)) sharedFaces |= faceBit;
                    }
                }
                if ((sharedFaces & faceBit) != 0) wake |= edges;
            }
            if (wake != 0) line.dag.backoff.wakeNext(wake, tick);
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
            if (target.line() == line || !sameIdentity(source.device(), target.device())
                    || ((source.writes() & target.reads()) | (source.reads() & target.writes())) == 0) continue;
            if (sourcePorts == null) {
                sourcePorts = probe.apply(source);
                if (sourcePorts.isEmpty()) return List.of();
            }
            var targetPorts = probe.apply(target);
            long downstream = 0, upstream = 0;
            var matches = new HashMap<PortUse, Long>();
            for (var entry : targetPorts.entrySet()) {
                var use = entry.getKey();
                long matchingEdges = target.ports().get(use);
                for (var local : sourcePorts.entrySet()) {
                    var localUse = local.getKey();
                    if (localUse.type() != use.type() || localUse.output() == use.output()
                            || localUse.face() != use.face() && !entry.getValue().sharesBacking(local.getValue())) continue;
                    matches.merge(localUse, matchingEdges, (left, right) -> left | right);
                    if (use.output()) downstream |= matchingEdges;
                    else upstream |= matchingEdges;
                }
            }
            if (downstream != 0 || upstream != 0) peers.add(new Link(target, downstream, upstream, matches));
        }
        peers.sort(Comparator.comparing(peer -> peer.endpoint().line().id));
        return List.copyOf(peers.subList(0, Math.min(peers.size(), line.profile.maxHandoffPeersPerBuffer())));
    }

    private static int medium(MediaType type) { return 1 << type.ordinal(); }

    private static boolean sameIdentity(Device a, Device b) { return java.util.Objects.equals(a.deviceId(), b.deviceId()); }
}
