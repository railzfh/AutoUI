package dev.autoui.logistics;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Role;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.WorldDeviceCandidate;
import dev.autoui.logistics.BlueprintScanNetwork.Slot;
import dev.autoui.logistics.BlueprintScanPlanner.Candidate;
import dev.autoui.logistics.BlueprintScanPlanner.Faces;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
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
    private static final Direction[] FACES = {Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST,
            Direction.UP, Direction.DOWN};

    record Result(List<Candidate> candidates, Map<BlockPos, Identity> identities, boolean truncated) {}
    record Identity(WeakReference<BlockEntity> entity, BlockPos partner, WeakReference<BlockEntity> pairedEntity) {}
    private record Positions(List<BlockPos> entries, boolean truncated) {}

    private BlueprintDeviceScan() {}

    static Result collect(ServerPlayer player, BlockPos anchor, Set<Role> roles) {
        var level = player.serverLevel();
        var scope = ControllerAccess.world(level, player.getUUID(), anchor);
        var positions = loadedPositions(level, anchor);
        var candidates = new ArrayList<Candidate>();
        var identities = new HashMap<BlockPos, Identity>();
        var included = new HashSet<BlockPos>();
        for (var pos : positions.entries()) {
            if (included.contains(pos) || !accessible(scope, player, pos)) continue;
            var entity = level.getBlockEntity(pos);
            if (entity == null || entity.isRemoved()) continue;
            var partner = UniversalDeviceAdapter.connectedChestPartner(level, pos);
            var pairedEntity = partner == null ? null : level.getBlockEntity(partner);
            if (partner != null && (pairedEntity == null || pairedEntity.isRemoved()
                    || !pos.equals(UniversalDeviceAdapter.connectedChestPartner(level, partner)))) continue;
            var id = blockId(level, pos);
            if (!BlueprintScanNetwork.validBlockId(id)) continue;
            var ports = ports(scope, pos, entity, roles);
            if (ports.isEmpty()) continue;
            candidates.add(new Candidate(new WorldDeviceCandidate(pos.getX(), pos.getY(), pos.getZ(), id,
                    ports.containsKey(Role.SOURCE) || ports.containsKey(Role.TARGET), ports.containsKey(Role.MACHINE),
                    ports.containsKey(Role.ENERGY_SOURCE) || ports.containsKey(Role.ENERGY_TARGET),
                    ports.containsKey(Role.FLUID_SOURCE) || ports.containsKey(Role.FLUID_TARGET),
                    (long) anchor.distSqr(pos)), ports));
            identities.put(pos, new Identity(new WeakReference<>(entity), partner, new WeakReference<>(pairedEntity)));
            // The matcher claims coordinates, so only one physical half of a double chest enters its input.
            included.add(pos);
            if (partner != null) included.add(partner);
        }
        return new Result(candidates, identities, positions.truncated());
    }

    private static Positions loadedPositions(ServerLevel level, BlockPos anchor) {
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
                    if (entry.getValue() instanceof FactoryController.Entity || entry.getValue() instanceof StockRelay.Entity) continue;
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
        // The no-player scope rejects locks even when the invoking player holds a matching key.
        return UniversalDeviceAdapter.containerAccess(scope, pos) == Availability.AVAILABLE;
    }

    private static Map<Role, Faces> ports(ProbeScope scope, BlockPos pos, BlockEntity entity, Set<Role> roles) {
        var level = scope.level();
        var result = new EnumMap<Role, Faces>(Role.class);
        boolean wantsItems = roles.contains(Role.SOURCE) || roles.contains(Role.TARGET) || roles.contains(Role.MACHINE);
        boolean wantsEnergy = roles.contains(Role.ENERGY_SOURCE) || roles.contains(Role.ENERGY_TARGET);
        boolean wantsFluid = roles.contains(Role.FLUID_SOURCE) || roles.contains(Role.FLUID_TARGET);
        boolean furnace = entity instanceof AbstractFurnaceBlockEntity;
        Direction machineIn = null, machineOut = null;
        for (var side : FACES) {
            if (wantsItems && itemAvailable(level, pos, side)) {
                if (!furnace || side == Direction.DOWN) addFace(result, roles, Role.SOURCE, side);
                if (!furnace || side == Direction.UP) addFace(result, roles, Role.TARGET, side);
                if (machineIn == null || side == Direction.UP) machineIn = side;
                if (machineOut == null || side == Direction.DOWN) machineOut = side;
            }
            if (wantsEnergy) {
                var handler = level.getCapability(Capabilities.EnergyStorage.BLOCK, pos, side);
                if (handler != null) {
                    if (handler.canExtract()) addFace(result, roles, Role.ENERGY_SOURCE, side);
                    if (handler.canReceive()) addFace(result, roles, Role.ENERGY_TARGET, side);
                }
            }
            if (wantsFluid && fluidAvailable(level, pos, side)) {
                addFace(result, roles, Role.FLUID_SOURCE, side);
                addFace(result, roles, Role.FLUID_TARGET, side);
            }
        }
        if (roles.contains(Role.MACHINE)) {
            if (furnace) {
                machineIn = Direction.UP;
                machineOut = Direction.DOWN;
            }
            if (machineIn != null && UniversalDeviceAdapter.probeMachine(scope, pos, machineIn, machineOut).isAvailable()) {
                result.put(Role.MACHINE, new Faces(machineIn, machineOut));
            }
        }
        return result;
    }

    private static void addFace(Map<Role, Faces> ports, Set<Role> roles, Role role, Direction side) {
        if (roles.contains(role) && !ports.containsKey(role)) ports.put(role, new Faces(side, null));
    }

    static boolean stillMatches(ServerPlayer player, ProbeScope scope, Slot slot, Identity identity) {
        var placement = slot.placement();
        var pos = placement.pos();
        var level = scope.level();
        if (!accessible(scope, player, pos)) return false;
        var entity = identity.entity().get();
        if (entity == null || entity.isRemoved() || entity != level.getBlockEntity(pos)
                || !placement.blockId().equals(blockId(level, pos))) return false;
        var partner = UniversalDeviceAdapter.connectedChestPartner(level, pos);
        if (!Objects.equals(identity.partner(), partner)) return false;
        if (partner != null) {
            var paired = identity.pairedEntity().get();
            if (paired == null || paired.isRemoved() || paired != level.getBlockEntity(partner)
                    || !pos.equals(UniversalDeviceAdapter.connectedChestPartner(level, partner))) return false;
        }
        var side = placement.side();
        return switch (slot.role()) {
            case SOURCE, TARGET -> itemAvailable(level, pos, side);
            case MACHINE -> UniversalDeviceAdapter.probeMachine(scope, pos, side, placement.outputSide()).isAvailable();
            case ENERGY_SOURCE, ENERGY_TARGET -> {
                var handler = level.getCapability(Capabilities.EnergyStorage.BLOCK, pos, side);
                yield handler != null && (slot.role() == Role.ENERGY_SOURCE ? handler.canExtract() : handler.canReceive());
            }
            case FLUID_SOURCE, FLUID_TARGET -> fluidAvailable(level, pos, side);
        };
    }

    private static boolean itemAvailable(ServerLevel level, BlockPos pos, Direction side) {
        var handler = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, side);
        return handler != null && handler.getSlots() > 0;
    }

    private static boolean fluidAvailable(ServerLevel level, BlockPos pos, Direction side) {
        var handler = level.getCapability(Capabilities.FluidHandler.BLOCK, pos, side);
        return handler != null && handler.getTanks() > 0;
    }

    private static String blockId(ServerLevel level, BlockPos pos) {
        return BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).toString();
    }
}
