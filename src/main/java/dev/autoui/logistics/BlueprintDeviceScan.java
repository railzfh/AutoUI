package dev.autoui.logistics;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Candidate;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Need;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Requirement;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Slot;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.compat.mekanism.ChemicalCapabilities;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.chemical.ChemicalStorage;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.model.Availability;
import dev.autoui.logistics.registry.RelativeFace;
import dev.autoui.logistics.registry.RegistrarPorts;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.capabilities.Capabilities;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.UUID;

/** Bounded discovery of loaded block-entity devices with explicit binding faces. */
final class BlueprintDeviceScan {
    private static final int MAX_VISITED_ENTITIES = 4096;
    // Probe past inaccessible or incompatible entities without expanding the matcher's input.
    private static final int MAX_PROBED_ENTITIES = 1024;

    record Result(List<Candidate> candidates, Map<BlockPos, Identity> identities, boolean truncated) {}
    record Identity(WeakReference<BlockEntity> entity, BlockPos partner, WeakReference<BlockEntity> pairedEntity,
                    UUID deviceId, boolean shared) {}
    private record Positions(List<BlockPos> entries, boolean truncated) {}

    private BlueprintDeviceScan() {}

    static Result collect(ServerPlayer player, BlockPos anchor, int radius, String line, List<Requirement> requirements,
                          Map<RegistrarPorts, Integer> nodesByDraft) {
        var registryScope = ControllerAccess.graph(player, anchor);
        if (requirements.isEmpty() || registryScope == null) return new Result(List.of(), Map.of(), false);
        var wanted = new EnumMap<MediaType, EnumSet<Direction>>(MediaType.class);
        var buffers = new EnumMap<MediaType, EnumSet<Direction>>(MediaType.class);
        var bareBlocks = new HashSet<ResourceLocation>();
        boolean relayWanted = false;
        for (var requirement : requirements) {
            relayWanted |= requirement.relay();
            if (requirement.ports().isEmpty()) bareBlocks.add(requirement.block());
            for (var need : requirement.ports()) {
                includeSides(wanted, need.type(), need.face());
                if (need.buffer()) includeSides(buffers, need.type(), need.face());
            }
        }
        var level = player.serverLevel();
        var scope = ControllerAccess.world(level, player.getUUID(), anchor);
        var positions = loadedPositions(level, anchor, radius, relayWanted);
        var candidates = new ArrayList<Candidate>();
        var identities = new HashMap<BlockPos, Identity>();
        var included = new HashSet<BlockPos>();
        boolean truncated = positions.truncated();
        for (var pos : positions.entries()) {
            if (included.contains(pos) || !accessible(scope, player, pos)) continue;
            var entity = level.getBlockEntity(pos);
            if (entity == null || entity.isRemoved()) continue;
            var block = BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock());
            if (!WorkflowBlueprint.validBlockId(block)) continue;
            var binding = RegistrarService.blueprintCandidate(registryScope, line, pos, block);
            if (binding == null) continue;
            int eligibleNodes = binding.draft() == null ? -1 : nodesByDraft.getOrDefault(binding.draft(), 0);
            if (eligibleNodes == 0) continue;
            var partner = UniversalDeviceAdapter.connectedChestPartner(level, pos);
            var pairedEntity = partner == null ? null : level.getBlockEntity(partner);
            if (partner != null && (pairedEntity == null || pairedEntity.isRemoved()
                    || !pos.equals(UniversalDeviceAdapter.connectedChestPartner(level, partner)))) continue;
            List<Need> ports;
            if (WorkflowBlueprint.RELAY_BLOCK.equals(block)) {
                if (!relayWanted || !(entity instanceof StockRelay.Entity)) continue;
                ports = List.of();
            } else {
                ports = ports(scope, pos, entity, wanted, buffers);
                if (ports.isEmpty() && !bareBlocks.contains(block)) continue;
            }
            if (candidates.size() == WorkflowBlueprint.MAX_BINDINGS) {
                truncated = true;
                break;
            }
            candidates.add(new Candidate(pos, block, (long) anchor.distSqr(pos), ports, binding.front(), eligibleNodes));
            identities.put(pos, new Identity(new WeakReference<>(entity), partner, new WeakReference<>(pairedEntity),
                    binding.id() == null ? UUID.randomUUID() : binding.id(), binding.shared()));
            // Only one half of a double chest enters the matcher as a physical device.
            included.add(pos);
            if (partner != null) included.add(partner);
        }
        return new Result(candidates, identities, truncated);
    }

    private static void includeSides(Map<MediaType, EnumSet<Direction>> sides, MediaType type, RelativeFace face) {
        var wanted = sides.computeIfAbsent(type, ignored -> EnumSet.noneOf(Direction.class));
        if (face == RelativeFace.UP) wanted.add(Direction.UP);
        else if (face == RelativeFace.DOWN) wanted.add(Direction.DOWN);
        else wanted.addAll(EnumSet.of(Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST));
    }

    private static Positions loadedPositions(ServerLevel level, BlockPos anchor, int radius, boolean relayWanted) {
        var order = Comparator.<BlockPos>comparingDouble(anchor::distSqr).thenComparingInt(BlockPos::getX)
                .thenComparingInt(BlockPos::getY).thenComparingInt(BlockPos::getZ);
        var nearest = new PriorityQueue<BlockPos>(MAX_PROBED_ENTITIES + 1, order.reversed());
        int visited = 0;
        boolean truncated = false;
        chunks:
        for (int x = minChunk(anchor.getX(), radius); x <= maxChunk(anchor.getX(), radius); x++) {
            for (int z = minChunk(anchor.getZ(), radius); z <= maxChunk(anchor.getZ(), radius); z++) {
                var chunk = level.getChunkSource().getChunkNow(x, z);
                if (chunk == null) continue;
                for (var entry : chunk.getBlockEntities().entrySet()) {
                    if (visited++ == MAX_VISITED_ENTITIES) {
                        truncated = true;
                        break chunks;
                    }
                    if (entry.getValue() instanceof FactoryController.Entity
                            || !relayWanted && entry.getValue() instanceof StockRelay.Entity) continue;
                    var pos = entry.getKey();
                    if (!ControllerAccess.inRange(anchor, pos, radius)) continue;
                    nearest.add(pos);
                    if (nearest.size() > MAX_PROBED_ENTITIES) {
                        nearest.remove();
                        truncated = true;
                    }
                }
            }
        }
        return new Positions(nearest.stream().sorted(order).toList(), truncated);
    }

    private static int minChunk(int axis, int radius) { return SectionPos.blockToSectionCoord(axis - radius); }
    private static int maxChunk(int axis, int radius) { return SectionPos.blockToSectionCoord(axis + radius); }

    static boolean loaded(ServerLevel level, BlockPos pos) {
        return pos != null && level.getChunkSource().getChunkNow(SectionPos.blockToSectionCoord(pos.getX()),
                SectionPos.blockToSectionCoord(pos.getZ())) != null;
    }

    private static boolean accessible(ProbeScope scope, ServerPlayer player, BlockPos pos) {
        var level = scope.level();
        if (!loaded(level, pos) || !player.mayInteract(level, pos)) return false;
        var partner = UniversalDeviceAdapter.connectedChestPartner(level, pos);
        if (partner != null && (!loaded(level, partner) || !player.mayInteract(level, partner))) return false;
        // The no-player scope checks the anchor and both chest halves, and rejects even keyed locks.
        return UniversalDeviceAdapter.containerAccessQuietly(scope, pos) == Availability.AVAILABLE;
    }

    private static List<Need> ports(ProbeScope scope, BlockPos pos, BlockEntity entity,
                                    Map<MediaType, EnumSet<Direction>> wanted, Map<MediaType, EnumSet<Direction>> buffers) {
        var ports = new ArrayList<Need>();
        for (var entry : wanted.entrySet()) {
            var required = buffers.get(entry.getKey());
            for (var side : entry.getValue()) {
                var available = probe(scope, pos, entity, entry.getKey(), side, required != null && required.contains(side));
                if (available != null) ports.add(available);
            }
        }
        return ports;
    }

    private static Need probe(ProbeScope scope, BlockPos pos, BlockEntity entity, MediaType type, Direction side, boolean buffer) {
        try {
            return inspectFace(scope, pos, entity, type, side, buffer);
        } catch (RuntimeException unavailableFace) {
            // A third-party device may be loading or reconfiguring. Never bind an unverified port.
            return null;
        }
    }

    private static Need inspectFace(ProbeScope scope, BlockPos pos, BlockEntity entity, MediaType type, Direction side, boolean buffer) {
        boolean input, output;
        Object receiver;
        var level = scope.level();
        switch (type) {
            case ITEM -> {
                if (entity instanceof AbstractFurnaceBlockEntity) {
                    // A fuel slot is not an item input or a result slot for DAG execution.
                    var probe = UniversalDeviceAdapter.probeMachine(scope, pos, side, null);
                    input = probe.isAvailable();
                    receiver = input ? probe.value().input() : null;
                    output = UniversalDeviceAdapter.probeMachine(scope, pos, null, side).isAvailable();
                } else {
                    var handler = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, side);
                    input = output = handler != null && handler.getSlots() > 0;
                    receiver = handler;
                }
            }
            case FLUID -> {
                var handler = level.getCapability(Capabilities.FluidHandler.BLOCK, pos, side);
                input = output = handler != null && handler.getTanks() > 0;
                receiver = handler;
            }
            case ENERGY -> {
                var handler = level.getCapability(Capabilities.EnergyStorage.BLOCK, pos, side);
                input = handler != null && handler.canReceive();
                output = handler != null && handler.canExtract();
                receiver = handler;
            }
            case CHEMICAL -> {
                var handler = ChemicalCapabilities.block(level, pos, side);
                input = output = handler != null && handler.tanks() > 0;
                receiver = handler;
            }
            default -> throw new IllegalStateException("Unhandled media type " + type);
        }
        if (!input && !output) return null;
        boolean storage = buffer && input && (receiver instanceof ChemicalPort chemical
                ? ChemicalStorage.present(chemical) : BufferCapacity.present(type, receiver));
        return new Need(type, side, input, output, storage);
    }

    static boolean stillMatches(ServerPlayer player, ProbeScope scope, Slot slot, Identity identity) {
        var placement = slot.placement();
        var pos = placement.pos();
        var level = scope.level();
        if (identity == null || !accessible(scope, player, pos)) return false;
        var entity = identity.entity().get();
        if (entity == null || entity.isRemoved() || entity != level.getBlockEntity(pos)
                || !placement.block().equals(BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()))) return false;
        var partner = UniversalDeviceAdapter.connectedChestPartner(level, pos);
        if (!Objects.equals(identity.partner(), partner)) return false;
        if (partner != null) {
            var paired = identity.pairedEntity().get();
            if (paired == null || paired.isRemoved() || paired != level.getBlockEntity(partner)
                    || !pos.equals(UniversalDeviceAdapter.connectedChestPartner(level, partner))) return false;
        }
        if (slot.relay()) return entity instanceof StockRelay.Entity;
        for (var need : placement.ports()) {
            var available = probe(scope, pos, entity, need.type(), need.side(), need.buffer());
            if (available == null || !available.supports(need)) return false;
        }
        return true;
    }
}
