package dev.autoui.logistics;

import dev.autoui.compat.mekanism.ChemicalCapabilities;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.media.FluidIdentity;
import dev.autoui.logistics.media.MediaCapabilityAdapter;
import dev.autoui.logistics.model.Availability;
import dev.autoui.logistics.registry.RelativeFace;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;

/** Builds edits off to the side; a rejected world probe or graph validation never mutates the live line. */
final class DagGraphEditing {
    private DagGraphEditing() {}

    static DagLineState edit(ProbeScope scope, ServerPlayer player, DagLineState current, Request request, ExecutionProfile profile) {
        var nodes = new ArrayList<>(current.graph.nodes());
        var ports = new ArrayList<>(current.graph.ports());
        var edges = new ArrayList<>(current.graph.edges());
        var devices = new HashMap<>(current.devices);
        var policies = new HashMap<>(current.graph.policies());
        var layout = new HashMap<>(current.graph.layout());
        var members = new HashMap<>(current.members);
        int a = request.a(), b = request.b(), acknowledge = -1;
        switch (request.op()) {
            case ADD_NODE -> {
                requireMedia(profile, request.mediaType());
                int id = addDevice(scope, player, nodes, ports, devices, members, request.mediaType());
                if (id < 0) return current;
                DagNodeEditing.refreshMembers(scope, id, devices, members, ports, edges);
            }
            case REMOVE_NODE -> {
                if (devices.remove(a) == null) throw new Refused("invalid");
                policies.remove(a);
                layout.remove(a);
                members.remove(a);
                nodes.remove(Integer.valueOf(a));
                ports.removeIf(port -> port.node() == a);
                edges.removeIf(edge -> edge.from() == a || edge.to() == a);
                // Removing a relay must not silently ungate its edge.
                edges.replaceAll(edge -> edge.relay() == a ? withRule(edge, edge.allow(), false, DagGraph.NO_RELAY) : edge);
            }
            case TOGGLE_HANDOFF, ADD_MEMBER, REMOVE_MEMBER, SET_DISPATCH -> {
                if (!DagNodeEditing.edit(scope, player, current, request, profile, policies, members)) return current;
            }
            case ADD_EDGE -> {
                requireMedia(profile, request.mediaType());
                requireRole(profile, request.role());
                if (a == b && devices.containsKey(a)) throw new Refused("cycle");
                int id = freeId(DagGraph.MAX_EDGES, next -> edges.stream().anyMatch(edge -> edge.id() == next));
                edges.add(checkedEdge(scope, devices, ports, profile, new Edge(id, a, b, List.of(), true, DagGraph.NO_RELAY,
                        request.mediaType(), request.fromFace(), request.toFace(), request.role(), request.priority(),
                        request.threshold()), false));
            }
            case QUICK_CONNECT -> {
                requireMedia(profile, MediaType.ITEM);
                if (nodes.size() != 3 || !edges.isEmpty()) throw new Refused("invalid");
                var ids = nodes.stream().sorted().toList();
                for (int id = 0; id < 2; id++) {
                    int from = ids.get(id), to = ids.get(id + 1);
                    if (!current.graph.ports().isEmpty() && (current.ports.getOrDefault(from, List.of()).stream()
                            .noneMatch(port -> port.type() == MediaType.ITEM) || current.ports.getOrDefault(to, List.of()).stream()
                            .noneMatch(port -> port.type() == MediaType.ITEM))) throw new Refused("invalid");
                    var source = devices.get(from);
                    var target = devices.get(to);
                    var edge = new Edge(id, from, to, List.of(), true, DagGraph.NO_RELAY, MediaType.ITEM,
                            quickFace(current, from, source.output()), quickFace(current, to, target.input()));
                    edges.add(checkedEdge(scope, devices, ports, profile, edge, true));
                }
            }
            default -> {
                var edge = edges.stream().filter(value -> value.id() == a).findFirst().orElseThrow(() -> new Refused("invalid"));
                if (request.op() == Op.CLEAR_FILTER && !edge.filter().isEmpty()) {
                    return editFilter(scope, current, edge, EdgeFilter.Selection.EMPTY, false, profile);
                }
                if (request.op() == Op.REMOVE_EDGE) edges.remove(edge);
                else {
                    var after = request.op() == Op.SET_POLICY ? withPolicy(scope, devices, profile, edge, request)
                            : editEdge(scope, player, devices, edge, request.op(), b);
                    if (after.equals(edge)) return current;
                    if (!after.allow().equals(edge.allow())) requireFilterAccess(scope, current, edge);
                    if (request.op() == Op.TOGGLE_EDGE && after.enabled()) acknowledge = a;
                    edges.set(edges.indexOf(edge), after);
                }
            }
        }
        var next = new DagLineState(new DagGraph(nodes, edges, ports, policies, layout, profile), devices, members);
        if (request.op() == Op.ADD_EDGE || request.op() == Op.QUICK_CONNECT) {
            for (var edge : edges) {
                if (current.graph.edges().contains(edge)) continue;
                DagNodeEditing.requireEdgeMembers(scope, next, profile, edge);
                requireHandoffFace(scope, next, edge, true);
                requireHandoffFace(scope, next, edge, false);
            }
        }
        retainFaults(current, next, acknowledge);
        return next;
    }

    static DagLineState editFilter(ProbeScope scope, DagLineState current, Edge edge, EdgeFilter.Selection selection,
                                   boolean captureHeld, ExecutionProfile profile) {
        requireFilterAccess(scope, current, edge);

        EdgeFilter filter;
        try {
            if (edge.type() == MediaType.CHEMICAL && captureHeld) {
                if (!selection.isEmpty()) throw new Refused("filter_invalid");
                var id = heldChemical(scope.player().getMainHandItem());
                filter = EdgeFilter.create(MediaType.CHEMICAL, new EdgeFilter.Selection(EdgeFilter.Mode.ALLOWLIST,
                        EdgeFilter.ComponentMode.IGNORE_COMPONENTS, List.of(id)), DataComponentPatch.EMPTY, null);
            } else {
                filter = captureHeld ? EdgeFilter.create(edge.type(), selection, heldPatch(scope, edge.type()),
                        scope.level().registryAccess()) : edge.filter().reselect(edge.type(), selection);
            }
        } catch (IllegalArgumentException invalid) {
            throw new Refused("filter_invalid");
        }
        var after = new Edge(edge.id(), edge.from(), edge.to(), List.of(), edge.enabled(), edge.relay(), edge.type(),
                edge.fromFace(), edge.toFace(), edge.role(), edge.priority(), edge.threshold(), filter);
        if (after.equals(edge)) return current;
        var edges = new ArrayList<>(current.graph.edges());
        edges.set(edges.indexOf(edge), after);
        var next = new DagLineState(new DagGraph(current.graph.nodes(), edges, current.graph.ports(), current.graph.policies(),
                current.graph.layout(), profile), current.devices, current.members);
        retainFaults(current, next, -1);
        return next;
    }

    static void requireFilterAccess(ProbeScope scope, DagLineState dag, Edge edge) {
        for (int member : dag.memberIds(edge.from())) requireAccess(scope, dag, dag.device(edge.from(), member).pos());
        for (int member : dag.memberIds(edge.to())) requireAccess(scope, dag, dag.device(edge.to(), member).pos());
        var relay = dag.devices.get(edge.relay());
        if (relay != null) requireAvailable(DagDeviceAccess.relayAvailability(scope, relay));
    }

    private static void requireAccess(ProbeScope scope, DagLineState current, BlockPos pos) {
        requireAvailable(DagDeviceAccess.access(scope, pos, current));
    }

    private static DataComponentPatch heldPatch(ProbeScope scope, MediaType media) {
        var held = scope.player().getMainHandItem();
        if (media == MediaType.ITEM) {
            if (held.isEmpty()) throw new Refused("hold_item");
            return held.getComponentsPatch();
        }
        var sample = MediaCapabilityAdapter.heldFluid(held);
        if (sample.isEmpty()) throw new Refused("hold_fluid");
        return sample.getComponentsPatch();
    }

    private static void retainFaults(DagLineState current, DagLineState next, int acknowledge) {
        for (var edge : next.graph.edges()) {
            var before = current.transit.get(edge.id());
            if (before == null || before.fault == null || edge.id() == acknowledge) continue;
            var retained = next.edge(edge.id());
            retained.fault = before.fault;
            retained.lost = before.lost;
            int node = before.telemetryFaultNode, member = before.telemetryFaultMember;
            if (node == edge.from() || node == edge.to() || node == edge.relay()) {
                var binding = current.device(node, member);
                if (binding != null && binding.equals(next.device(node, member))) retained.faultLocation(node, member);
            }
        }
    }

    static void requireHandoffFace(ProbeScope scope, DagLineState dag, Edge edge, boolean output) {
        int node = output ? edge.from() : edge.to();
        if (!dag.graph.policy(node).handoff()) return;
        var reason = DagHandoffBuffer.edgeFace(scope, dag, dag.devices.get(node), edge, output);
        if (reason != BlockingReason.NONE) throw new Refused(reason == BlockingReason.INACCESSIBLE ? "denied" : "unavailable");
    }

    private static Edge checkedEdge(ProbeScope scope, Map<Integer, Device> devices, List<Port> ports,
                                    ExecutionProfile profile, Edge edge, boolean addDefaultPorts) {
        var from = devices.get(edge.from());
        var to = devices.get(edge.to());
        int radius = scope.anchored() ? 2 * profile.controllerRadius() : profile.directRadius();
        if (from == null || to == null || from.relay() || to.relay() || edge.fromFace() < 0 || edge.toFace() < 0
                || !ControllerAccess.inRange(from.pos(), to.pos(), radius)) {
            throw new Refused("invalid");
        }
        var source = new Port(edge.from(), edge.type(), edge.fromFace());
        var target = new Port(edge.to(), edge.type(), edge.toFace());
        if (!addDefaultPorts && (!ports.contains(source) || !ports.contains(target))) throw new Refused("invalid");
        requireReady(scope, devices, edge);
        if (!ports.contains(source)) ports.add(source);
        if (!ports.contains(target)) ports.add(target);
        return edge;
    }

    private static int quickFace(DagLineState dag, int node, Direction preferred) {
        var device = dag.devices.get(node);
        int face = RelativeFace.fromPhysical(device.frontFace(), preferred).code();
        if (device.deviceId() == null) return face;
        var choices = dag.ports.getOrDefault(node, List.of());
        if (choices.contains(new Port(node, MediaType.ITEM, face))) return face;
        return choices.stream().filter(port -> port.type() == MediaType.ITEM).mapToInt(Port::face).findFirst()
                .orElseThrow(() -> new Refused("invalid"));
    }

    private static int addDevice(ProbeScope scope, ServerPlayer player, List<Integer> nodes, List<Port> ports,
                                 Map<Integer, Device> devices, Map<Integer, Map<Integer, Device>> members, MediaType type) {
        var hit = DagDeviceAccess.pick(player);
        if (hit == null) throw new Refused("unavailable");
        var pos = hit.getBlockPos();
        requireAvailable(DagDeviceAccess.access(scope, pos, devices));
        DagNodeEditing.requireNoMemberAt(scope, pos, members);
        var existing = devices.entrySet().stream().filter(entry -> entry.getValue().pos().equals(pos)).findFirst().orElse(null);
        int id = existing == null ? freeId(DagGraph.MAX_NODES, devices::containsKey) : existing.getKey();
        var block = BuiltInRegistries.BLOCK.getKey(scope.level().getBlockState(pos).getBlock());
        var face = hit.getDirection();
        var previous = existing == null ? null : existing.getValue();
        if (previous != null && previous.deviceId() != null) throw new Refused("denied");
        if (previous != null && !previous.block().equals(block)) throw new Refused("unavailable");

        boolean item = type == MediaType.ITEM;
        boolean furnace = item && scope.level().getBlockEntity(pos) instanceof AbstractFurnaceBlockEntity;
        if (furnace && face != Direction.UP && face != Direction.DOWN) throw new Refused("unavailable");
        boolean hadItem = previous != null && ports.stream().anyMatch(port -> port.node() == id && port.type() == MediaType.ITEM);
        Device device = furnace ? new Device(pos, block, Direction.UP, Direction.DOWN)
                : item ? new Device(pos, block, hadItem ? previous.input() : face, face)
                : previous == null ? new Device(pos, block, face, face)
                : previous;
        if (device.relay()) {
            requireAvailable(DagDeviceAccess.relayAvailability(scope, device));
            if (previous != null) return -1;
        } else {
            requireAvailable(DagDeviceAccess.port(scope, device, type, face, !furnace || face == Direction.DOWN, devices).status());
            var port = new Port(id, type, RelativeFace.fromPhysical(device.frontFace(), face).code());
            if (ports.contains(port)) return -1;
            ports.add(port);
        }
        devices.put(id, device);
        if (previous == null) nodes.add(id);
        return id;
    }

    private static Edge editEdge(ProbeScope scope, ServerPlayer player, Map<Integer, Device> devices, Edge edge, Op op, int value) {
        var allow = edge.allow();
        boolean enabled = edge.enabled();
        int relay = edge.relay();
        if ((op == Op.SET_HELD || op == Op.CLEAR_FILTER) && !edge.filter().isEmpty()) throw new Refused("filter_invalid");
        switch (op) {
            case SET_HELD -> {
                String rule = heldRule(player, edge.type());
                if (!allow.contains(rule)) {
                    allow = new ArrayList<>(allow);
                    allow.add(rule);
                }
            }
            case CLEAR_FILTER -> allow = List.of();
            case TOGGLE_EDGE -> enabled = !enabled;
            case BIND_RELAY -> {
                var device = devices.get(value);
                if (device == null || !device.relay()) throw new Refused("invalid");
                requireAvailable(DagDeviceAccess.relayAvailability(scope, device));
                relay = value;
            }
            case CLEAR_RELAY -> relay = DagGraph.NO_RELAY;
            default -> throw new Refused("invalid");
        }
        return withRule(edge, allow, enabled, relay);
    }

    private static String heldRule(ServerPlayer player, MediaType type) {
        var held = player.getMainHandItem();
        return switch (type) {
            case ITEM -> {
                if (held.isEmpty()) throw new Refused("hold_item");
                yield BuiltInRegistries.ITEM.getKey(held.getItem()).toString();
            }
            case FLUID -> {
                var sample = MediaCapabilityAdapter.heldFluid(held);
                if (sample.isEmpty()) throw new Refused("hold_fluid");
                yield FluidIdentity.id(sample) + "#" + FluidIdentity.componentHash(sample, player.serverLevel().registryAccess());
            }
            case CHEMICAL -> heldChemical(held);
            case ENERGY -> throw new Refused("invalid");
        };
    }

    private static String heldChemical(ItemStack held) {
        var sample = ChemicalCapabilities.heldSampleId(held);
        if (sample == null) throw new Refused("hold_chemical");
        return sample.toString();
    }

    private static Edge withRule(Edge edge, List<String> allow, boolean enabled, int relay) {
        return new Edge(edge.id(), edge.from(), edge.to(), allow, enabled, relay, edge.type(), edge.fromFace(), edge.toFace(),
                edge.role(), edge.priority(), edge.threshold(), edge.filter());
    }

    private static Edge withPolicy(ProbeScope scope, Map<Integer, Device> devices, ExecutionProfile profile, Edge edge,
                                   Request request) {
        requireRole(profile, request.role());
        var after = new Edge(edge.id(), edge.from(), edge.to(), edge.allow(), edge.enabled(), edge.relay(), edge.type(),
                edge.fromFace(), edge.toFace(), request.role(), request.priority(), request.threshold(), edge.filter());
        if (!after.equals(edge) && after.role() == EdgeRole.FEEDBACK) requireReady(scope, devices, after);
        return after;
    }

    static void requireReady(ProbeScope scope, Map<Integer, Device> devices, Edge edge) {
        var ready = LiveLineService.checkEdge(scope, devices, edge);
        if (!ready.runnable()) throw new Refused(ready.diagnostic());
    }

    private static void requireRole(ExecutionProfile profile, EdgeRole role) {
        if (role == EdgeRole.FEEDBACK && !profile.allowFeedbackEdges()) throw new Refused("limit");
    }

    private static int freeId(int max, IntPredicate used) {
        for (int id = 0; id < max; id++) if (!used.test(id)) return id;
        throw new Refused("limit");
    }

    private static void requireMedia(ExecutionProfile profile, MediaType type) {
        if (!profile.allowedMedia().contains(type)) throw new Refused("limit");
    }

    static void requireAvailable(Availability status) {
        if (status != Availability.AVAILABLE) throw new Refused(DagDeviceAccess.diagnostic(status));
    }

    static final class Refused extends RuntimeException {
        Refused(String diagnostic) { super(diagnostic); }
    }
}
