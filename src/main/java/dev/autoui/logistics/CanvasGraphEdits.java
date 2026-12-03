package dev.autoui.logistics;

import dev.autoui.logistics.CanvasEditService.Configuration;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagGraphEditing.Refused;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ExecutionProfile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class CanvasGraphEdits {
    private CanvasGraphEdits() {}

    static DagLineState move(DagLineState current, ExecutionProfile profile, int node, CanvasPosition position) {
        if (!current.devices.containsKey(node)) throw new Refused("invalid");
        if (position.equals(current.graph.position(node))) return current;
        var layout = new HashMap<>(current.graph.layout());
        layout.put(node, position);
        return rebuild(current, profile, current.graph.edges(), layout);
    }

    static DagLineState autoLayout(DagLineState current, ExecutionProfile profile) {
        return current.graph.layout().isEmpty() ? current : rebuild(current, profile, current.graph.edges(), Map.of());
    }

    static DagLineState paste(ProbeScope scope, DagLineState current, ExecutionProfile profile, int id, Edge source) {
        var target = edge(current, id);
        if (target.type() != source.type()) throw new Refused("clipboard_medium");
        var changed = withRules(target, source);
        if (changed.equals(target)) return current;
        if (filterChanged(target, changed)) DagGraphEditing.requireFilterAccess(scope, current, target);
        var edges = new ArrayList<>(current.graph.edges());
        edges.set(edges.indexOf(target), changed);
        var next = rebuild(current, profile, edges, current.graph.layout());
        if (changed.role() == EdgeRole.FEEDBACK) DagGraphEditing.requireReady(scope, next.devices, changed);
        return next;
    }

    static Edge withRules(Edge target, Edge source) {
        return new Edge(target.id(), target.from(), target.to(), source.allow(), target.enabled(), target.relay(),
                target.type(), target.fromFace(), target.toFace(), source.role(), source.priority(), source.threshold(), source.filter());
    }

    static Edge edge(DagLineState dag, int id) {
        return dag.graph.edges().stream().filter(edge -> edge.id() == id).findFirst().orElseThrow(() -> new Refused("invalid"));
    }

    static DagLineState restore(ProbeScope scope, DagLineState current, ExecutionProfile profile, Configuration target) {
        target.graph().validate(profile);
        var next = new DagLineState(target.graph(), target.devices(), target.members());
        for (int node : next.graph.nodes()) {
            boolean bindingChanged = !Objects.equals(next.devices.get(node), current.devices.get(node))
                    || !Objects.equals(next.ports.get(node), current.ports.get(node))
                    || !Objects.equals(next.members.get(node), current.members.get(node));
            if (bindingChanged) DagNodeEditing.requireRestoredBindings(scope, next, profile, node);
            if (next.graph.policy(node).handoff() && (bindingChanged || !current.graph.policy(node).handoff())) {
                var reason = DagHandoffBuffer.eligibility(scope, next, node);
                if (reason != BlockingReason.NONE) throw new Refused(reason == BlockingReason.INACCESSIBLE ? "denied" : "unavailable");
            }
        }
        var previous = byId(current.graph.edges());
        for (var after : next.graph.edges()) {
            var before = previous[after.id()];
            if (filterChanged(before, after)) DagGraphEditing.requireFilterAccess(scope, next, after);
            if (!sameRoute(current, before, next, after) || after.role() == EdgeRole.FEEDBACK && !after.equals(before)) {
                var from = next.devices.get(after.from());
                var to = next.devices.get(after.to());
                if (!ControllerAccess.inRange(from.pos(), to.pos(), scope.linkRadius())) throw new Refused("invalid");
                DagGraphEditing.requireReady(scope, next.devices, after);
                DagNodeEditing.requireEdgeMembers(scope, next, profile, after);
                DagGraphEditing.requireHandoffFace(scope, next, after, true);
                DagGraphEditing.requireHandoffFace(scope, next, after, false);
            }
        }
        retainFaults(current, next, previous);
        return next;
    }

    private static boolean filterChanged(Edge before, Edge after) {
        return before == null ? !after.allow().isEmpty() || !after.filter().isEmpty()
                : !before.allow().equals(after.allow()) || !before.filter().equals(after.filter());
    }

    private static DagLineState rebuild(DagLineState current, ExecutionProfile profile, List<Edge> edges,
                                        Map<Integer, CanvasPosition> layout) {
        var graph = current.graph;
        var next = new DagLineState(new DagGraph(graph.nodes(), edges, graph.ports(), graph.policies(), layout, profile),
                current.devices, current.members);
        retainFaults(current, next, byId(graph.edges()));
        return next;
    }

    private static Edge[] byId(List<Edge> edges) {
        var indexed = new Edge[DagGraph.MAX_EDGES];
        for (var edge : edges) indexed[edge.id()] = edge;
        return indexed;
    }

    private static boolean sameRoute(DagLineState current, Edge before, DagLineState next, Edge after) {
        if (before == null || before.from() != after.from() || before.to() != after.to()
                || before.type() != after.type() || before.fromFace() != after.fromFace() || before.toFace() != after.toFace()
                || before.relay() != after.relay()) return false;
        return unchanged(current, next, after.from()) && unchanged(current, next, after.to())
                && Objects.equals(current.devices.get(after.relay()), next.devices.get(after.relay()));
    }

    private static boolean unchanged(DagLineState current, DagLineState next, int node) {
        return Objects.equals(current.devices.get(node), next.devices.get(node))
                && Objects.equals(current.members.get(node), next.members.get(node));
    }

    private static void retainFaults(DagLineState current, DagLineState next, Edge[] previous) {
        for (var edge : next.graph.edges()) {
            var transit = current.transit.get(edge.id());
            if (transit == null || transit.fault == null || !sameRoute(current, previous[edge.id()], next, edge)) continue;
            var restored = next.edge(edge.id());
            restored.fault = transit.fault;
            restored.lost = transit.lost;
            int node = transit.telemetryFaultNode, member = transit.telemetryFaultMember;
            if (node >= 0 && member >= 0 && Objects.equals(current.device(node, member), next.device(node, member))) {
                restored.faultLocation(node, member);
            }
        }
    }
}
