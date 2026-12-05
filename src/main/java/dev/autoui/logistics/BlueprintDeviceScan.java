package dev.autoui.logistics;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Candidate;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Need;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Requirement;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.compat.mekanism.ChemicalCapabilities;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.model.Availability;
import dev.autoui.logistics.registry.RegistrarPorts;
import dev.autoui.logistics.registry.RelativeFace;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.LockCode;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.ICapabilityInvalidationListener;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;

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
import java.util.UUID;
import java.util.function.Function;

/** Loaded-only discovery. A suspended scan owns descriptors, never an iterator over a chunk or a capability. */
final class BlueprintDeviceScan {
    private static final int MAX_VISITED_ENTITIES = 4096;
    private static final int MAX_PROBED_ENTITIES = 1024;
    private static final int CAPACITY_WINDOW = 64;

    record Result(List<Candidate> candidates, Map<BlockPos, Identity> identities, boolean truncated) {}
    record Identity(WeakReference<BlockEntity> entity, BlockPos partner, WeakReference<BlockEntity> pairedEntity,
                    UUID deviceId, boolean shared, Epoch discovery) {}
    private record Located(ResourceLocation block, BlockPos partner, BlockEntity entity, BlockEntity paired) {}

    private BlueprintDeviceScan() {}

    /** Synchronous reference used by the chemical bridge GameTest. */
    static Result collect(ServerPlayer player, BlockPos anchor, int radius, String line, List<Requirement> requirements,
                          Map<RegistrarPorts, Set<Integer>> nodesByDraft) {
        var target = ControllerAccess.writableGraph(player);
        var scope = target.scope();
        if (scope == null || !target.line().id.equals(line) || !target.hostRef().pos().equals(anchor)) {
            return new Result(List.of(), Map.of(), false);
        }
        return new Discovery(anchor, Math.min(radius, scope.controllerRadius()), requirements, nodesByDraft).advance(player,
                ControllerAccess.world(scope.level(), scope.hostId(), anchor), target.data(), target.owner(), target.line(),
                new BlueprintScanBudget(WorkBudgetGovernor.Work.UNLIMITED));
    }

    /** NeoForge retains the listener weakly. The token contains no world object or cached capability. */
    static final class Epoch implements ICapabilityInvalidationListener {
        volatile boolean current = true;

        Epoch(ServerLevel level, BlockPos pos, BlockPos partner) {
            level.registerCapabilityListener(pos, this);
            if (partner != null) level.registerCapabilityListener(partner, this);
        }

        @Override public boolean onInvalidate() {
            current = false;
            return false;
        }
    }

    static final class Discovery {
        private final BlockPos anchor;
        private final Map<RegistrarPorts, Set<Integer>> nodesByDraft;
        private final List<Need> wanted;
        private final Set<ResourceLocation> bareBlocks = new HashSet<>();
        private final Positions positions;
        private final List<Candidate> candidates = new ArrayList<>();
        private final Map<BlockPos, Identity> identities = new HashMap<>();
        private final Set<BlockPos> included = new HashSet<>();
        private List<BlockPos> nearest;
        private int next, face;
        private BlockPos pos;
        private ResourceLocation block;
        private RegistrarBlueprint.BlueprintBinding binding;
        private Identity identity;
        private FaceProbe probe;
        private final List<Need> ports = new ArrayList<>();

        Discovery(BlockPos anchor, int radius, List<Requirement> requirements, Map<RegistrarPorts, Set<Integer>> nodesByDraft) {
            this.anchor = anchor;
            this.nodesByDraft = nodesByDraft;
            positions = new Positions(anchor, radius, requirements.stream().anyMatch(Requirement::relay));
            var sides = new EnumMap<MediaType, EnumSet<Direction>>(MediaType.class);
            var buffers = new EnumMap<MediaType, EnumSet<Direction>>(MediaType.class);
            for (var requirement : requirements) {
                if (requirement.ports().isEmpty()) bareBlocks.add(requirement.block());
                for (var need : requirement.ports()) {
                    includeSides(sides, need.type(), need.face());
                    if (need.buffer()) includeSides(buffers, need.type(), need.face());
                }
            }
            wanted = new ArrayList<>();
            sides.forEach((type, faces) -> faces.forEach(side -> wanted.add(new Need(type, side, false, false,
                    buffers.containsKey(type) && buffers.get(type).contains(side)))));
            if (requirements.isEmpty()) nearest = List.of();
        }

        Result advance(ServerPlayer player, ProbeScope scope, LiveLineData data, PlayerLines owner, Line line,
                       BlueprintScanBudget budget) {
            var level = scope.level();
            if (nearest == null) {
                nearest = positions.advance(level, budget);
                if (nearest == null) return null;
            }
            while (next < nearest.size()) {
                if (identity == null) {
                    if (!budget.maintain()) return null;
                    pos = nearest.get(next);
                    var located = included.contains(pos) ? null : locate(scope, pos);
                    if (located == null || !WorkflowBlueprint.validBlockId(located.block())) {
                        next++;
                        continue;
                    }
                    if (!budget.probe(accessCalls(located.partner()))) return null;
                    block = located.block();
                    if (!accessible(scope, player, pos, located.partner())) {
                        next++;
                        continue;
                    }
                    binding = RegistrarBlueprint.candidate(data, owner, line, pos, block, located.partner());
                    if (binding == null || binding.draft() != null && !nodesByDraft.containsKey(binding.draft())
                            || WorkflowBlueprint.RELAY_BLOCK.equals(block) && !(located.entity() instanceof StockRelay.Entity)) {
                        next++;
                        continue;
                    }
                    identity = new Identity(new WeakReference<>(located.entity()), located.partner(),
                            new WeakReference<>(located.paired()), binding.id() == null ? UUID.randomUUID() : binding.id(),
                            binding.shared(), new Epoch(level, pos, located.partner()));
                }
                if (!WorkflowBlueprint.RELAY_BLOCK.equals(block)) {
                    while (face < wanted.size() && identity.discovery().current) {
                        if (probe == null) probe = new FaceProbe(wanted.get(face), false);
                        if (!probe.advance(player, scope, pos, block, identity, identity.discovery(), budget)) return null;
                        if (probe.available != null) ports.add(probe.available);
                        probe = null;
                        face++;
                    }
                }
                if (identity.discovery().current && sameInstance(level, pos, block, identity)
                        && (!ports.isEmpty() || bareBlocks.contains(block))) {
                    if (candidates.size() == BlueprintWorldMatcher.MAX_CANDIDATES) return result(true);
                    var eligible = binding.draft() == null ? null : nodesByDraft.get(binding.draft());
                    candidates.add(new Candidate(pos, block, (long) anchor.distSqr(pos), ports, binding.front(), eligible));
                    identities.put(pos, identity);
                    included.add(pos);
                    if (identity.partner() != null) included.add(identity.partner());
                }
                identity = null;
                probe = null;
                face = 0;
                ports.clear();
                next++;
            }
            return result(positions.truncated);
        }

        private Result result(boolean truncated) {
            return new Result(List.copyOf(candidates), Map.copyOf(identities), truncated);
        }
    }

    private static void includeSides(Map<MediaType, EnumSet<Direction>> sides, MediaType type, RelativeFace face) {
        var wanted = sides.computeIfAbsent(type, ignored -> EnumSet.noneOf(Direction.class));
        if (face == RelativeFace.UP) wanted.add(Direction.UP);
        else if (face == RelativeFace.DOWN) wanted.add(Direction.DOWN);
        else wanted.addAll(EnumSet.of(Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST));
    }

    private static final class Positions {
        private final BlockPos anchor;
        private final int radius, minZ, maxZ, maxX;
        private final boolean relayWanted;
        private final Comparator<BlockPos> order;
        private final PriorityQueue<BlockPos> nearest;
        private int x, z, visited, index;
        private List<BlockPos> chunkPositions = List.of();
        private boolean truncated;

        Positions(BlockPos anchor, int radius, boolean relayWanted) {
            this.anchor = anchor;
            this.radius = radius;
            this.relayWanted = relayWanted;
            x = section((long) anchor.getX() - radius);
            z = minZ = section((long) anchor.getZ() - radius);
            maxZ = section((long) anchor.getZ() + radius);
            maxX = section((long) anchor.getX() + radius);
            order = Comparator.<BlockPos>comparingDouble(anchor::distSqr).thenComparingInt(BlockPos::getX)
                    .thenComparingInt(BlockPos::getY).thenComparingInt(BlockPos::getZ);
            nearest = new PriorityQueue<>(MAX_PROBED_ENTITIES + 1, order.reversed());
        }

        List<BlockPos> advance(ServerLevel level, BlueprintScanBudget budget) {
            while (true) {
                while (index < chunkPositions.size()) {
                    if (!budget.maintain()) return null;
                    var pos = chunkPositions.get(index++);
                    if (pos == null || !ControllerAccess.inRange(anchor, pos, radius)) continue;
                    nearest.add(pos);
                    if (nearest.size() > MAX_PROBED_ENTITIES) {
                        nearest.remove();
                        truncated = true;
                    }
                }
                if (x > maxX) return nearest.stream().sorted(order).toList();
                if (!budget.maintain()) return null;
                var chunk = level.getChunkSource().getChunkNow(x, z);
                if (z == maxZ) {
                    x++;
                    z = minZ;
                } else z++;
                if (chunk == null || chunk.getBlockEntities().isEmpty()) continue;
                // Copy only bounded position data. The chunk's mutable map cannot supply a cross-tick iterator.
                var entries = chunk.getBlockEntities();
                int remaining = MAX_VISITED_ENTITIES - visited;
                if (entries.size() > remaining) {
                    truncated = true;
                    x = maxX + 1;
                }
                var copy = new ArrayList<BlockPos>(Math.min(remaining, entries.size()));
                for (var entry : entries.entrySet()) {
                    if (copy.size() == remaining) break;
                    var entity = entry.getValue();
                    copy.add(entity instanceof FactoryController.Entity || !relayWanted && entity instanceof StockRelay.Entity
                            ? null : entry.getKey().immutable());
                }
                visited += copy.size();
                chunkPositions = copy;
                index = 0;
            }
        }
    }

    private static int section(long axis) { return (int) Math.floorDiv(axis, 16); }

    static LevelChunk loadedChunk(ServerLevel level, BlockPos pos) {
        return pos == null ? null : level.getChunkSource().getChunkNow(section(pos.getX()), section(pos.getZ()));
    }

    static boolean loaded(ServerLevel level, BlockPos pos) { return loadedChunk(level, pos) != null; }

    private static BlockPos partner(BlockState state, BlockPos pos) {
        return state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                ? pos.relative(ChestBlock.getConnectedDirection(state)) : null;
    }

    private static Located locate(ProbeScope scope, BlockPos pos) {
        if (!scope.contains(pos)) return null;
        var level = scope.level();
        var chunk = loadedChunk(level, pos);
        if (chunk == null) return null;
        var entity = chunk.getBlockEntities().get(pos);
        if (entity == null || entity.isRemoved()) return null;
        var state = chunk.getBlockState(pos);
        var block = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        var partner = partner(state, pos);
        if (partner == null) return new Located(block, null, entity, null);
        if (!scope.contains(partner)) return null;
        var other = loadedChunk(level, partner);
        if (other == null) return null;
        var paired = other.getBlockEntities().get(partner);
        return paired == null || paired.isRemoved() || !pos.equals(partner(other.getBlockState(partner), partner))
                ? null : new Located(block, partner, entity, paired);
    }

    static int accessCalls(BlockPos partner) { return partner == null ? 1 : 2; }

    static boolean accessible(ProbeScope scope, ServerPlayer player, BlockPos pos, BlockPos partner) {
        var level = scope.level();
        if (!scope.contains(pos) || !loaded(level, pos) || !player.mayInteract(level, pos)) return false;
        if (partner != null && (!scope.contains(partner) || !loaded(level, partner) || !player.mayInteract(level, partner))) return false;
        // The no-player scope checks both chest halves and rejects even keyed locks and unopened loot.
        return UniversalDeviceAdapter.containerAccessQuietly(scope, pos) == Availability.AVAILABLE;
    }

    static boolean sameInstance(ServerLevel level, BlockPos pos, ResourceLocation block, Identity identity) {
        return sameInstance(pos, block, identity, at -> loadedChunk(level, at));
    }

    static Function<BlockPos, LevelChunk> loadedChunks(ServerLevel level) {
        var chunks = new HashMap<Long, LevelChunk>();
        return pos -> chunks.computeIfAbsent(ChunkPos.asLong(pos), ignored -> loadedChunk(level, pos));
    }

    /** Raw loaded-chunk audit: no lazy BE lookups, permission callbacks, or capability calls. */
    static boolean sameInstance(BlockPos pos, ResourceLocation block, Identity identity, Function<BlockPos, LevelChunk> chunks) {
        if (identity == null) return false;
        var entity = identity.entity().get();
        var chunk = chunks.apply(pos);
        if (entity == null || chunk == null || chunk.getBlockEntities().get(pos) != entity || locked(entity)) return false;
        var state = chunk.getBlockState(pos);
        var other = identity.partner();
        if (!block.equals(BuiltInRegistries.BLOCK.getKey(state.getBlock())) || !Objects.equals(other, partner(state, pos))) return false;
        if (other == null) return true;
        var paired = identity.pairedEntity().get();
        var pairedChunk = chunks.apply(other);
        return paired != null && pairedChunk != null && pairedChunk.getBlockEntities().get(other) == paired && !locked(paired)
                && pos.equals(partner(pairedChunk.getBlockState(other), other));
    }

    private static boolean locked(BlockEntity entity) {
        return entity instanceof BaseContainerBlockEntity container && !LockCode.NO_LOCK.equals(container.lockKey);
    }

    static int openCalls(MediaType type) { return type == MediaType.CHEMICAL ? 2 : 1; }

    static Object open(ServerLevel level, BlockPos pos, MediaType type, Direction side) {
        return switch (type) {
            case ITEM -> level.getCapability(Capabilities.ItemHandler.BLOCK, pos, side);
            case FLUID -> level.getCapability(Capabilities.FluidHandler.BLOCK, pos, side);
            case ENERGY -> level.getCapability(Capabilities.EnergyStorage.BLOCK, pos, side);
            case CHEMICAL -> ChemicalCapabilities.block(level, pos, side);
        };
    }

    static final class FaceProbe {
        private final Need query;
        private final boolean handoff;
        private int nextCapacity, capacityCount = -1;
        Need available;
        boolean storage;

        FaceProbe(Need query, boolean handoff) {
            this.query = query;
            this.handoff = handoff;
        }

        boolean advance(ServerPlayer player, ProbeScope scope, BlockPos pos, ResourceLocation block,
                        Identity identity, Epoch epoch, BlueprintScanBudget budget) {
            var type = query.type();
            boolean capacity = query.buffer() || handoff;
            // Reopening a face and reading its first new value are one small reservation. Even a slow
            // provider must not strand a cursor forever just before the first getter.
            int admission = accessCalls(identity.partner()) + openCalls(type) + (type == MediaType.ENERGY ? 2 : 1)
                    + (capacity ? 1 : 0);
            if (!epoch.current || !sameInstance(scope.level(), pos, block, identity)) return true;
            if (!budget.probe(admission)) return false;
            if (!accessible(scope, player, pos, identity.partner()) || !epoch.current
                    || !sameInstance(scope.level(), pos, block, identity)) return true;
            var level = scope.level();
            try {
                var handler = open(level, pos, type, query.side());
                if (handler == null || !epoch.current) return true;
                if (handler instanceof IEnergyStorage energy) {
                    boolean input = energy.canReceive();
                    boolean output = epoch.current && energy.canExtract();
                    if (epoch.current && (input || output)) {
                        if (capacity && (handoff || input)) {
                            try {
                                storage = energy.getMaxEnergyStored() > 0;
                            } catch (RuntimeException unreadableCapacity) {
                                storage = false;
                            }
                        }
                        available = new Need(type, query.side(), input, output, query.buffer() && storage);
                    }
                    return true;
                }
                int count = switch (type) {
                    case ITEM -> ((IItemHandler) handler).getSlots();
                    case FLUID -> ((IFluidHandler) handler).getTanks();
                    case CHEMICAL -> ((ChemicalPort) handler).tanks();
                    default -> throw new IllegalStateException("Unexpected blueprint port type");
                };
                if (count <= 0 || !epoch.current) return true;
                if (handoff && handler instanceof IItemHandler items
                        && UniversalDeviceAdapter.vanillaCookingFace(identity.entity().get(), items, query.side()) != null) return true;
                if (capacity) {
                    if (capacityCount != count) nextCapacity = 0;
                    capacityCount = count;
                    storage = count > CAPACITY_WINDOW;
                    for (boolean prepaid = true; !storage && nextCapacity < count; prepaid = false) {
                        if (!epoch.current) return true;
                        if (!prepaid && !budget.probe(1)) return false;
                        long limit;
                        try {
                            limit = switch (type) {
                                case ITEM -> ((IItemHandler) handler).getSlotLimit(nextCapacity);
                                case FLUID -> ((IFluidHandler) handler).getTankCapacity(nextCapacity);
                                case CHEMICAL -> ((ChemicalPort) handler).capacity(nextCapacity);
                                default -> 0;
                            };
                        } catch (RuntimeException unreadableCapacity) {
                            if (type == MediaType.CHEMICAL) throw unreadableCapacity;
                            break;
                        }
                        storage = limit > 0;
                        nextCapacity++;
                        if (type == MediaType.CHEMICAL && limit < 0) return true;
                    }
                }
                if (epoch.current) available = new Need(type, query.side(), true, true, query.buffer() && storage);
            } catch (RuntimeException unavailableFace) {
                // Never promote partially read evidence from a throwing or reconfiguring provider.
                storage = false;
            }
            return true;
        }
    }
}
