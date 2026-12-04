package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.chemical.ChemicalTransfer;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static dev.autoui.logistics.dag.ExecutionProfile.MAX_PARALLEL_MEMBERS_PER_NODE;

/** Server-owned world bindings and edge observations; no capability handles survive a turn. */
final class DagLineState {
    private static final DagGraph EMPTY_GRAPH = new DagGraph(List.of(), List.of());
    private static final int[] PRIMARY_ONLY = {0};

    record Device(BlockPos pos, ResourceLocation block, Direction input, Direction output,
                  UUID deviceId, Direction frontFace, boolean lost, boolean shared) {
        Device(BlockPos pos, ResourceLocation block, Direction input, Direction output) {
            this(pos, block, input, output, null, Direction.NORTH, false, false);
        }

        Device(BlockPos pos, ResourceLocation block, UUID deviceId, Direction frontFace, boolean lost, boolean shared) {
            this(pos, block, frontFace, frontFace, deviceId, frontFace, lost, shared);
        }

        Device {
            if (pos == null || block == null || input == null || output == null || frontFace == null
                    || !frontFace.getAxis().isHorizontal() || deviceId == null && (lost || shared)
                    || block.getNamespace().isEmpty() || block.getPath().isEmpty()) {
                throw new IllegalArgumentException("Invalid device binding");
            }
            pos = pos.immutable();
            if (block.toString().length() > 256) throw new IllegalArgumentException("Block ID exceeds limit");
        }

        boolean relay() { return block.equals(StockRelay.BLOCK.getId()); }
    }

    /** An edge's in-flight stock and observations. Pair cursors belong only to this graph's bindings. */
    static final class Transit {
        final ParallelDispatch dispatch = new ParallelDispatch();
        private final TransferSlots.TargetCursor mainTarget = new TransferSlots.TargetCursor();
        private TransferSlots.TargetCursor[] extraTargets;
        private ChemicalTransfer.Cursor[] chemicalPairs;
        ItemStack pending = ItemStack.EMPTY;
        String fault;
        int lost;
        String state = "waiting";
        int moved;
        boolean partialScan;
        long lastAttemptNanos = -1;
        int telemetryFaultNode = -1, telemetryFaultMember = -1;

        void faultLocation(int node, int member) {
            telemetryFaultNode = node;
            telemetryFaultMember = member;
        }

        TransferSlots.TargetCursor target(int member) {
            if (member == 0) return mainTarget;
            if (extraTargets == null) extraTargets = new TransferSlots.TargetCursor[MAX_PARALLEL_MEMBERS_PER_NODE];
            if (extraTargets[member] == null) extraTargets[member] = new TransferSlots.TargetCursor();
            return extraTargets[member];
        }

        ChemicalTransfer.Cursor chemicalPair(int sourceMember, int targetMember, boolean array) {
            int width = array ? MAX_PARALLEL_MEMBERS_PER_NODE : 1;
            if (chemicalPairs == null) chemicalPairs = new ChemicalTransfer.Cursor[width * width];
            int pair = sourceMember * width + targetMember;
            var cursor = chemicalPairs[pair];
            if (cursor == null) cursor = chemicalPairs[pair] = new ChemicalTransfer.Cursor();
            return cursor;
        }
    }

    final DagGraph graph;
    Map<Integer, Device> devices;
    Map<Integer, Map<Integer, Device>> members;
    private final Set<BlockPos> positions;
    private final int[][] memberIds = new int[DagGraph.MAX_NODES][];
    private final String[][] memberStatuses = new String[DagGraph.MAX_NODES][];
    private final long[][] memberFaults = new long[DagGraph.MAX_NODES][];
    final List<DagGraph.Edge> ordered;
    final Map<Integer, List<DagGraph.Port>> ports;
    final int[] turnVisits = new int[MediaType.values().length], turnBudget = new int[turnVisits.length];
    final int[] feedbackReceipts = new int[turnVisits.length];
    final int[] bucketCursors = new int[DagGraph.SCHEDULE_BUCKETS];
    final DagDispatch.WorldStep worldStep = new DagDispatch.WorldStep();
    private final long itemOutputs;
    final long sharedSourceEdges;
    final Map<Integer, Transit> transit = new HashMap<>();
    private final EdgeTelemetry[] edgeTelemetry;
    final AdaptiveEdgeBackoff backoff;
    private final long[] fromNeighbors, toNeighbors;
    private final int[] relayNodes, edgeMemberFaults;
    private final long[] relayEdges, relayRevisions;
    private final String[] relayStates;
    private long unavailableRelays;
    final Tag invalidGraph;
    final Tag invalidTransit;
    long quietScheduleMask;
    int nextQuietScheduleIndex;
    boolean retryQuiet;

    static DagLineState empty() { return new DagLineState(EMPTY_GRAPH, Map.of()); }

    DagLineState(DagGraph graph, Map<Integer, Device> devices) {
        this(graph, devices, Map.of());
    }

    DagLineState(DagGraph graph, Map<Integer, Device> devices, Map<Integer, Map<Integer, Device>> members) {
        if (graph.nodes().size() != devices.size() || !devices.keySet().containsAll(graph.nodes())) {
            throw new IllegalArgumentException("Missing device binding");
        }
        if (members == null || members.size() > devices.size() || !devices.keySet().containsAll(members.keySet())) {
            throw new IllegalArgumentException("Invalid parallel bindings");
        }
        var positions = new HashSet<BlockPos>();
        var identities = new HashSet<UUID>();
        for (var device : devices.values()) {
            if (!uniqueBinding(device, positions, identities)) throw new IllegalArgumentException("Invalid or duplicate device binding");
        }
        var bindings = new HashMap<Integer, Map<Integer, Device>>();
        int max = ExecutionProfile.DEFAULT.directRadius();
        for (int node : graph.nodes()) {
            var primary = devices.get(node);
            var policy = graph.policy(node);
            var extras = members.getOrDefault(node, Map.of());
            var ids = policy.members();
            if (extras == null || extras.size() != ids.size() || !extras.keySet().containsAll(ids)
                    || primary.relay() && (policy.handoff() || !ids.isEmpty())) {
                throw new IllegalArgumentException("Invalid parallel bindings");
            }
            if (ids.isEmpty()) continue;
            var orderedIds = new int[ids.size() + 1];
            int index = 1;
            for (int id : ids) {
                var member = extras.get(id);
                if (member == null || !primary.block().equals(member.block())
                        || !ControllerAccess.inRange(primary.pos(), member.pos(), max) || !uniqueBinding(member, positions, identities)) {
                    throw new IllegalArgumentException("Invalid or duplicate parallel device binding");
                }
                orderedIds[index++] = id;
            }
            memberIds[node] = orderedIds;
            bindings.put(node, Map.copyOf(extras));
        }
        for (var edge : graph.edges()) {
            var from = devices.get(edge.from());
            var to = devices.get(edge.to());
            var relay = devices.get(edge.relay());
            if (from.relay() || to.relay() || relay != null && !relay.relay()) {
                throw new IllegalArgumentException("Wrong device role");
            }
            if (edge.fromFace() == DagGraph.DEFAULT_FACE
                    && (registered(from, bindings.get(edge.from())) || registered(to, bindings.get(edge.to())))) {
                throw new IllegalArgumentException("Registered endpoints require explicit port directions");
            }
            if (!ControllerAccess.inRange(from.pos(), to.pos(), max) || relay != null
                    && (!ControllerAccess.inRange(relay.pos(), from.pos(), max)
                    || !ControllerAccess.inRange(relay.pos(), to.pos(), max)
                    || !membersInRange(relay.pos(), bindings.get(edge.from()), max)
                    || !membersInRange(relay.pos(), bindings.get(edge.to()), max))) {
                throw new IllegalArgumentException("Link is out of range");
            }
        }
        this.graph = graph;
        this.devices = Map.copyOf(devices);
        this.members = Map.copyOf(bindings);
        this.positions = positions;
        ordered = graph.orderedEdges();
        int slots = graph.edgeIdSlots();
        edgeTelemetry = new EdgeTelemetry[slots];
        for (var edge : ordered) edgeTelemetry[edge.id()] = new EdgeTelemetry();
        backoff = new AdaptiveEdgeBackoff(slots);
        edgeMemberFaults = new int[slots];
        fromNeighbors = new long[slots];
        toNeighbors = new long[slots];
        long[] endpoints = new long[DagGraph.MAX_NODES * turnVisits.length], gates = new long[DagGraph.MAX_NODES];
        long[] sourcePorts = new long[endpoints.length * (DagGraph.FACE_COUNT + 1)];
        long sharedSources = 0;
        int relayMask = 0;
        for (var edge : ordered) {
            if (!edge.enabled()) continue;
            long bit = 1L << edge.id();
            int output = endpointIndex(edge, edge.from()) * (DagGraph.FACE_COUNT + 1) + edge.fromFace() + 1;
            if (sourcePorts[output] != 0) sharedSources |= sourcePorts[output] | bit;
            sourcePorts[output] |= bit;
            if (bindings.containsKey(edge.to())) sharedSources |= bit;
            endpoints[endpointIndex(edge, edge.from())] |= bit;
            endpoints[endpointIndex(edge, edge.to())] |= bit;
            if (edge.relay() != DagGraph.NO_RELAY) {
                gates[edge.relay()] |= bit;
                relayMask |= 1 << edge.relay();
            }
        }
        sharedSourceEdges = sharedSources;
        for (var edge : ordered) {
            long others = ~(1L << edge.id());
            fromNeighbors[edge.id()] = endpoints[endpointIndex(edge, edge.from())] & others;
            toNeighbors[edge.id()] = endpoints[endpointIndex(edge, edge.to())] & others;
        }
        relayNodes = new int[Integer.bitCount(relayMask)];
        relayEdges = new long[relayNodes.length];
        relayRevisions = new long[relayNodes.length];
        relayStates = new String[relayNodes.length];
        for (int i = 0, rest = relayMask; rest != 0; i++, rest &= rest - 1) {
            relayNodes[i] = Integer.numberOfTrailingZeros(rest);
            relayEdges[i] = gates[relayNodes[i]];
        }
        var portsByNode = new HashMap<Integer, List<DagGraph.Port>>();
        for (var port : graph.ports()) {
            if (devices.get(port.node()).relay()) throw new IllegalArgumentException("Relay cannot carry a media port");
            portsByNode.computeIfAbsent(port.node(), ignored -> new ArrayList<>()).add(port);
        }
        portsByNode.replaceAll((id, nodePorts) -> List.copyOf(nodePorts));
        ports = Map.copyOf(portsByNode);
        long outputs = 0;
        for (var edge : ordered) {
            if (edge.type() == MediaType.ITEM) outputs |= 1L << edge.from();
        }
        itemOutputs = outputs;
        invalidGraph = invalidTransit = null;
    }

    DagLineState(Tag invalidGraph, Tag invalidTransit) {
        graph = EMPTY_GRAPH;
        devices = Map.of();
        members = Map.of();
        positions = Set.of();
        ordered = List.of();
        edgeTelemetry = new EdgeTelemetry[0];
        backoff = new AdaptiveEdgeBackoff(0);
        fromNeighbors = toNeighbors = relayEdges = relayRevisions = new long[0];
        relayNodes = edgeMemberFaults = new int[0];
        relayStates = new String[0];
        ports = Map.of();
        itemOutputs = sharedSourceEdges = 0;
        this.invalidGraph = invalidGraph.copy();
        this.invalidTransit = invalidTransit == null ? null : invalidTransit.copy();
    }

    boolean valid() { return invalidGraph == null; }

    boolean bound(BlockPos pos) { return positions.contains(pos); }

    private static boolean uniqueBinding(Device device, Set<BlockPos> positions, Set<UUID> identities) {
        return device != null && (device.lost() || positions.add(device.pos()))
                && (device.deviceId() == null || identities.add(device.deviceId()));
    }

    private static boolean registered(Device primary, Map<Integer, Device> members) {
        return primary.deviceId() != null || members != null && members.values().stream().anyMatch(member -> member.deviceId() != null);
    }

    Device device(int node, int member) {
        if (member == 0) return devices.get(node);
        var extra = members.get(node);
        return extra == null ? null : extra.get(member);
    }

    // Loss changes only the binding snapshot, even when this state owns an active transfer.
    void markLost(int node, int member) {
        var before = device(node, member);
        positions.remove(before.pos());
        var lost = new Device(before.pos(), before.block(), before.input(), before.output(),
                before.deviceId(), before.frontFace(), true, before.shared());
        if (member == 0) {
            var next = new HashMap<>(devices);
            next.put(node, lost);
            devices = Map.copyOf(next);
        } else {
            var next = new HashMap<>(members);
            var group = new HashMap<>(members.get(node));
            group.put(member, lost);
            next.put(node, Map.copyOf(group));
            members = Map.copyOf(next);
        }
    }

    int[] memberIds(int node) {
        var ids = memberIds[node];
        return ids == null ? PRIMARY_ONLY : ids;
    }

    String memberStatus(int node, int member) {
        var device = device(node, member);
        if (device == null) return "missing";
        if (device.lost()) return "lost";
        var statuses = memberStatuses[node];
        if (statuses != null && statuses[member] != null) return statuses[member];
        var faults = memberFaults[node];
        return faults != null && faults[member] != 0 ? "fault" : "healthy";
    }

    void observeMember(int node, int member, Availability availability) {
        if (device(node, member) == null) return;
        String status = switch (availability) {
            case AVAILABLE -> null;
            case INACCESSIBLE -> "inaccessible";
            case UNLOADED -> "unloaded";
            default -> "missing";
        };
        var statuses = memberStatuses[node];
        if (statuses == null) {
            if (status == null) return;
            statuses = memberStatuses[node] = new String[MAX_PARALLEL_MEMBERS_PER_NODE];
        }
        statuses[member] = status;
    }

    /** Success on another face or medium must not hide the edge that encountered a capability fault. */
    void memberFault(int node, int member, int edge, boolean fault) {
        if (device(node, member) == null) return;
        var edges = memberFaults[node];
        if (edges == null) {
            if (!fault) return;
            edges = memberFaults[node] = new long[MAX_PARALLEL_MEMBERS_PER_NODE];
        }
        long bit = 1L << edge;
        if (((edges[member] & bit) != 0) == fault) return;
        if (fault) {
            edges[member] |= bit;
        } else {
            edges[member] &= ~bit;
        }
        if (edge >= 0 && edge < edgeMemberFaults.length) edgeMemberFaults[edge] += fault ? 1 : -1;
    }

    boolean edgeMemberFault(int edge) { return edgeMemberFaults[edge] != 0 || (unavailableRelays & (1L << edge)) != 0; }

    private static int endpointIndex(DagGraph.Edge edge, int node) {
        return edge.type().ordinal() * DagGraph.MAX_NODES + node;
    }

    void wakeNeighbors(int edge, boolean extracted, boolean delivered, long tick) {
        long neighbors = (extracted ? fromNeighbors[edge] : 0) | (delivered ? toNeighbors[edge] : 0);
        if (neighbors != 0) backoff.wakeNext(neighbors, tick);
    }

    long relayChanges(ProbeScope scope) {
        long woken = 0;
        unavailableRelays = 0;
        for (int i = 0; i < relayNodes.length; i++) {
            var device = devices.get(relayNodes[i]);
            String state;
            long revision = 0;
            try {
                state = DagDeviceAccess.relayState(scope, device);
                if (("ok".equals(state) || "gated".equals(state))
                        && scope.level().getBlockEntity(device.pos()) instanceof StockRelay.Entity relay) {
                    revision = relay.visibleRevision(scope);
                }
            } catch (RuntimeException unusableRelay) {
                state = "unavailable";
            }
            if (!"ok".equals(state) && !"gated".equals(state)) unavailableRelays |= relayEdges[i];
            if (!state.equals(relayStates[i]) || revision != relayRevisions[i]) woken |= relayEdges[i];
            relayStates[i] = state;
            relayRevisions[i] = revision;
        }
        backoff.wake(woken);
        return woken;
    }

    void resetBackoff() {
        backoff.clear();
        Arrays.fill(relayStates, null);
        unavailableRelays = 0;
        quietScheduleMask = 0;
        nextQuietScheduleIndex = 0;
        retryQuiet = false;
    }

    int backoffMultiplier(int edgeId) { return backoff.multiplier(edgeId); }

    long waitingEdgeIds() {
        return backoff.deferred() | graph.edgeIdsForScheduleMask(quietScheduleMask);
    }

    private static boolean membersInRange(BlockPos from, Map<Integer, Device> extras, int radius) {
        return extras == null || extras.values().stream().allMatch(device -> ControllerAccess.inRange(from, device.pos(), radius));
    }

    boolean itemOutput(int node) { return (itemOutputs & (1L << node)) != 0; }

    int lossEdge() {
        for (var edge : ordered) {
            var observation = transit.get(edge.id());
            if (edge.type() != MediaType.ITEM && observation != null && observation.lost > 0) return edge.id();
        }
        return -1;
    }

    boolean hasFault() {
        return !valid() || devices.values().stream().anyMatch(Device::lost)
                || members.values().stream().anyMatch(group -> group.values().stream().anyMatch(Device::lost))
                || transit.values().stream().anyMatch(t -> t.fault != null || switch (t.state) {
            case "blocked", "rejected", "unavailable", "denied" -> true;
            default -> false;
        });
    }

    Transit edge(int id) { return transit.computeIfAbsent(id, ignored -> new Transit()); }
    EdgeTelemetry edgeTelemetry(int id) { return edgeTelemetry[id]; }
    int pendingCount() {
        long held = transit.values().stream().mapToLong(t -> t.pending.getCount()).sum();
        return (int) Math.min(Integer.MAX_VALUE, held);
    }
}
