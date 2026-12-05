package dev.autoui.logistics;

import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagGraphEditing.Refused;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.dag.CompileBudget;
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
    record Configuration(DagGraph graph, Map<Integer, Device> devices, Map<Integer, Map<Integer, Device>> members) {
        Configuration(DagLineState dag) { this(dag.graph, dag.devices, dag.members); }
    }

    private CanvasGraphEdits() {}

    static DagLineState move(DagLineState current, ExecutionProfile profile, int node, CanvasPosition position) {
        return move(current, profile, node, position, CompileBudget.candidate());
    }

    static DagLineState move(DagLineState current, ExecutionProfile profile, int node, CanvasPosition position, CompileBudget budget) {
        if (!current.devices.containsKey(node)) throw new Refused("invalid");
        if (position.equals(current.graph.position(node))) return current;
        budget.reserve(current.graph.layout().size());
        var layout = new HashMap<>(current.graph.layout());
        layout.put(node, position);
        return rebuild(current, profile, current.graph.edges(), layout, budget);
    }

    static DagLineState autoLayout(DagLineState current, ExecutionProfile profile, CompileBudget budget) {
        return current.graph.layout().isEmpty() ? current : rebuild(current, profile, current.graph.edges(), Map.of(), budget);
    }

    static DagLineState paste(ProbeScope scope, DagLineState current, ExecutionProfile profile, int id, Edge source,
                              CompileBudget budget) {
        var target = edge(current, id);
        if (target.type() != source.type()) throw new Refused("clipboard_medium");
        var changed = withRules(target, source);
        if (changed.equals(target)) return current;
        boolean checkFilter = filterChanged(target, changed);
        budget.reserve(2L * current.graph.edges().size());
        if (checkFilter) DagGraphEditing.requireFilterAccess(scope, current, target);
        var edges = new ArrayList<>(current.graph.edges());
        edges.set(edges.indexOf(target), changed);
        var next = rebuild(current, profile, edges, current.graph.layout(), budget);
        if (changed.role() == EdgeRole.FEEDBACK) DagGraphEditing.requireReady(scope, next.devices, changed);
        if (checkFilter) DagGraphEditing.requireFilterAccess(scope, current, target);
        return next;
    }

    static Edge withRules(Edge target, Edge source) {
        return new Edge(target.id(), target.from(), target.to(), source.allow(), target.enabled(), target.relay(),
                target.type(), target.fromFace(), target.toFace(), source.role(), source.priority(), source.threshold(), source.filter());
    }

    static Edge edge(DagLineState dag, int id) {
        var edge = dag.graph.edgeById(id);
        if (edge == null) throw new Refused("invalid");
        return edge;
    }

    static DagLineState restore(ProbeScope scope, DagLineState current, ExecutionProfile profile, Configuration target,
                                 CompileBudget budget) {
        budget.reserve(GraphWorkQueue.geometry(target.graph()));
        target.graph().validate(profile);
        var next = GraphWorkQueue.prepareState(budget, target.graph(), target.devices(), target.members());
        for (int node : next.graph.nodes()) {
            budget.work(1);
            var restored = next.members.get(node);
            if (restored != null && restored.size() + 1 > profile.maxParallelMembersPerNode()) {
                // A lower pack limit grandfathers existing bindings. An undo cannot enroll removed ones again.
                var previous = current.members.getOrDefault(node, Map.of());
                budget.work(restored.size());
                if (!previous.entrySet().containsAll(restored.entrySet())) throw new Refused("limit");
            }
            boolean bindingChanged = !Objects.equals(next.devices.get(node), current.devices.get(node))
                    || !Objects.equals(next.ports.get(node), current.ports.get(node))
                    || !Objects.equals(next.members.get(node), current.members.get(node));
            if (bindingChanged) DagNodeEditing.requireRestoredBindings(scope, next, profile, node);
            if (next.graph.policy(node).handoff() && (bindingChanged || !current.graph.policy(node).handoff())) {
                var reason = DagHandoffBuffer.eligibility(scope, next, node);
                if (reason != BlockingReason.NONE) throw new Refused(reason == BlockingReason.INACCESSIBLE ? "denied" : "unavailable");
            }
        }
        for (var after : next.graph.edges()) {
            budget.work(1);
            var before = current.graph.edgeById(after.id());
            if (filterChanged(before, after)) DagGraphEditing.requireFilterAccess(scope, next, after);
            if (!sameRoute(current, before, next, after) || after.role() == EdgeRole.FEEDBACK && !after.equals(before)) {
                DagGraphEditing.requireRoute(scope, next, profile, after);
            }
        }
        budget.reserve(current.transit.size());
        retainFaults(current, next, -1);
        return next;
    }

    private static boolean filterChanged(Edge before, Edge after) {
        return before == null ? !after.allow().isEmpty() || !after.filter().isEmpty()
                : !before.allow().equals(after.allow()) || !before.filter().equals(after.filter());
    }

    private static DagLineState rebuild(DagLineState current, ExecutionProfile profile, List<Edge> edges,
                                        Map<Integer, CanvasPosition> layout, CompileBudget budget) {
        var graph = current.graph;
        var compiled = DagGraph.compileCandidate(graph.nodes(), edges, graph.ports(), graph.policies(), layout, profile, budget);
        var next = GraphWorkQueue.prepareState(budget, compiled, current.devices, current.members);
        budget.reserve(current.transit.size());
        retainFaults(current, next, -1);
        return next;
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

    static void retainEscrow(DagLineState current, DagLineState next) {
        for (var entry : current.transit.entrySet()) {
            if (entry.getValue().pending.isEmpty()) continue;
            int id = entry.getKey();
            var before = current.graph.edgeById(id);
            var after = next.graph.edgeById(id);
            if (after == null || !sameRoute(current, before, next, after)
                    || before.role() != after.role() || filterChanged(before, after)) {
                throw new Refused("held");
            }
            // Never hand a candidate a mutable stock object owned by the active graph.
            next.edge(id).pending = entry.getValue().pending.copy();
        }
    }

    static void retainFaults(DagLineState current, DagLineState next, int acknowledged) {
        for (var entry : current.transit.entrySet()) {
            int id = entry.getKey();
            var transit = entry.getValue();
            if (transit.fault == null || id == acknowledged) continue;
            var edge = next.graph.edgeById(id);
            if (edge == null || !sameRoute(current, current.graph.edgeById(id), next, edge)) continue;
            var restored = next.edge(id);
            restored.fault = transit.fault;
            restored.lost = transit.lost;
            int node = transit.telemetryFaultNode, member = transit.telemetryFaultMember;
            if (node == edge.from() || node == edge.to() || node >= 0 && node == edge.relay()) {
                var binding = current.device(node, member);
                if (binding != null && binding.equals(next.device(node, member))) restored.faultLocation(node, member);
            }
        }
    }
}
