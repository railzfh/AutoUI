package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.chemical.ChemicalTransfer;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagContention;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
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
        private TransferSlots.TargetCursor mainTarget;
        private TransferSlots.TargetCursor[] extraTargets;
        private ChemicalTransfer.Cursor primaryChemicalPair;
        private Map<Integer, ChemicalTransfer.Cursor> extraChemicalPairs;
        ItemStack pending = ItemStack.EMPTY;
        String fault;
        int lost;
        String state = "waiting";
        int moved;
        boolean partialScan, committedDuringPause;
        long lastAttemptNanos = -1;
        long lastHandoffHint = Long.MIN_VALUE;
        private long runGeneration, profileGeneration;
        int telemetryFaultNode = -1, telemetryFaultMember = -1;

        void faultLocation(int node, int member) {
            telemetryFaultNode = node;
            telemetryFaultMember = member;
        }

        TransferSlots.TargetCursor target(int member) {
            if (member == 0) {
                if (mainTarget == null) mainTarget = new TransferSlots.TargetCursor();
                return mainTarget;
            }
            if (extraTargets == null) extraTargets = new TransferSlots.TargetCursor[MAX_PARALLEL_MEMBERS_PER_NODE];
            if (extraTargets[member] == null) extraTargets[member] = new TransferSlots.TargetCursor();
            return extraTargets[member];
        }

        ChemicalTransfer.Cursor chemicalPair(int sourceMember, int targetMember) {
            if (sourceMember == 0 && targetMember == 0) {
                if (primaryChemicalPair == null) primaryChemicalPair = new ChemicalTransfer.Cursor();
                return primaryChemicalPair;
            }
            if (extraChemicalPairs == null) extraChemicalPairs = new HashMap<>();
            int pair = sourceMember * MAX_PARALLEL_MEMBERS_PER_NODE + targetMember;
            return extraChemicalPairs.computeIfAbsent(pair, ignored -> new ChemicalTransfer.Cursor());
        }
    }

    final DagGraph graph;
    BindingSnapshot<Device> devices;
    BindingSnapshot<Map<Integer, Device>> members;
    private final Set<BlockPos> positions;
    private final Map<UUID, RegistrarGraphEdits.Slot> registeredSlots;
    private final int[][] memberIds;
    private final String[][] memberStatuses;
    private final Map<MemberKey, Set<Integer>> memberFaults = new HashMap<>();
    final List<DagGraph.Edge> ordered;
    final Map<Integer, List<DagGraph.Port>> ports;
    private final Map<Integer, List<DagGraph.Edge>> incidentEdges;
    final int[] turnBudget = new int[MediaType.values().length];
    final int[] bucketCursors = new int[DagGraph.SCHEDULE_BUCKETS];
    final DagContention competition;
    final DagDispatch.WorldStep worldStep = new DagDispatch.WorldStep();
    WorkBudgetGovernor.Work dispatchWork = WorkBudgetGovernor.Work.UNLIMITED;
    DagDispatch.Turn turn;
    DagResume resume;
    private final BitSet itemOutputs = new BitSet();
    private final BitSet sharedSourceEdges = new BitSet();
    final Map<Integer, Transit> transit = new HashMap<>();
    private final EdgeTelemetry[] edgeTelemetry;
    final AdaptiveEdgeBackoff backoff;
    private final int[] edgeMemberFaults;
    private final int[] enabledNext;
    private final List<Relay> relays;
    private final Relay[] edgeRelays;
    private final long[] relayRevisions;
    private final ArrayDeque<NeighborWake> neighborWakes = new ArrayDeque<>();
    private final Map<Output, HandoffPulse> handoffWakes = new HashMap<>();
    private final Transit[] moved = new Transit[ExecutionProfile.DEFAULT.maxEdgeAttempts()];
    private int movedCount;
    private long runGeneration, profileGeneration;
    final Tag invalidGraph;
    final Tag invalidTransit;
    final NavigableSet<Integer> quietSchedule = new TreeSet<>();
    int nextQuietScheduleIndex;
    boolean retryQuiet, dispatching;

    private record MemberKey(int nodeIndex, int member) {}
    private record Output(int nodeIndex, MediaType media, int face) {}
    private record HandoffPulse(long latest, long previous) {}

    private static final class NeighborWake {
        final DagGraph.Edge writer;
        final long tick;
        final List<DagGraph.Edge> incident;
        int cursor;

        NeighborWake(DagGraph.Edge writer, long tick, List<DagGraph.Edge> incident) {
            this.writer = writer;
            this.tick = tick;
            this.incident = incident;
        }
    }

    private static final class Relay {
        final int node;
        String state;
        long revision, changed;

        Relay(int node) { this.node = node; }
    }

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
        var slots = new HashMap<UUID, RegistrarGraphEdits.Slot>();
        for (var entry : devices.entrySet()) {
            if (!uniqueBinding(entry.getValue(), positions, slots, entry.getKey(), 0)) {
                throw new IllegalArgumentException("Invalid or duplicate device binding");
            }
        }
        memberIds = new int[graph.nodes().size()][];
        memberStatuses = new String[memberIds.length][];
        var bindings = new HashMap<Integer, Map<Integer, Device>>();
        int max = ExecutionProfile.MAX_PORTABLE_POSITION_DELTA;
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
                        || !ControllerAccess.inRange(primary.pos(), member.pos(), max)
                        || !uniqueBinding(member, positions, slots, node, id)) {
                    throw new IllegalArgumentException("Invalid or duplicate parallel device binding");
                }
                orderedIds[index++] = id;
            }
            memberIds[graph.nodeIndex(node)] = orderedIds;
            bindings.put(node, Map.copyOf(extras));
        }
        var incident = new HashMap<Integer, List<DagGraph.Edge>>();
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
            incident.computeIfAbsent(edge.from(), ignored -> new ArrayList<>()).add(edge);
            incident.computeIfAbsent(edge.to(), ignored -> new ArrayList<>()).add(edge);
        }
        incident.replaceAll((node, edges) -> List.copyOf(edges));
        this.graph = graph;
        this.devices = new BindingSnapshot<>(devices);
        this.members = new BindingSnapshot<>(bindings);
        this.positions = positions;
        this.registeredSlots = Map.copyOf(slots);
        this.incidentEdges = Map.copyOf(incident);
        ordered = graph.orderedEdges();
        competition = graph.newContention();
        edgeTelemetry = new EdgeTelemetry[ordered.size()];
        Arrays.setAll(edgeTelemetry, ignored -> new EdgeTelemetry());
        backoff = new AdaptiveEdgeBackoff(ordered.size());
        edgeMemberFaults = new int[ordered.size()];
        enabledNext = new int[ordered.size() + 1];
        enabledNext[ordered.size()] = ordered.size();
        for (int i = ordered.size() - 1; i >= 0; i--) enabledNext[i] = ordered.get(i).enabled() ? i : enabledNext[i + 1];
        edgeRelays = new Relay[ordered.size()];
        relayRevisions = new long[ordered.size()];
        var firstOutputEdges = new HashMap<Output, Integer>();
        var gates = new TreeMap<Integer, Relay>();
        for (int index = 0; index < ordered.size(); index++) {
            var edge = ordered.get(index);
            int from = graph.nodeIndex(edge.from());
            if (edge.type() == MediaType.ITEM) itemOutputs.set(from);
            if (!edge.enabled()) continue;
            var first = firstOutputEdges.putIfAbsent(new Output(from, edge.type(), edge.fromFace()), index);
            if (first != null) sharedSourceEdges.set(first);
            if (first != null || bindings.containsKey(edge.to())) sharedSourceEdges.set(index);
            if (edge.relay() != DagGraph.NO_RELAY) {
                edgeRelays[index] = gates.computeIfAbsent(edge.relay(), Relay::new);
            }
        }
        relays = List.copyOf(gates.values());
        var portsByNode = new HashMap<Integer, List<DagGraph.Port>>();
        for (var port : graph.ports()) {
            if (devices.get(port.node()).relay()) throw new IllegalArgumentException("Relay cannot carry a media port");
            portsByNode.computeIfAbsent(port.node(), ignored -> new ArrayList<>()).add(port);
        }
        portsByNode.replaceAll((id, nodePorts) -> List.copyOf(nodePorts));
        ports = Map.copyOf(portsByNode);
        invalidGraph = invalidTransit = null;
    }

    DagLineState(Tag invalidGraph, Tag invalidTransit) {
        graph = EMPTY_GRAPH;
        devices = new BindingSnapshot<>(Map.of());
        members = new BindingSnapshot<>(Map.of());
        positions = Set.of();
        registeredSlots = Map.of();
        incidentEdges = Map.of();
        memberIds = new int[0][];
        memberStatuses = new String[0][];
        ordered = List.of();
        competition = graph.newContention();
        edgeTelemetry = new EdgeTelemetry[0];
        backoff = new AdaptiveEdgeBackoff(0);
        edgeMemberFaults = new int[0];
        enabledNext = new int[1];
        relays = List.of();
        edgeRelays = new Relay[0];
        relayRevisions = new long[0];
        ports = Map.of();
        this.invalidGraph = invalidGraph.copy();
        this.invalidTransit = invalidTransit == null ? null : invalidTransit.copy();
    }

    boolean valid() { return invalidGraph == null; }

    boolean bound(BlockPos pos) { return positions.contains(pos); }

    private static boolean uniqueBinding(Device device, Set<BlockPos> positions,
                                         Map<UUID, RegistrarGraphEdits.Slot> slots, int node, int member) {
        return device != null && (device.lost() || positions.add(device.pos()))
                && (device.deviceId() == null
                || slots.putIfAbsent(device.deviceId(), new RegistrarGraphEdits.Slot(node, member)) == null);
    }

    RegistrarGraphEdits.Slot registeredSlot(UUID id) { return id == null ? null : registeredSlots.get(id); }

    List<DagGraph.Edge> incidentEdges(int node) { return incidentEdges.getOrDefault(node, List.of()); }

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
            devices = devices.with(node, lost);
        } else {
            var group = new HashMap<>(members.get(node));
            group.put(member, lost);
            members = members.with(node, Map.copyOf(group));
        }
    }

    int[] memberIds(int node) {
        int index = graph.nodeIndex(node);
        var ids = index < 0 ? null : memberIds[index];
        return ids == null ? PRIMARY_ONLY : ids;
    }

    String memberStatus(int node, int member) {
        var device = device(node, member);
        if (device == null) return "missing";
        if (device.lost()) return "lost";
        int index = graph.nodeIndex(node);
        var statuses = memberStatuses[index];
        if (statuses != null && statuses[member] != null) return statuses[member];
        return memberFaults.containsKey(new MemberKey(index, member)) ? "fault" : "healthy";
    }

    void observeMember(int node, int member, Availability availability) {
        if (device(node, member) == null) return;
        String status = switch (availability) {
            case AVAILABLE -> null;
            case INACCESSIBLE -> "inaccessible";
            case OUT_OF_RANGE -> "out_of_range";
            case UNLOADED -> "unloaded";
            default -> "missing";
        };
        int index = graph.nodeIndex(node);
        var statuses = memberStatuses[index];
        if (statuses == null) {
            if (status == null) return;
            statuses = memberStatuses[index] = new String[MAX_PARALLEL_MEMBERS_PER_NODE];
        }
        statuses[member] = status;
    }

    /** Success on another face or medium must not hide the edge that encountered a capability fault. */
    void memberFault(int node, int member, int edge, boolean fault) {
        if (device(node, member) == null) return;
        int schedule = graph.scheduleIndex(edge);
        if (schedule < 0) return;
        var key = new MemberKey(graph.nodeIndex(node), member);
        var edges = memberFaults.get(key);
        if (edges == null) {
            if (!fault) return;
            edges = new HashSet<>();
            memberFaults.put(key, edges);
        }
        if (fault) {
            if (edges.add(schedule)) edgeMemberFaults[schedule]++;
        } else if (edges.remove(schedule)) {
            edgeMemberFaults[schedule]--;
            if (edges.isEmpty()) memberFaults.remove(key);
        }
    }

    boolean edgeMemberFault(int index) {
        var relay = edgeRelays[index];
        return edgeMemberFaults[index] != 0 || relay != null && relay.state != null
                && !"ok".equals(relay.state) && !"gated".equals(relay.state);
    }

    void wakeNeighbors(DagGraph.Edge edge, boolean extracted, boolean delivered, long tick) {
        if (extracted) wakeNeighbors(edge, edge.from(), tick);
        if (delivered) wakeNeighbors(edge, edge.to(), tick);
    }

    private void wakeNeighbors(DagGraph.Edge writer, int node, long tick) {
        var incident = incidentEdges(node);
        if (incident.size() > 1) neighborWakes.addLast(new NeighborWake(writer, tick, incident));
    }

    boolean drainNeighborWakes(long tick, java.util.function.BooleanSupplier unit) {
        while (!neighborWakes.isEmpty()) {
            var wake = neighborWakes.getFirst();
            if (wake.tick >= tick) return true;
            if (!unit.getAsBoolean()) return false;
            var edge = wake.incident.get(wake.cursor++);
            if (edge != wake.writer && edge.enabled() && edge.type() == wake.writer.type()) {
                backoff.wakeNext(graph.scheduleIndex(edge.id()), wake.tick);
            }
            if (wake.cursor == wake.incident.size()) neighborWakes.removeFirst();
        }
        return true;
    }

    int relayCount() { return relays.size(); }

    void checkRelay(ProbeScope scope, int index) {
        var gate = relays.get(index);
        var device = devices.get(gate.node);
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
        if (!state.equals(gate.state) || revision != gate.revision) gate.changed++;
        gate.state = state;
        gate.revision = revision;
    }

    void applyWakes(int index, long tick) {
        boolean woken = backoff.applyWake(index, tick);
        var relay = edgeRelays[index];
        if (relay != null && relayRevisions[index] != relay.changed) {
            relayRevisions[index] = relay.changed;
            backoff.wake(index);
            woken = true;
        }
        if (!handoffWakes.isEmpty() && waitingFor(index)) {
            var edge = ordered.get(index);
            var pulse = handoffWakes.get(handoffKey(edge.from(), edge.type()));
            var observation = transit.get(edge.id());
            if (pulse != null && observation != null) {
                long due = pulse.latest() < tick ? pulse.latest() : pulse.previous();
                if (due < tick && due > observation.lastHandoffHint) {
                    observation.lastHandoffHint = due;
                    backoff.wake(index);
                    woken = true;
                }
            }
        }
        if (woken) quietSchedule.remove(index);
    }

    void handoffHint(int node, MediaType type, long tick) {
        handoffWakes.compute(handoffKey(node, type), (key, pulse) -> {
            if (pulse == null) return new HandoffPulse(tick, Long.MIN_VALUE);
            // A same-tick write cannot hide an earlier wake already owed to the next reader.
            if (tick > pulse.latest()) return new HandoffPulse(tick, pulse.latest());
            return tick < pulse.latest() && tick > pulse.previous() ? new HandoffPulse(pulse.latest(), tick) : pulse;
        });
    }

    private Output handoffKey(int node, MediaType type) { return new Output(graph.nodeIndex(node), type, DagGraph.DEFAULT_FACE); }

    int nextEnabled(int start) { return enabledNext[start]; }

    void moved(Transit transit) {
        for (int i = 0; i < movedCount; i++) if (moved[i] == transit) return;
        moved[movedCount++] = transit;
    }

    void clearMoved() {
        while (movedCount > 0) {
            moved[--movedCount].moved = 0;
            moved[movedCount] = null;
        }
    }

    void resetBackoff() {
        turn = null;
        resume = null;
        runGeneration++;
        backoff.clear();
        for (var gate : relays) gate.state = null;
        neighborWakes.clear();
        handoffWakes.clear();
        clearMoved();
        quietSchedule.clear();
        nextQuietScheduleIndex = 0;
        retryQuiet = false;
    }

    void resetProfileObservations() {
        resetBackoff();
        profileGeneration++;
        Arrays.fill(memberStatuses, null);
    }

    int backoffMultiplier(int edgeId) { return backoff.multiplier(graph.scheduleIndex(edgeId)); }

    boolean waitingFor(int scheduleIndex) {
        return backoff.isDeferred(scheduleIndex) || quietSchedule.contains(scheduleIndex);
    }

    boolean sharedSource(int index) { return sharedSourceEdges.get(index); }
    boolean hasSharedSources() { return !sharedSourceEdges.isEmpty(); }

    private static boolean membersInRange(BlockPos from, Map<Integer, Device> extras, int radius) {
        return extras == null || extras.values().stream().allMatch(device -> ControllerAccess.inRange(from, device.pos(), radius));
    }

    boolean itemOutput(int node) {
        int index = graph.nodeIndex(node);
        return index >= 0 && itemOutputs.get(index);
    }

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
                || transit.values().stream().anyMatch(t -> t.fault != null || switch (state(t)) {
            case "blocked", "rejected", "unavailable", "denied" -> true;
            default -> false;
        });
    }

    String state(Transit observation) {
        return observation == null || observation.runGeneration != runGeneration ? "waiting" : observation.state;
    }

    Transit edge(int id) {
        var observation = transit.computeIfAbsent(id, ignored -> new Transit());
        if (observation.profileGeneration != profileGeneration) {
            observation.profileGeneration = profileGeneration;
            observation.mainTarget = null;
            observation.extraTargets = null;
            observation.primaryChemicalPair = null;
            observation.extraChemicalPairs = null;
            observation.dispatch.resetSearch();
            observation.partialScan = false;
            observation.lastHandoffHint = Long.MIN_VALUE;
            if (observation.fault == null) observation.faultLocation(-1, -1);
        }
        if (observation.runGeneration != runGeneration) {
            observation.runGeneration = runGeneration;
            observation.state = "waiting";
            observation.moved = 0;
            observation.committedDuringPause = false;
            observation.dispatch.cancelSuspension();
        }
        return observation;
    }
    EdgeTelemetry edgeTelemetry(int id) { return edgeTelemetry[graph.scheduleIndex(id)]; }
    int pendingCount() {
        long held = transit.values().stream().mapToLong(t -> t.pending.getCount()).sum();
        return (int) Math.min(Integer.MAX_VALUE, held);
    }
}
