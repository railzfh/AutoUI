package dev.autoui.logistics;

import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraphCodec;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;

import java.util.HashMap;
import java.util.Map;

/** Keeps logical graph data, physical bindings and recoverable stacks in separate fields. */
final class DagLineStore {
    private static final String GRAPH = "dag", TRANSIT = "dag_transit";

    private DagLineStore() {}

    static DagLineState read(CompoundTag line, HolderLookup.Provider registries) {
        Tag graph = line.get(GRAPH), transit = line.get(TRANSIT);
        if (graph == null) graph = new CompoundTag();
        Map<Integer, DagLineState.Transit> buffers;
        try {
            buffers = readTransit(transit, registries);
        } catch (IllegalArgumentException invalid) {
            // An ambiguous or unparseable buffer must remain quarantined, never copied into gameplay.
            return new DagLineState(graph, transit);
        }
        DagLineState state;
        try {
            state = readGraph(graph);
        } catch (IllegalArgumentException invalid) {
            state = new DagLineState(graph, null);
        }
        if (state.valid()) {
            var edges = new DagGraph.Edge[DagGraph.MAX_EDGES];
            for (var edge : state.ordered) edges[edge.id()] = edge;
            for (var entry : buffers.entrySet()) {
                var edge = edges[entry.getKey()];
                var observation = entry.getValue();
                if (edge == null || edge.type() != MediaType.ITEM
                        && (!observation.pending.isEmpty() || !"lost".equals(observation.fault))) {
                    return new DagLineState(graph, transit);
                }
            }
        }
        state.transit.putAll(buffers);
        return state;
    }

    private static DagLineState readGraph(Tag raw) {
        if (!(raw instanceof CompoundTag tag) || !tag.contains("logical", Tag.TAG_BYTE_ARRAY)) {
            throw new IllegalArgumentException("Missing logical graph");
        }
        var graph = DagGraphCodec.decode(tag.getByteArray("logical"));
        var devices = new HashMap<Integer, DagLineState.Device>();
        for (var element : compounds(tag.get("devices"), DagGraph.MAX_NODES)) {
            var entry = (CompoundTag) element;
            int id = id(entry, DagGraph.MAX_NODES);
            var block = ResourceLocation.tryParse(entry.getString("block"));
            var input = Direction.byName(entry.getString("in"));
            var output = Direction.byName(entry.getString("out"));
            if (!entry.contains("pos", Tag.TAG_LONG) || block == null || block.getPath().isEmpty()
                    || input == null || output == null || devices.containsKey(id)) {
                throw new IllegalArgumentException("Invalid device binding");
            }
            devices.put(id, new DagLineState.Device(BlockPos.of(entry.getLong("pos")), block, input, output));
        }
        return new DagLineState(graph, devices);
    }

    private static Map<Integer, DagLineState.Transit> readTransit(Tag raw, HolderLookup.Provider registries) {
        var buffers = new HashMap<Integer, DagLineState.Transit>();
        if (raw == null) return buffers;
        for (var element : compounds(raw, DagGraph.MAX_EDGES)) {
            var entry = (CompoundTag) element;
            int id = id(entry, DagGraph.MAX_EDGES);
            var state = new DagLineState.Transit();
            if (entry.contains("pending")) {
                state.pending = ItemStack.parseOptional(registries, entry.getCompound("pending"));
                if (state.pending.isEmpty()) throw new IllegalArgumentException("Invalid recovery stack");
            }
            if (entry.contains("fault")) {
                state.fault = entry.getString("fault");
                state.lost = entry.getInt("lost");
                if (!("lost".equals(state.fault) && state.lost > 0 || "rejected".equals(state.fault) && state.lost == 0)) {
                    throw new IllegalArgumentException("Invalid edge fault");
                }
            }
            if (buffers.putIfAbsent(id, state) != null) throw new IllegalArgumentException("Duplicate recovery entry");
        }
        return buffers;
    }

    private static ListTag compounds(Tag raw, int max) {
        if (!(raw instanceof ListTag list) || list.size() > max
                || !list.isEmpty() && list.getElementType() != Tag.TAG_COMPOUND) {
            throw new IllegalArgumentException("Malformed graph list");
        }
        return list;
    }

    private static int id(CompoundTag tag, int max) {
        int id = tag.getInt("id");
        if (!tag.contains("id", Tag.TAG_INT) || id < 0 || id >= max) throw new IllegalArgumentException("Invalid ID");
        return id;
    }

    static void write(CompoundTag line, DagLineState state, HolderLookup.Provider registries) {
        if (!state.valid()) line.put(GRAPH, state.invalidGraph.copy());
        else {
            var graph = new CompoundTag();
            graph.putByteArray("logical", DagGraphCodec.encode(state.graph));
            var devices = new ListTag();
            for (int id : state.graph.nodes()) {
                var device = state.devices.get(id);
                var entry = new CompoundTag();
                entry.putInt("id", id);
                entry.putLong("pos", device.pos().asLong());
                entry.putString("block", device.block().toString());
                entry.putString("in", device.input().getName());
                entry.putString("out", device.output().getName());
                devices.add(entry);
            }
            graph.put("devices", devices);
            line.put(GRAPH, graph);
        }
        if (state.invalidTransit != null) {
            line.put(TRANSIT, state.invalidTransit.copy());
            return;
        }
        var buffers = new ListTag();
        for (int id = 0; id < DagGraph.MAX_EDGES; id++) {
            var buffer = state.transit.get(id);
            if (buffer == null || buffer.pending.isEmpty() && buffer.fault == null) continue;
            var entry = new CompoundTag();
            entry.putInt("id", id);
            if (!buffer.pending.isEmpty()) entry.put("pending", buffer.pending.saveOptional(registries));
            if (buffer.fault != null) {
                entry.putString("fault", buffer.fault);
                if (buffer.lost > 0) entry.putInt("lost", buffer.lost);
            }
            buffers.add(entry);
        }
        if (!buffers.isEmpty()) line.put(TRANSIT, buffers);
    }
}
