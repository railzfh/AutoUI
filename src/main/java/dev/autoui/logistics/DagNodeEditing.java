package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagGraphEditing.Refused;
import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.registry.RelativeFace;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.energy.IEnergyStorage;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

final class DagNodeEditing {
    private DagNodeEditing() {}

    static boolean edit(ProbeScope scope, ServerPlayer player, DagLineState current, Request request, ExecutionProfile profile,
                        Map<Integer, NodePolicy> policies, Map<Integer, Map<Integer, Device>> members) {
        int node = request.a();
        var master = current.devices.get(node);
        if (master == null || master.relay()) throw new Refused("invalid");
        var policy = current.graph.policy(node);
        var mode = policy.mode();
        var ids = new ArrayList<>(policy.members());
        boolean handoff = policy.handoff();
        switch (request.op()) {
            case TOGGLE_HANDOFF -> {
                if (!handoff) {
                    if (!profile.allowCrossCanvasHandoff() || profile.maxHandoffPeersPerBuffer() == 0) throw new Refused("limit");
                    var reason = DagHandoffBuffer.eligibility(scope, current, node);
                    if (reason != BlockingReason.NONE) {
                        throw new Refused(reason == BlockingReason.INACCESSIBLE ? "denied" : "unavailable");
                    }
                }
                handoff = !handoff;
            }
            case ADD_MEMBER -> {
                if (master.deviceId() != null) throw new Refused("denied");
                if (ids.size() + 1 >= profile.maxParallelMembersPerNode()) throw new Refused("limit");
                var hit = DagDeviceAccess.pick(player);
                if (hit == null) throw new Refused("unavailable");
                var pos = hit.getBlockPos();
                DagGraphEditing.requireAvailable(DagDeviceAccess.access(scope, pos, current.devices));
                if (current.devices.values().stream().anyMatch(device -> pos.equals(device.pos()))) throw new Refused("invalid");
                requireNoMemberAt(scope, pos, members);
                DagGraphEditing.requireAvailable(DagDeviceAccess.access(scope, master.pos(), current.devices));
                var device = sameBinding(master, pos);
                requireDistance(scope, profile, master.pos(), device.pos());
                requireFaces(scope, node, device, current.devices, current.ports.getOrDefault(node, List.of()), current.graph.edges());
                for (var edge : current.graph.edges()) {
                    if (edge.from() == node || edge.to() == node) {
                        requireEdgeDistance(scope, profile, current.devices, device, edge, edge.from() == node);
                    }
                }
                int id = 1;
                while (ids.contains(id)) id++;
                var bindings = new HashMap<>(members.getOrDefault(node, Map.of()));
                bindings.put(id, device);
                members.put(node, bindings);
                ids.add(id);
            }
            case REMOVE_MEMBER -> {
                if (!ids.remove(Integer.valueOf(request.b()))) throw new Refused("invalid");
                var bindings = new HashMap<>(members.get(node));
                bindings.remove(request.b());
                if (bindings.isEmpty()) members.remove(node);
                else members.put(node, bindings);
            }
            case SET_DISPATCH -> {
                mode = ParallelDispatchMode.values()[request.b()];
                if (mode != ParallelDispatchMode.ROUND_ROBIN && profile.maxParallelMembersPerNode() == 1) throw new Refused("limit");
            }
            default -> throw new Refused("invalid");
        }
        var next = new NodePolicy(handoff, mode, ids);
        if (next.equals(policy)) return false;
        if (next.equals(NodePolicy.DEFAULT)) policies.remove(node);
        else policies.put(node, next);
        return true;
    }

    static void requireNoMemberAt(ProbeScope scope, BlockPos pos, Map<Integer, Map<Integer, Device>> members) {
        if (memberAt(pos, members) || memberAt(UniversalDeviceAdapter.connectedChestPartner(scope.level(), pos), members)) {
            throw new Refused("invalid");
        }
    }

    private static boolean memberAt(BlockPos pos, Map<Integer, Map<Integer, Device>> members) {
        return pos != null && members.values().stream().anyMatch(group -> group.values().stream().anyMatch(device -> pos.equals(device.pos())));
    }

    static void refreshMembers(ProbeScope scope, int node, Map<Integer, Device> devices,
                               Map<Integer, Map<Integer, Device>> members, List<Port> ports, List<Edge> edges) {
        var group = members.get(node);
        if (group == null) return;
        var nodePorts = ports.stream().filter(port -> port.node() == node).toList();
        var refreshed = new HashMap<Integer, Device>();
        for (var entry : group.entrySet()) {
            var binding = entry.getValue();
            var device = binding.deviceId() == null ? sameBinding(devices.get(node), binding.pos()) : binding;
            requireFaces(scope, node, device, devices, nodePorts, edges);
            if (memberAt(UniversalDeviceAdapter.connectedChestPartner(scope.level(), device.pos()), members)) {
                throw new Refused("invalid");
            }
            refreshed.put(entry.getKey(), device);
        }
        members.put(node, refreshed);
    }

    static void requireEdgeMembers(ProbeScope scope, DagLineState dag, ExecutionProfile profile, Edge edge) {
        for (boolean output : new boolean[] {true, false}) {
            int node = output ? edge.from() : edge.to();
            for (var member : dag.members.getOrDefault(node, Map.of()).values()) {
                requireEdgeDistance(scope, profile, dag.devices, member, edge, output);
                DagGraphEditing.requireAvailable(DagDeviceAccess.access(scope, member, dag));
                if (DagGraphEditing.requiresReadyPorts(edge)) {
                    requirePort(scope, member, edge.type(), DagDeviceAccess.side(member, edge, output), output, true, dag.devices);
                }
            }
        }
    }

    static void requireRegisteredPlacement(ProbeScope scope, DagLineState dag, ExecutionProfile profile,
                                           RegistrarGraphEdits.Slot slot) {
        int node = slot.node();
        var binding = dag.device(node, slot.member());
        if (binding.lost()) return;
        // The registrar has staged the binding but has not published its identity yet.
        DagGraphEditing.requireAvailable(DagDeviceAccess.access(scope, binding.pos(), dag));
        if (!binding.block().equals(UniversalDeviceAdapter.blockId(scope.level(), binding.pos()))) throw new Refused("unavailable");
        var primary = dag.devices.get(node);
        for (int member : dag.memberIds(node)) {
            if (slot.member() == 0 || member == slot.member()) requireDistance(scope, profile, primary.pos(), dag.device(node, member).pos());
        }
        for (var edge : dag.graph.edges()) {
            if (edge.from() != node && edge.to() != node) continue;
            boolean output = edge.from() == node;
            requireEdgeDistance(scope, profile, dag.devices, binding, edge, output);
            if (!DagGraphEditing.requiresReadyPorts(edge) && !dag.graph.policy(node).handoff()) continue;
            var port = DagDeviceAccess.inspectPlacement(scope, dag, binding, edge, output);
            DagGraphEditing.requireAvailable(port.status());
            if (dag.graph.policy(node).handoff() && port.cooking() != null) throw new Refused("unavailable");
            if (port.handler() instanceof IEnergyStorage energy && !(output ? energy.canExtract() : energy.canReceive())) {
                throw new Refused("unavailable");
            }
        }
    }

    static void requireRestoredBindings(ProbeScope scope, DagLineState dag, ExecutionProfile profile, int node) {
        var primary = dag.devices.get(node);
        if (primary.relay()) {
            DagGraphEditing.requireAvailable(DagDeviceAccess.relayAvailability(scope, primary));
            return;
        }
        var ports = dag.ports.getOrDefault(node, List.of());
        for (int member : dag.memberIds(node)) {
            var device = dag.device(node, member);
            DagGraphEditing.requireAvailable(DagDeviceAccess.access(scope, device, dag));
            if (member != 0) requireDistance(scope, profile, primary.pos(), device.pos());
            if (device.deviceId() == null) requireFaces(scope, node, device, dag.devices, ports, dag.graph.edges());
        }
    }

    private static void requireFaces(ProbeScope scope, int node, Device device, Map<Integer, Device> devices,
                                     List<Port> ports, List<Edge> edges) {
        DagGraphEditing.requireAvailable(DagDeviceAccess.access(scope, device.pos(), devices));
        var level = scope.level();
        if (!device.block().equals(BuiltInRegistries.BLOCK.getKey(level.getBlockState(device.pos()).getBlock()))) {
            throw new Refused("unavailable");
        }
        var used = new HashSet<Port>();
        for (var edge : edges) {
            if (edge.from() != node && edge.to() != node) continue;
            boolean output = edge.from() == node;
            var face = DagDeviceAccess.side(device, edge, output);
            requirePort(scope, device, edge.type(), face, output, true, devices);
            used.add(new Port(node, edge.type(), RelativeFace.fromPhysical(device.frontFace(), face).code()));
        }
        for (var port : ports) {
            if (used.contains(new Port(node, port.type(), port.face()))) continue;
            var face = DagDeviceAccess.face(device, port.face());
            boolean directed = port.mode() != Port.BOTH;
            requirePort(scope, device, port.type(), face, port.mode() == Port.OUTPUT, directed, devices);
        }
        if (ports.isEmpty() && used.isEmpty()) throw new Refused("unavailable");
    }

    private static void requirePort(ProbeScope scope, Device device, MediaType type, Direction face, boolean output,
                                    boolean directed, Map<Integer, Device> devices) {
        var port = DagDeviceAccess.port(scope, device, type, face, output, devices);
        DagGraphEditing.requireAvailable(port.status());
        if (port.handler() instanceof IEnergyStorage energy && !(directed ? output ? energy.canExtract() : energy.canReceive()
                : energy.canExtract() || energy.canReceive())) throw new Refused("unavailable");
    }

    private static void requireEdgeDistance(ProbeScope scope, ExecutionProfile profile, Map<Integer, Device> devices,
                                            Device device, Edge edge, boolean output) {
        var opposite = devices.get(output ? edge.to() : edge.from());
        requireDistance(scope, profile, device.pos(), opposite.pos());
        var relay = devices.get(edge.relay());
        if (relay != null) requireDistance(scope, profile, device.pos(), relay.pos());
    }

    private static void requireDistance(ProbeScope scope, ExecutionProfile profile, BlockPos left, BlockPos right) {
        int radius = scope.anchored() ? 2 * profile.controllerRadius() : profile.directRadius();
        if (!ControllerAccess.inRange(left, right, radius)) throw new Refused("invalid");
    }

    private static Device sameBinding(Device master, BlockPos other) {
        return new Device(other, master.block(), master.input(), master.output(), null, master.frontFace(), false, false);
    }
}
