package dev.autoui.logistics;

import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Server-owned world bindings and edge observations; no capability handles survive a turn. */
final class DagLineState {
    private static final DagGraph EMPTY_GRAPH = new DagGraph(List.of(), List.of());

    record Device(BlockPos pos, ResourceLocation block, Direction input, Direction output) {
        Device {
            pos = pos.immutable();
            Objects.requireNonNull(input);
            Objects.requireNonNull(output);
            if (block.toString().length() > 256) throw new IllegalArgumentException("Block ID exceeds limit");
        }

        boolean relay() { return block.equals(StockRelay.BLOCK.getId()); }
    }

    static final class Transit {
        final TransferSlots.Cursor slots = new TransferSlots.Cursor();
        int deliveryStart;
        int nextFluidTank;
        ItemStack pending = ItemStack.EMPTY;
        String fault;
        int lost;
        String state = "waiting";
        int moved;
    }

    final DagGraph graph;
    final Map<Integer, Device> devices;
    final List<DagGraph.Edge> ordered;
    final Map<Integer, List<DagGraph.Port>> ports;
    private final int[] fluidFingerprintFaces = new int[DagGraph.MAX_NODES];
    final int[] turnVisits = new int[MediaType.values().length], turnBudget = new int[turnVisits.length];
    final int[] feedbackReceipts = new int[turnVisits.length];
    final int[] bucketCursors = new int[DagGraph.SCHEDULE_BUCKETS];
    final DagDispatch.WorldStep worldStep = new DagDispatch.WorldStep();
    private final long itemOutputs;
    final Map<Integer, Transit> transit = new HashMap<>();
    final Tag invalidGraph;
    final Tag invalidTransit;
    long quietEdges;
    int nextQuietEdge;
    boolean retryQuiet;

    static DagLineState empty() { return new DagLineState(EMPTY_GRAPH, Map.of()); }

    DagLineState(DagGraph graph, Map<Integer, Device> devices) {
        if (graph.nodes().size() != devices.size() || !devices.keySet().containsAll(graph.nodes())) {
            throw new IllegalArgumentException("Missing device binding");
        }
        var positions = new HashSet<BlockPos>();
        for (var device : devices.values()) {
            if (!positions.add(device.pos())) throw new IllegalArgumentException("Duplicate device binding");
        }
        for (var edge : graph.edges()) {
            var from = devices.get(edge.from());
            var to = devices.get(edge.to());
            var relay = devices.get(edge.relay());
            if (from.relay() || to.relay() || relay != null && !relay.relay()) {
                throw new IllegalArgumentException("Wrong device role");
            }
            int max = ExecutionProfile.DEFAULT.directRadius();
            if (!ControllerAccess.inRange(from.pos(), to.pos(), max) || relay != null
                    && (!ControllerAccess.inRange(relay.pos(), from.pos(), max)
                    || !ControllerAccess.inRange(relay.pos(), to.pos(), max))) {
                throw new IllegalArgumentException("Link is out of range");
            }
        }
        this.graph = graph;
        this.devices = Map.copyOf(devices);
        ordered = graph.orderedEdges();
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
            if (edge.type() == MediaType.FLUID && edge.allow().stream().anyMatch(rule -> rule.indexOf('#') >= 0)) {
                fluidFingerprintFaces[edge.from()] |= 1 << edge.fromFace();
            }
        }
        itemOutputs = outputs;
        invalidGraph = invalidTransit = null;
    }

    DagLineState(Tag invalidGraph, Tag invalidTransit) {
        graph = EMPTY_GRAPH;
        devices = Map.of();
        ordered = List.of();
        ports = Map.of();
        itemOutputs = 0;
        this.invalidGraph = invalidGraph.copy();
        this.invalidTransit = invalidTransit == null ? null : invalidTransit.copy();
    }

    boolean valid() { return invalidGraph == null; }
    boolean itemOutput(int node) { return (itemOutputs & (1L << node)) != 0; }
    boolean needsFluidFingerprint(DagGraph.Edge edge) {
        return (fluidFingerprintFaces[edge.from()] & (1 << edge.fromFace())) != 0;
    }

    int lossEdge() {
        for (var edge : ordered) {
            var observation = transit.get(edge.id());
            if (edge.type() != MediaType.ITEM && observation != null && observation.lost > 0) return edge.id();
        }
        return -1;
    }

    boolean hasFault() {
        return !valid() || transit.values().stream().anyMatch(t -> t.fault != null || switch (t.state) {
            case "blocked", "rejected", "unavailable", "denied" -> true;
            default -> false;
        });
    }

    Transit edge(int id) { return transit.computeIfAbsent(id, ignored -> new Transit()); }
    int pendingCount() {
        long held = transit.values().stream().mapToLong(t -> t.pending.getCount()).sum();
        return (int) Math.min(Integer.MAX_VALUE, held);
    }
}
