package dev.autoui.logistics;

import dev.autoui.compat.mekanism.ChemicalCapabilities;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.dag.CompileBudget;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.media.FluidIdentity;
import dev.autoui.logistics.media.InventoryFilterSample;
import dev.autoui.logistics.media.MediaCapabilityAdapter;
import dev.autoui.logistics.model.Availability;
import dev.autoui.logistics.registry.RelativeFace;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;

/** Builds edits off to the side; a rejected world probe or graph validation never mutates the live line. */
final class DagGraphEditing {
    private DagGraphEditing() {}

    static DagLineState edit(ProbeScope scope, ServerPlayer player, DagLineState current, Request request, ExecutionProfile profile) {
        return edit(scope, player, current, request, profile, CompileBudget.candidate());
    }

    static DagLineState edit(ProbeScope scope, ServerPlayer player, DagLineState current, Request request, ExecutionProfile profile,
                             CompileBudget budget) {
        // An aimed binding must never interpret a hit from the actor's dimension in the factory's world.
        if ((request.op() == Op.ADD_NODE || request.op() == Op.ADD_MEMBER)
                && (player == null || scope == null || scope.player() != player || player.serverLevel() != scope.level())) {
            throw new Refused("denied");
        }
        budget.reserve(2 * GraphWorkQueue.geometry(current.graph) + current.graph.policies().size()
                + current.graph.layout().size() + current.members.size());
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
                int id = addDevice(scope, player, nodes, ports, devices, members, request.mediaType(), profile.maxNodes());
                if (id < 0) return current;
                DagNodeEditing.refreshMembers(scope, id, devices, members, ports, current.incidentEdges(id));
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
                if (edges.size() >= profile.maxEdges()) throw new Refused("limit");
                int id = freeId(0, edges.size(), next -> current.graph.edgeById(next) != null);
                edges.add(checkedEdge(ports, new Edge(id, a, b, List.of(), true, DagGraph.NO_RELAY,
                        request.mediaType(), request.fromFace(), request.toFace(), request.role(), request.priority(),
                        request.threshold())));
            }
            default -> {
                var edge = current.graph.edgeById(a);
                if (edge == null) throw new Refused("invalid");
                if (request.op() == Op.CLEAR_FILTER && !edge.filter().isEmpty()) {
                    return editFilter(scope, current, edge, EdgeFilter.Selection.EMPTY, false, null, profile, budget);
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
        var graph = DagGraph.compileCandidate(nodes, edges, ports, policies, layout, profile, budget);
        var next = GraphWorkQueue.prepareState(budget, graph, devices, members);
        if (request.op() == Op.ADD_EDGE) requireRoute(scope, next, profile, edges.getLast());
        if (request.op() == Op.SET_HELD || request.op() == Op.CLEAR_FILTER) {
            requireFilterAccess(scope, current, current.graph.edgeById(a));
        }
        budget.reserve(current.transit.size());
        CanvasGraphEdits.retainFaults(current, next, acknowledge);
        return next;
    }

    static DagLineState editFilter(ProbeScope scope, DagLineState current, Edge edge, EdgeFilter.Selection selection,
                                   boolean captureHeld, ExecutionProfile profile) {
        return editFilter(scope, current, edge, selection, captureHeld, null, profile);
    }

    static DagLineState editFilter(ProbeScope scope, DagLineState current, Edge edge, EdgeFilter.Selection selection,
                                   boolean captureHeld, InventoryFilterSample.Source sample, ExecutionProfile profile) {
        return editFilter(scope, current, edge, selection, captureHeld, sample, profile, CompileBudget.candidate());
    }

    static DagLineState editFilter(ProbeScope scope, DagLineState current, Edge edge, EdgeFilter.Selection selection,
                                   boolean captureHeld, InventoryFilterSample.Source sample, ExecutionProfile profile,
                                   CompileBudget budget) {
        budget.checkpoint();
        requireFilterAccess(scope, current, edge);

        EdgeFilter filter;
        try {
            if (edge.type() == MediaType.CHEMICAL && captureHeld) {
                if (!selection.isEmpty()) throw new Refused("filter_invalid");
                var id = heldChemical(scope.player().getMainHandItem());
                filter = EdgeFilter.create(MediaType.CHEMICAL, new EdgeFilter.Selection(EdgeFilter.Mode.ALLOWLIST,
                        EdgeFilter.ComponentMode.IGNORE_COMPONENTS, List.of(id)), DataComponentPatch.EMPTY, null);
            } else if (sample != null) {
                var registries = scope.level().registryAccess();
                var patch = sample.resolve(edge.type(), scope.player().getInventory()::getItem, registries)
                        .orElseThrow(() -> new Refused("filter_sample_changed"));
                filter = EdgeFilter.create(edge.type(), selection, patch, registries);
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
        budget.reserve(2L * current.graph.edges().size());
        var edges = new ArrayList<>(current.graph.edges());
        edges.set(edges.indexOf(edge), after);
        var graph = DagGraph.compileCandidate(current.graph.nodes(), edges, current.graph.ports(), current.graph.policies(),
                current.graph.layout(), profile, budget);
        var next = GraphWorkQueue.prepareState(budget, graph, current.devices, current.members);
        requireFilterAccess(scope, current, edge);
        if (sample != null && sample.resolve(edge.type(), scope.player().getInventory()::getItem,
                scope.level().registryAccess()).isEmpty()) throw new Refused("filter_sample_changed");
        budget.reserve(current.transit.size());
        CanvasGraphEdits.retainFaults(current, next, -1);
        return next;
    }

    static void requireFilterAccess(ProbeScope scope, DagLineState dag, Edge edge) {
        for (int member : dag.memberIds(edge.from())) requireAvailable(DagDeviceAccess.access(scope, dag.device(edge.from(), member), dag));
        for (int member : dag.memberIds(edge.to())) requireAvailable(DagDeviceAccess.access(scope, dag.device(edge.to(), member), dag));
        var relay = dag.devices.get(edge.relay());
        if (relay != null) requireAvailable(DagDeviceAccess.relayAvailability(scope, relay));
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

    private static void requireHandoffFace(ProbeScope scope, DagLineState dag, Edge edge, boolean output) {
        int node = output ? edge.from() : edge.to();
        if (!dag.graph.policy(node).handoff()) return;
        var reason = DagHandoffBuffer.edgeFace(scope, dag, dag.devices.get(node), edge, output);
        if (reason != BlockingReason.NONE) throw new Refused(reason == BlockingReason.INACCESSIBLE ? "denied" : "unavailable");
    }

    static void requireRoute(ProbeScope scope, DagLineState dag, ExecutionProfile profile, Edge edge) {
        var from = dag.devices.get(edge.from());
        var to = dag.devices.get(edge.to());
        int radius = scope.linkRadius();
        if (!ControllerAccess.inRange(from.pos(), to.pos(), radius)) throw new Refused("invalid");
        requireAvailable(DagDeviceAccess.access(scope, from, dag));
        requireAvailable(DagDeviceAccess.access(scope, to, dag));
        var relay = dag.devices.get(edge.relay());
        if (relay != null) requireAvailable(DagDeviceAccess.relayAvailability(scope, relay));
        // Ordinary explicit edges store intent; special buffer routes still have to prove their safety.
        if (requiresReadyPorts(edge)) requireReady(scope, dag.devices, edge);
        DagNodeEditing.requireEdgeMembers(scope, dag, profile, edge);
        requireHandoffFace(scope, dag, edge, true);
        requireHandoffFace(scope, dag, edge, false);
    }

    static boolean requiresReadyPorts(Edge edge) {
        return edge.role() == EdgeRole.FEEDBACK || edge.fromFace() == DagGraph.DEFAULT_FACE;
    }

    private static Edge checkedEdge(List<Port> ports, Edge edge) {
        if (!allows(ports, edge, true) || !allows(ports, edge, false)) throw new Refused("invalid");
        return edge;
    }

    private static boolean allows(List<Port> ports, Edge edge, boolean output) {
        int node = output ? edge.from() : edge.to(), face = output ? edge.fromFace() : edge.toFace();
        return ports.stream().anyMatch(port -> port.node() == node && port.type() == edge.type()
                && port.face() == face && port.allows(output));
    }

    private static int addDevice(ProbeScope scope, ServerPlayer player, List<Integer> nodes, List<Port> ports,
                                 Map<Integer, Device> devices, Map<Integer, Map<Integer, Device>> members, MediaType type,
                                 int maxNodes) {
        var hit = DagDeviceAccess.pick(player);
        if (hit == null) throw new Refused("unavailable");
        var pos = hit.getBlockPos();
        requireAvailable(DagDeviceAccess.access(scope, pos, devices));
        DagNodeEditing.requireNoMemberAt(scope, pos, members);
        var existing = devices.entrySet().stream().filter(entry -> entry.getValue().pos().equals(pos)).findFirst().orElse(null);
        if (existing == null && nodes.size() >= maxNodes) throw new Refused("limit");
        int id = existing == null ? freeId(0, nodes.size(), devices::containsKey) : existing.getKey();
        var block = BuiltInRegistries.BLOCK.getKey(scope.level().getBlockState(pos).getBlock());
        var face = hit.getDirection();
        var previous = existing == null ? null : existing.getValue();
        if (previous != null && previous.deviceId() != null) throw new Refused("denied");
        if (previous != null && !previous.block().equals(block)) throw new Refused("unavailable");

        boolean item = type == MediaType.ITEM;
        boolean hadItem = previous != null && ports.stream().anyMatch(port -> port.node() == id && port.type() == MediaType.ITEM);
        Device device = item ? new Device(pos, block, hadItem ? previous.input() : face, face)
                : previous == null ? new Device(pos, block, face, face)
                : previous;
        if (device.relay()) {
            requireAvailable(DagDeviceAccess.relayAvailability(scope, device));
            if (previous != null) return -1;
        } else {
            requireAvailable(DagDeviceAccess.port(scope, device, type, face, false, devices).status());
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

    static int freeId(int first, int occupied, IntPredicate used) {
        // A hole must occur within occupied + 1 probes, regardless of the largest stable ID.
        int id = first;
        for (int probesLeft = occupied; probesLeft >= 0; probesLeft--) {
            if (!used.test(id)) return id;
            if (id == Integer.MAX_VALUE) break;
            id++;
        }
        throw new Refused("limit");
    }

    private static void requireMedia(ExecutionProfile profile, MediaType type) {
        if (!profile.allowedMedia().contains(type)) throw new Refused("limit");
    }

    static void requireAvailable(Availability status) {
        if (status != Availability.AVAILABLE) {
            throw new Refused(status == Availability.OUT_OF_RANGE ? "denied" : DagDeviceAccess.diagnostic(status));
        }
    }

    static final class Refused extends RuntimeException {
        Refused(String diagnostic) { super(diagnostic); }
    }
}
