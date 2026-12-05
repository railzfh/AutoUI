package dev.autoui.logistics;

import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.dag.CompileBudget;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.DagGraphCodec;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.registry.RegistrarPorts;
import dev.autoui.logistics.registry.RegistrarRegistry;
import dev.autoui.logistics.registry.RelativeFace;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Projects verified registry bindings into a candidate graph without mutating its source. */
final class RegistrarGraph {
    private RegistrarGraph() {}

    static void sync(Line line, int node, int member, UUID id, BlockPos pos, ResourceLocation block,
                     Direction front, boolean lost, boolean shared) {
        sync(line, node, member, id, pos, block, front, lost, shared, CompileBudget.candidate());
    }

    static void sync(Line line, int node, int member, UUID id, BlockPos pos, ResourceLocation block,
                     Direction front, boolean lost, boolean shared, CompileBudget budget) {
        var current = editable(line);
        if (node < 0 || member < 0 || member > NodePolicy.MAX_MEMBER_ID
                || id == null || pos == null || !DagLineStore.validPosition(pos)) {
            throw new IllegalArgumentException("Invalid registry binding");
        }
        var previous = current.device(node, member);
        if (previous == null && lost || previous != null && (!previous.block().equals(block)
                || previous.deviceId() == null && !previous.pos().equals(pos)
                || previous.deviceId() != null && (!previous.deviceId().equals(id) || previous.shared() != shared)
                || lost && (!previous.pos().equals(pos) || previous.frontFace() != front))) {
            throw new IllegalArgumentException("Binding does not match the existing device");
        }
        var binding = previous == null ? new Device(pos, block, id, front, false, shared)
                : new Device(pos, block, rotated(previous, previous.input(), front), rotated(previous, previous.output(), front),
                        id, front, lost, shared);
        bind(line, node, member, current, previous, binding, budget);
    }

    static void reassign(Line line, int node, int member, RegistrarRegistry.Device next, CompileBudget budget) {
        var current = editable(line);
        var previous = requireRegistered(current, node, member);
        if (previous.lost() || !previous.pos().equals(next.pos()) || !previous.block().equals(next.block())
                || (next.lost() ? previous.frontFace() != next.front() : !previous.deviceId().equals(next.id()))) {
            throw new IllegalArgumentException("Invalid scope transition");
        }
        var binding = new Device(next.pos(), next.block(), rotated(previous, previous.input(), next.front()),
                rotated(previous, previous.output(), next.front()), next.id(), next.front(), next.lost(), next.shared());
        bind(line, node, member, current, previous, binding, budget);
    }

    private static void bind(Line line, int node, int member, DagLineState current, Device previous, Device binding,
                             CompileBudget budget) {
        if (binding.equals(previous)) return;

        var graph = current.graph;
        budget.reserve(2L * graph.nodes().size() + graph.policies().size() + current.members.size()
                + graph.policy(node).members().size());
        var nodes = new ArrayList<>(graph.nodes());
        var devices = new HashMap<>(current.devices);
        var members = new HashMap<>(current.members);
        var policies = new HashMap<>(graph.policies());
        if (member == 0) {
            devices.put(node, binding);
            if (previous == null) nodes.add(node);
        } else {
            if (!devices.containsKey(node)) throw new IllegalArgumentException("Missing array primary");
            var group = new HashMap<>(members.getOrDefault(node, Map.of()));
            group.put(member, binding);
            members.put(node, group);
            var ids = new ArrayList<>(graph.policy(node).members());
            if (previous == null) ids.add(member);
            updateMembers(policies, node, graph.policy(node), ids);
        }
        var compiled = DagGraph.compileCandidate(nodes, graph.edges(), graph.ports(), policies, graph.layout(), line.profile, budget);
        install(line, GraphWorkQueue.prepareState(budget, compiled, devices, members), budget);
    }

    static void remove(Line line, int node, int member) {
        remove(line, node, member, CompileBudget.candidate());
    }

    static void remove(Line line, int node, int member, CompileBudget budget) {
        var current = editable(line);
        requireRegistered(current, node, member);
        var graph = current.graph;
        budget.reserve(3 * GraphWorkQueue.geometry(graph) + graph.policies().size() + graph.layout().size()
                + current.members.size() + graph.policy(node).members().size());
        var nodes = new ArrayList<>(graph.nodes());
        var edges = new ArrayList<>(graph.edges());
        var ports = new ArrayList<>(graph.ports());
        var devices = new HashMap<>(current.devices);
        var members = new HashMap<>(current.members);
        var policies = new HashMap<>(graph.policies());
        var layout = new HashMap<>(graph.layout());
        var ids = new ArrayList<>(graph.policy(node).members());
        if (member != 0 || !ids.isEmpty()) {
            var group = new HashMap<>(members.get(node));
            int removed = member == 0 ? ids.getFirst() : member;
            var remaining = group.remove(removed);
            if (member == 0) devices.put(node, remaining);
            ids.remove(Integer.valueOf(removed));
            if (group.isEmpty()) members.remove(node);
            else members.put(node, group);
            updateMembers(policies, node, graph.policy(node), ids);
        } else {
            nodes.remove(Integer.valueOf(node));
            devices.remove(node);
            ports.removeIf(port -> port.node() == node);
            policies.remove(node);
            layout.remove(node);
            edges.removeIf(edge -> edge.from() == node || edge.to() == node);
            // Unregistering a gate must not allow its controlled transfer to start on its own.
            edges.replaceAll(edge -> edge.relay() != node ? edge : new Edge(edge.id(), edge.from(), edge.to(),
                    edge.allow(), false, DagGraph.NO_RELAY, edge.type(), edge.fromFace(), edge.toFace(),
                    edge.role(), edge.priority(), edge.threshold(), edge.filter()));
        }
        var compiled = DagGraph.compileCandidate(nodes, edges, ports, policies, layout, line.profile, budget);
        install(line, GraphWorkQueue.prepareState(budget, compiled, devices, members), budget);
    }

    static void ports(Line line, int node, RegistrarPorts draft) {
        ports(line, node, draft, CompileBudget.candidate());
    }

    static void ports(Line line, int node, RegistrarPorts draft, CompileBudget budget) {
        var current = editable(line);
        var device = requireRegistered(current, node, 0);
        if (draft.equals(RegistrarPorts.fromGraph(current.ports.getOrDefault(node, List.of())))) return;
        if (device.relay()) throw new IllegalArgumentException("Relay cannot declare media");
        var graph = current.graph;
        budget.reserve(current.incidentEdges(node).size() + 2L * graph.ports().size());
        for (var edge : current.incidentEdges(node)) {
            if ((edge.from() == node && !draft.allows(edge.type(), edge.fromFace(), true))
                    || (edge.to() == node && !draft.allows(edge.type(), edge.toFace(), false))) {
                throw new RegistrarGraphEdits.Rejected("port_in_use");
            }
        }
        var ports = new ArrayList<>(graph.ports());
        ports.removeIf(port -> port.node() == node);
        ports.addAll(draft.project(node));
        var compiled = DagGraph.compileCandidate(graph.nodes(), graph.edges(), ports, graph.policies(), graph.layout(), line.profile, budget);
        install(line, GraphWorkQueue.prepareState(budget, compiled, current.devices, current.members), budget);
    }

    private static Direction rotated(Device device, Direction side, Direction front) {
        return RelativeFace.fromPhysical(device.frontFace(), side).resolve(front);
    }

    private static DagLineState editable(Line line) {
        if (!line.dag.valid() || line.dag.invalidTransit != null) throw new IllegalArgumentException("Invalid graph or transit");
        if (line.dag.dispatching) throw new RegistrarGraphEdits.Rejected("stale");
        return line.dag;
    }

    private static Device requireRegistered(DagLineState dag, int node, int member) {
        var device = dag.device(node, member);
        if (device == null || device.deviceId() == null) throw new IllegalArgumentException("Missing registered binding");
        return device;
    }

    private static void updateMembers(Map<Integer, NodePolicy> policies, int node, NodePolicy previous, List<Integer> ids) {
        var policy = new NodePolicy(previous.handoff(), previous.mode(), ids);
        if (policy.equals(NodePolicy.DEFAULT)) policies.remove(node);
        else policies.put(node, policy);
    }

    private static void install(Line line, DagLineState next, CompileBudget budget) {
        budget.reserve(GraphWorkQueue.publicationUnits(next.graph) + line.dag.transit.size());
        DagGraphCodec.checkBudget(next.graph);
        refreshTransit(line.dag, next);
        budget.checkpoint();
        // A new state refreshes handoffs, backoff and capability scan cursors without pausing the line.
        line.installGraph(next);
    }

    static void refreshTransit(DagLineState current, DagLineState next) {
        next.transit.clear();
        for (var entry : current.transit.entrySet()) {
            int id = entry.getKey();
            var before = entry.getValue();
            if (before.pending.isEmpty() && before.fault == null) continue;
            var original = current.graph.edgeById(id);
            var retained = next.graph.edgeById(id);
            if (!before.pending.isEmpty() && (original == null || !original.equals(retained))) {
                throw new RegistrarGraphEdits.Rejected("held");
            }
            if (retained == null || original == null) continue;
            var after = next.edge(id);
            after.pending = before.pending.copy();
            after.fault = before.fault;
            after.lost = before.lost;
            int node = before.telemetryFaultNode;
            var binding = current.device(node, before.telemetryFaultMember);
            if (binding != null && (node == retained.from() || node == retained.to() || node == retained.relay())) {
                for (int member : next.memberIds(node)) {
                    var candidate = next.device(node, member);
                    if (binding.equals(candidate) || binding.deviceId() != null && Objects.equals(binding.deviceId(), candidate.deviceId())) {
                        after.faultLocation(node, member);
                        break;
                    }
                }
            }
        }
    }
}
