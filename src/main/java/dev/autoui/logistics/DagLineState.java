package dev.autoui.logistics;

import dev.autoui.logistics.dag.DagGraph;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;

import java.util.Comparator;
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
        final TransferSlots.Cursor delivery = new TransferSlots.Cursor();
        ItemStack pending = ItemStack.EMPTY;
        String fault;
        int lost;
        String state = "waiting";
        int moved;
    }

    final DagGraph graph;
    final Map<Integer, Device> devices;
    final List<DagGraph.Edge> ordered;
    final Map<Integer, Transit> transit = new HashMap<>();
    final Tag invalidGraph;
    final Tag invalidTransit;
    int nextEdge;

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
            if (!LiveLineService.inRange(from.pos(), to.pos()) || relay != null
                    && (!LiveLineService.inRange(relay.pos(), from.pos()) || !LiveLineService.inRange(relay.pos(), to.pos()))) {
                throw new IllegalArgumentException("Link is out of range");
            }
            for (var item : edge.allow()) {
                var id = ResourceLocation.tryParse(item);
                if (id == null || id.getNamespace().isEmpty() || id.getPath().isEmpty() || !id.toString().equals(item)) {
                    throw new IllegalArgumentException("Invalid exact item rule");
                }
            }
        }
        this.graph = graph;
        this.devices = Map.copyOf(devices);
        var order = graph.order();
        ordered = graph.edges().stream().sorted(Comparator.comparingInt((DagGraph.Edge e) -> order.indexOf(e.from()))
                .thenComparingInt(DagGraph.Edge::id)).toList();
        invalidGraph = invalidTransit = null;
    }

    DagLineState(Tag invalidGraph, Tag invalidTransit) {
        graph = EMPTY_GRAPH;
        devices = Map.of();
        ordered = List.of();
        this.invalidGraph = invalidGraph.copy();
        this.invalidTransit = invalidTransit == null ? null : invalidTransit.copy();
    }

    boolean valid() { return invalidGraph == null; }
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
