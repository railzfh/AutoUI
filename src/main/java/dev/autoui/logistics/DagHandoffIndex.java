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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** Private buckets of explicitly marked primary bindings, scoped to one physical controller. */
final class DagHandoffIndex {
    private final Map<BlockPos, Map<Line, Endpoint>> positions = new HashMap<>();

    record PortUse(MediaType type, Direction face, boolean output) {}

    record Endpoint(Line line, int node, Device device, List<Edge> edges, Map<PortUse, List<Edge>> ports,
                    int reads, int writes) {}

    record Link(Endpoint endpoint, PeerDirection direction, Map<PortUse, List<Edge>> matchesBySource, Set<Integer> edgeIds) {
        Link(Endpoint endpoint, PeerDirection direction, Map<PortUse, List<Edge>> matches) {
            this(endpoint, direction, Map.copyOf(matches), matchedIds(matches));
        }

        List<Edge> matches(PortUse use) { return matchesBySource.getOrDefault(use, List.of()); }

        boolean uses(Edge edge) { return edgeIds.contains(edge.id()); }

        private static Set<Integer> matchedIds(Map<PortUse, List<Edge>> matches) {
            var ids = new HashSet<Integer>();
            for (var group : matches.values()) for (var edge : group) ids.add(edge.id());
            return Set.copyOf(ids);
        }
    }

    void add(Line line, DagLineState graph) {
        if (!graph.valid() || !line.profile.allowCrossCanvasHandoff() || line.profile.maxHandoffPeersPerBuffer() == 0) return;
        for (int node : graph.graph.nodes()) {
            if (!graph.graph.policy(node).handoff()) continue;
            var device = graph.devices.get(node);
            if (device.lost() || device.deviceId() != null && !device.shared()) continue;
            var edges = graph.incidentEdges(node);
            var ports = new HashMap<PortUse, List<Edge>>();
            int reads = 0, writes = 0;
            for (var edge : edges) {
                boolean output = edge.from() == node;
                if (output) reads |= medium(edge.type());
                else writes |= medium(edge.type());
                var port = new PortUse(edge.type(), DagDeviceAccess.side(device, edge, output), output);
                ports.computeIfAbsent(port, ignored -> new ArrayList<>()).add(edge);
            }
            if (reads == 0 && writes == 0) continue;
            ports.replaceAll((use, group) -> List.copyOf(group));
            positions.computeIfAbsent(device.pos(), at -> new HashMap<>())
                    .put(line, new Endpoint(line, node, device, edges, Map.copyOf(ports), reads, writes));
        }
    }

    void remove(Line line, DagLineState graph) {
        for (int node : graph.graph.nodes()) {
            if (!graph.graph.policy(node).handoff()) continue;
            removeNode(line, node, graph.devices.get(node).pos());
        }
    }

    void removeNode(Line line, int node, BlockPos pos) {
        var bucket = positions.get(pos);
        var endpoint = bucket == null ? null : bucket.get(line);
        if (endpoint == null || endpoint.node() != node) return;
        bucket.remove(line);
        if (bucket.isEmpty()) positions.remove(pos);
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
        for (var reader : List.copyOf(bucket.values())) {
            var line = reader.line();
            var dag = line.dag;
            var binding = dag.devices.get(reader.node());
            if (line == writer || !line.running || binding == null || binding.lost()
                    || !device.block().equals(reader.device().block())
                    || !sameIdentity(device, reader.device())
                    || (reader.reads() & medium(edge.type())) == 0) continue;
            for (var entry : reader.ports().entrySet()) {
                var use = entry.getKey();
                if (!use.output() || use.type() != edge.type()) continue;
                for (var consumer : entry.getValue()) {
                    if (dag.graph.edgeById(consumer.id()) != consumer) continue;
                    int index = dag.graph.scheduleIndex(consumer.id());
                    if (!dag.waitingFor(index)) continue;
                    int faceBit = 1 << use.face().ordinal();
                    if ((checkedFaces & faceBit) == 0) {
                        checkedFaces |= faceBit;
                        // Different sides can have independent stores. Prove each face once per real write.
                        if (!checkedWriter) {
                            written = DagHandoffBuffer.backing(scope, writer.dag, edge, false);
                            checkedWriter = true;
                        }
                        if (written != null) {
                            var backing = DagHandoffBuffer.backing(scope, writer.dag, device, edge.type(), use.face());
                            if (backing != null && written.sharesBacking(backing)) sharedFaces |= faceBit;
                        }
                    }
                    if ((sharedFaces & faceBit) != 0 && line.dag == dag) dag.backoff.wakeNext(index, tick);
                }
            }
        }
    }

    void hintWritten(Line writer, Edge edge, long tick) {
        var dag = writer.dag;
        if (dag.graph.edgeById(edge.id()) != edge || !dag.graph.policy(edge.to()).handoff()) return;
        var device = dag.devices.get(edge.to());
        var bucket = positions.get(device.pos());
        if (bucket == null || bucket.size() < 2 || !bucket.containsKey(writer)) return;
        // At most one hint per peer, independent of its fanout. A hint cannot assert shared stock or authorize a probe.
        for (var reader : bucket.values()) {
            var line = reader.line();
            var binding = line.dag.devices.get(reader.node());
            if (line != writer && line.running && binding != null && !binding.lost()
                    && device.block().equals(reader.device().block()) && sameIdentity(device, reader.device())
                    && (reader.reads() & medium(edge.type())) != 0) {
                line.dag.handoffHint(reader.node(), edge.type(), tick);
            }
        }
    }

    List<Link> peers(Line line, int node, Function<Endpoint, Map<PortUse, Storage>> probe) {
        var device = line.dag.devices.get(node);
        var bucket = device == null ? null : positions.get(device.pos());
        var source = bucket == null ? null : bucket.get(line);
        if (source == null || source.node() != node) return List.of();

        var peers = new ArrayList<Link>();
        Map<PortUse, Storage> sourcePorts = null;
        // Buckets are limited to the controller's canvases; each endpoint has at most two uses per declared port.
        for (var target : List.copyOf(bucket.values())) {
            if (target.line() == line || !sameIdentity(source.device(), target.device())
                    || ((source.writes() & target.reads()) | (source.reads() & target.writes())) == 0) continue;
            if (sourcePorts == null) {
                sourcePorts = probe.apply(source);
                if (sourcePorts.isEmpty()) return List.of();
            }
            var targetPorts = probe.apply(target);
            boolean downstream = false, upstream = false;
            var matches = new HashMap<PortUse, List<Edge>>();
            for (var entry : targetPorts.entrySet()) {
                var use = entry.getKey();
                var matchingEdges = target.ports().get(use);
                for (var local : sourcePorts.entrySet()) {
                    var localUse = local.getKey();
                    if (localUse.type() != use.type() || localUse.output() == use.output()
                            || localUse.face() != use.face() && !entry.getValue().sharesBacking(local.getValue())) continue;
                    matches.computeIfAbsent(localUse, ignored -> new ArrayList<>()).addAll(matchingEdges);
                    if (use.output()) downstream = true;
                    else upstream = true;
                }
            }
            if (!downstream && !upstream || positions.get(device.pos()) != bucket
                    || bucket.get(line) != source || bucket.get(target.line()) != target) continue;
            matches.replaceAll((use, group) -> {
                group.sort(Comparator.comparingInt(edge -> target.line().dag.graph.edgeIndex(edge.id())));
                return List.copyOf(group);
            });
            var direction = downstream && upstream ? PeerDirection.BIDIRECTIONAL
                    : downstream ? PeerDirection.DOWNSTREAM : PeerDirection.UPSTREAM;
            peers.add(new Link(target, direction, matches));
        }
        peers.sort(Comparator.comparing(peer -> peer.endpoint().line().id));
        return List.copyOf(peers.subList(0, Math.min(peers.size(), line.profile.maxHandoffPeersPerBuffer())));
    }

    private static int medium(MediaType type) { return 1 << type.ordinal(); }

    private static boolean sameIdentity(Device a, Device b) { return java.util.Objects.equals(a.deviceId(), b.deviceId()); }
}
