package dev.autoui.logistics;

import com.mojang.logging.LogUtils;
import dev.autoui.logistics.dag.DagGraphCodec;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.NodePolicy;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** Keeps logical graph data, physical bindings and recoverable stacks in separate fields. */
final class DagLineStore {
    private static final String GRAPH = "dag", TRANSIT = "dag_transit";
    // Vanilla reserves a section at each end of packed Y; this check needs no dimension registry.
    private static final int WORLD_Y_LIMIT = (1 << (BlockPos.PACKED_Y_LENGTH - 1)) - SectionPos.SECTION_SIZE;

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
            state = readGraph(graph, registries);
        } catch (IllegalArgumentException invalid) {
            state = new DagLineState(graph, null);
        }
        if (state.valid()) {
            for (var entry : buffers.entrySet()) {
                var edge = state.graph.edgeById(entry.getKey());
                var observation = entry.getValue();
                if (edge == null || edge.type() != MediaType.ITEM
                        && (!observation.pending.isEmpty() || !"lost".equals(observation.fault))) {
                    return new DagLineState(graph, transit);
                }
                int faultNode = observation.telemetryFaultNode, member = observation.telemetryFaultMember;
                if ((faultNode != edge.from() && faultNode != edge.to() && faultNode != edge.relay())
                        || state.device(faultNode, member) == null) observation.faultLocation(-1, -1);
            }
        }
        state.transit.putAll(buffers);
        return state;
    }

    private static DagLineState readGraph(Tag raw, HolderLookup.Provider registries) {
        if (!(raw instanceof CompoundTag tag) || !tag.contains("logical", Tag.TAG_BYTE_ARRAY)) {
            throw new IllegalArgumentException("Missing logical graph");
        }
        var graph = DagGraphCodec.decode(tag.getByteArray("logical"), registries);
        var devices = new HashMap<Integer, DagLineState.Device>();
        var members = new HashMap<Integer, Map<Integer, DagLineState.Device>>();
        long bindingCount = graph.nodes().size();
        for (int node : graph.nodes()) bindingCount += graph.policy(node).members().size();
        for (var element : compounds(tag.get("devices"), bindingCount)) {
            var entry = (CompoundTag) element;
            int id = id(entry);
            int member = entry.getInt("member");
            if (!entry.contains("member", Tag.TAG_INT) || member < 0 || member > NodePolicy.MAX_MEMBER_ID
                    || !graph.containsNode(id) || member != 0 && !graph.policy(id).members().contains(member)) {
                throw new IllegalArgumentException("Invalid device member ID");
            }
            String rawBlock = entry.getString("block");
            var block = ResourceLocation.tryParse(rawBlock);
            var input = Direction.byName(entry.getString("in"));
            var output = Direction.byName(entry.getString("out"));
            var front = Direction.byName(entry.getString("front"));
            var pos = BlockPos.of(entry.getLong("pos"));
            if (!entry.contains("pos", Tag.TAG_LONG) || !validPosition(pos)
                    || block == null || block.getNamespace().isEmpty() || block.getPath().isEmpty()
                    || !rawBlock.equals(block.toString()) || input == null || output == null || front == null
                    || entry.contains("device_id") && !entry.hasUUID("device_id")
                    || entry.contains("lost") && !entry.contains("lost", Tag.TAG_BYTE)
                    || entry.contains("shared") && !entry.contains("shared", Tag.TAG_BYTE)) {
                throw new IllegalArgumentException("Invalid device binding");
            }
            var device = new DagLineState.Device(pos, block, input, output,
                    entry.hasUUID("device_id") ? entry.getUUID("device_id") : null, front,
                    entry.getBoolean("lost"), entry.getBoolean("shared"));
            var previous = member == 0 ? devices.putIfAbsent(id, device)
                    : members.computeIfAbsent(id, ignored -> new HashMap<>()).putIfAbsent(member, device);
            if (previous != null) throw new IllegalArgumentException("Duplicate device member");
        }
        return new DagLineState(graph, devices, members);
    }

    static boolean validPosition(BlockPos pos) {
        int limit = Level.MAX_LEVEL_SIZE;
        return pos.getX() >= -limit && pos.getX() < limit && pos.getZ() >= -limit && pos.getZ() < limit
                && pos.getY() >= -WORLD_Y_LIMIT && pos.getY() < WORLD_Y_LIMIT;
    }

    private static Map<Integer, DagLineState.Transit> readTransit(Tag raw, HolderLookup.Provider registries) {
        var buffers = new HashMap<Integer, DagLineState.Transit>();
        if (raw == null) return buffers;
        for (var element : compounds(raw, DagGraphCodec.MAX_EDGE_RECORDS)) {
            var entry = (CompoundTag) element;
            int id = id(entry);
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
                if (entry.contains("fault_node", Tag.TAG_INT) && entry.contains("fault_member", Tag.TAG_INT)) {
                    state.faultLocation(entry.getInt("fault_node"), entry.getInt("fault_member"));
                }
            }
            if (buffers.putIfAbsent(id, state) != null) throw new IllegalArgumentException("Duplicate recovery entry");
        }
        return buffers;
    }

    static List<ItemStack> drainedEscrow(DagLineState state, HolderLookup.Provider registries) {
        var confirmed = new ArrayList<ItemStack>();
        for (var transit : state.transit.values()) {
            if (!transit.pending.isEmpty()) confirmed.add(transit.pending);
            transit.pending = ItemStack.EMPTY;
        }
        if (state.invalidTransit == null) return confirmed;
        // Teardown needs the actual stack, not a runnable graph; only conflicting duplicates are ambiguous.
        var recovered = new HashMap<Integer, ItemStack>();
        var conflicts = new HashSet<Integer>();
        boolean unreadable = !(state.invalidTransit instanceof ListTag list && (list.isEmpty() || list.getElementType() == Tag.TAG_COMPOUND));
        if (!unreadable) {
            for (var element : (ListTag) state.invalidTransit) {
                var row = (CompoundTag) element;
                if (!row.contains("pending")) continue;
                var stack = ItemStack.parseOptional(registries, row.getCompound("pending"));
                if (!row.contains("id", Tag.TAG_INT) || stack.isEmpty()) {
                    unreadable = true;
                    continue;
                }
                int id = row.getInt("id");
                if (state.transit.containsKey(id)) continue;
                var previous = recovered.putIfAbsent(id, stack);
                if (previous != null && !ItemStack.matches(previous, stack)) conflicts.add(id);
            }
        }
        conflicts.forEach(recovered::remove);
        if (unreadable || !conflicts.isEmpty()) {
            LogUtils.getLogger().warn("Discarding unreadable or ambiguous escrow while dismantling an AutoUI controller");
        }
        confirmed.addAll(recovered.values());
        return confirmed;
    }

    private static ListTag compounds(Tag raw, long max) {
        if (!(raw instanceof ListTag list) || list.size() > max
                || !list.isEmpty() && list.getElementType() != Tag.TAG_COMPOUND) {
            throw new IllegalArgumentException("Malformed graph list");
        }
        return list;
    }

    private static int id(CompoundTag tag) {
        int id = tag.getInt("id");
        if (!tag.contains("id", Tag.TAG_INT) || id < 0) throw new IllegalArgumentException("Invalid ID");
        return id;
    }

    static void write(CompoundTag line, DagLineState state, HolderLookup.Provider registries) {
        if (!state.valid()) line.put(GRAPH, state.invalidGraph.copy());
        else {
            var graph = new CompoundTag();
            graph.putByteArray("logical", DagGraphCodec.encode(state.graph));
            var devices = new ListTag();
            for (int id : state.graph.nodes()) {
                devices.add(writeDevice(id, 0, state.devices.get(id)));
                for (int member : state.graph.policy(id).members()) {
                    devices.add(writeDevice(id, member, state.members.get(id).get(member)));
                }
            }
            graph.put("devices", devices);
            line.put(GRAPH, graph);
        }
        if (state.invalidTransit != null) {
            line.put(TRANSIT, state.invalidTransit.copy());
            return;
        }
        var buffers = new ListTag();
        for (var saved : state.transit.entrySet().stream()
                .filter(entry -> !entry.getValue().pending.isEmpty() || entry.getValue().fault != null)
                .sorted(Map.Entry.comparingByKey()).toList()) {
            int id = saved.getKey();
            var buffer = saved.getValue();
            var entry = new CompoundTag();
            entry.putInt("id", id);
            if (!buffer.pending.isEmpty()) entry.put("pending", buffer.pending.saveOptional(registries));
            if (buffer.fault != null) {
                entry.putString("fault", buffer.fault);
                if (buffer.lost > 0) entry.putInt("lost", buffer.lost);
                if (buffer.telemetryFaultNode >= 0 && buffer.telemetryFaultMember >= 0) {
                    entry.putInt("fault_node", buffer.telemetryFaultNode);
                    entry.putInt("fault_member", buffer.telemetryFaultMember);
                }
            }
            buffers.add(entry);
        }
        if (!buffers.isEmpty()) line.put(TRANSIT, buffers);
    }

    private static CompoundTag writeDevice(int id, int member, DagLineState.Device device) {
        if (!validPosition(device.pos())) throw new IllegalArgumentException("Device position is outside world bounds");
        var entry = new CompoundTag();
        entry.putInt("id", id);
        entry.putInt("member", member);
        entry.putLong("pos", device.pos().asLong());
        entry.putString("block", device.block().toString());
        entry.putString("in", device.input().getName());
        entry.putString("out", device.output().getName());
        entry.putString("front", device.frontFace().getName());
        if (device.deviceId() != null) entry.putUUID("device_id", device.deviceId());
        if (device.lost()) entry.putBoolean("lost", true);
        if (device.shared()) entry.putBoolean("shared", true);
        return entry;
    }
}
