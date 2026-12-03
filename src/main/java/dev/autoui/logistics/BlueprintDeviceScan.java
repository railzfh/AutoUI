package dev.autoui.logistics;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Candidate;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Port;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Requirement;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Slot;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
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
import java.util.Set;

/** Bounded discovery of loaded block-entity devices with explicit binding faces. */
final class BlueprintDeviceScan {
    private static final int RADIUS = 64, MAX_VISITED_ENTITIES = 4096;
    private static final int MAX_PROBED_ENTITIES = BlueprintWorldMatcher.MAX_CANDIDATES;

    record Result(List<Candidate> candidates, Map<BlockPos, Identity> identities, boolean truncated) {}
    record Identity(WeakReference<BlockEntity> entity, BlockPos partner, WeakReference<BlockEntity> pairedEntity) {}
    private record Positions(List<BlockPos> entries, boolean truncated) {}

    private BlueprintDeviceScan() {}

    static Result collect(ServerPlayer player, BlockPos anchor, List<Requirement> requirements) {
        if (requirements.isEmpty()) return new Result(List.of(), Map.of(), false);
        var wanted = EnumSet.noneOf(Port.class);
        boolean relayWanted = false;
        for (var requirement : requirements) {
            relayWanted |= requirement.relay();
            for (var need : requirement.ports()) wanted.add(need.port());
        }
        var level = player.serverLevel();
        var scope = ControllerAccess.world(level, player.getUUID(), anchor);
        var positions = loadedPositions(level, anchor, relayWanted);
        var candidates = new ArrayList<Candidate>();
        var identities = new HashMap<BlockPos, Identity>();
        var included = new HashSet<BlockPos>();
        for (var pos : positions.entries()) {
            if (included.contains(pos) || !accessible(scope, player, pos)) continue;
            var entity = level.getBlockEntity(pos);
            if (entity == null || entity.isRemoved()) continue;
            var block = BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock());
            if (!WorkflowBlueprint.validBlockId(block)) continue;
            var partner = UniversalDeviceAdapter.connectedChestPartner(level, pos);
            var pairedEntity = partner == null ? null : level.getBlockEntity(partner);
            if (partner != null && (pairedEntity == null || pairedEntity.isRemoved()
                    || !pos.equals(UniversalDeviceAdapter.connectedChestPartner(level, partner)))) continue;
            Map<Port, List<Direction>> faces;
            if (WorkflowBlueprint.RELAY_BLOCK.equals(block)) {
                if (!relayWanted || !(entity instanceof StockRelay.Entity)) continue;
                faces = Map.of();
            } else {
                faces = ports(scope, pos, entity, wanted);
                if (faces.isEmpty()) continue;
            }
            candidates.add(new Candidate(pos, block, (long) anchor.distSqr(pos), faces));
            identities.put(pos, new Identity(new WeakReference<>(entity), partner, new WeakReference<>(pairedEntity)));
            // Only one half of a double chest enters the matcher as a physical device.
            included.add(pos);
            if (partner != null) included.add(partner);
        }
        return new Result(candidates, identities, positions.truncated());
    }

    private static Positions loadedPositions(ServerLevel level, BlockPos anchor, boolean relayWanted) {
        var order = Comparator.<BlockPos>comparingDouble(anchor::distSqr).thenComparingInt(BlockPos::getX)
                .thenComparingInt(BlockPos::getY).thenComparingInt(BlockPos::getZ);
        var nearest = new PriorityQueue<BlockPos>(MAX_PROBED_ENTITIES + 1, order.reversed());
        int visited = 0;
        boolean truncated = false;
        chunks:
        for (int x = minChunk(anchor.getX()); x <= maxChunk(anchor.getX()); x++) {
            for (int z = minChunk(anchor.getZ()); z <= maxChunk(anchor.getZ()); z++) {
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
                    if (anchor.distSqr(pos) > RADIUS * RADIUS) continue;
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

    private static int minChunk(int axis) { return SectionPos.blockToSectionCoord(axis - RADIUS); }
    private static int maxChunk(int axis) { return SectionPos.blockToSectionCoord(axis + RADIUS); }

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

    private static Map<Port, List<Direction>> ports(ProbeScope scope, BlockPos pos, BlockEntity entity, Set<Port> wanted) {
        var level = scope.level();
        var faces = new EnumMap<Port, List<Direction>>(Port.class);
        boolean itemIn = wanted.contains(Port.ITEM_INPUT), itemOut = wanted.contains(Port.ITEM_OUTPUT);
        boolean furnace = entity instanceof AbstractFurnaceBlockEntity;
        boolean feIn = wanted.contains(Port.ENERGY_INPUT), feOut = wanted.contains(Port.ENERGY_OUTPUT);
        boolean fluidIn = wanted.contains(Port.FLUID_INPUT), fluidOut = wanted.contains(Port.FLUID_OUTPUT);
        for (var side : Direction.values()) {
            if ((itemIn || itemOut) && !furnace && itemAvailable(level, pos, side)) {
                if (itemIn) addFace(faces, Port.ITEM_INPUT, side);
                if (itemOut) addFace(faces, Port.ITEM_OUTPUT, side);
            }
            if (feIn || feOut) {
                var handler = level.getCapability(Capabilities.EnergyStorage.BLOCK, pos, side);
                if (handler != null) {
                    if (feIn && handler.canReceive()) addFace(faces, Port.ENERGY_INPUT, side);
                    if (feOut && handler.canExtract()) addFace(faces, Port.ENERGY_OUTPUT, side);
                }
            }
            if ((fluidIn || fluidOut) && fluidAvailable(level, pos, side)) {
                if (fluidIn) addFace(faces, Port.FLUID_INPUT, side);
                if (fluidOut) addFace(faces, Port.FLUID_OUTPUT, side);
            }
        }
        if ((itemIn || itemOut) && furnace && UniversalDeviceAdapter.probeMachine(scope, pos, Direction.UP, Direction.DOWN).isAvailable()) {
            if (itemIn) addFace(faces, Port.ITEM_INPUT, Direction.UP);
            if (itemOut) addFace(faces, Port.ITEM_OUTPUT, Direction.DOWN);
        }
        return faces;
    }

    private static void addFace(Map<Port, List<Direction>> faces, Port port, Direction side) {
        faces.computeIfAbsent(port, ignored -> new ArrayList<>()).add(side);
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
        var faces = placement.faces();
        boolean furnace = entity instanceof AbstractFurnaceBlockEntity;
        var input = faces.get(Port.ITEM_INPUT);
        var output = faces.get(Port.ITEM_OUTPUT);
        // The furnace adapter defaults an unmatched side to its canonical slot face.
        if (furnace && (input != null || output != null)
                && !UniversalDeviceAdapter.probeMachine(scope, pos, input, output).isAvailable()) return false;
        for (var entry : faces.entrySet()) {
            var side = entry.getValue();
            var available = switch (entry.getKey()) {
                case ITEM_INPUT, ITEM_OUTPUT -> furnace || itemAvailable(level, pos, side);
                case ENERGY_INPUT, ENERGY_OUTPUT -> {
                    var handler = level.getCapability(Capabilities.EnergyStorage.BLOCK, pos, side);
                    yield handler != null && (entry.getKey() == Port.ENERGY_INPUT ? handler.canReceive() : handler.canExtract());
                }
                case FLUID_INPUT, FLUID_OUTPUT -> fluidAvailable(level, pos, side);
            };
            if (!available) return false;
        }
        return true;
    }

    private static boolean itemAvailable(ServerLevel level, BlockPos pos, Direction side) {
        var handler = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, side);
        return handler != null && handler.getSlots() > 0;
    }

    private static boolean fluidAvailable(ServerLevel level, BlockPos pos, Direction side) {
        var handler = level.getCapability(Capabilities.FluidHandler.BLOCK, pos, side);
        return handler != null && handler.getTanks() > 0;
    }
}
