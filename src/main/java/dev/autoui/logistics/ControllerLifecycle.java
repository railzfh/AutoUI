package dev.autoui.logistics;

import dev.autoui.AutoUi;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.WeakHashMap;

@EventBusSubscriber(modid = AutoUi.ID)
final class ControllerLifecycle {
    private static final Map<ServerLevel, LinkedHashMap<BlockPos, Pending>> PENDING = new WeakHashMap<>();

    private ControllerLifecycle() {}

    private record Pending(UUID controller, UUID owner, LiveLineData.PlayerLines hosted) {
        boolean matches(UUID id, UUID ownerId) { return id != null && id.equals(controller) && Objects.equals(owner, ownerId); }
    }

    enum PendingDismantle {
        NONE(""), WORLD("world"), OWNER_ONLY("owner_only");

        final String tag;

        PendingDismantle(String tag) { this.tag = tag; }

        static PendingDismantle read(String value) {
            return switch (value) {
                case "world" -> WORLD;
                case "owner_only" -> OWNER_ONLY;
                default -> NONE;
            };
        }
    }

    static boolean capturing(ServerLevel level) { return level.captureBlockSnapshots || level.restoringBlockSnapshots; }

    static void deferRegistration(ServerLevel level, BlockPos pos) {
        positions(level).putIfAbsent(pos.immutable(), new Pending(null, null, null));
    }

    static boolean deferPendingDismantle(ServerLevel level, LiveLineData.PlayerLines hosted) {
        if (hosted.pendingDismantle == PendingDismantle.NONE) return false;
        positions(level).compute(hosted.controllerPos, (ignored, previous) -> previous != null && previous.hosted() == hosted
                ? previous : new Pending(hosted.controllerId, hosted.ownerId, hosted));
        return true;
    }

    private static LinkedHashMap<BlockPos, Pending> positions(ServerLevel level) {
        return PENDING.computeIfAbsent(level, ignored -> new LinkedHashMap<>());
    }

    static boolean restoringIdentity(ServerLevel level, BlockPos pos, UUID id, UUID owner) {
        var pending = PENDING.get(level);
        var original = pending == null ? null : pending.get(pos);
        return level.restoringBlockSnapshots && original != null && original.matches(id, owner);
    }

    static Dismantle detach(ServerLevel level, LevelChunk chunk, BlockPos pos, FactoryController.Entity removed) {
        if (chunk.getBlockState(pos).is(FactoryController.BLOCK.get()) || chunk.getBlockEntities().get(pos) != removed
                || removed != null && !pos.equals(removed.getBlockPos())) return null;
        var data = LiveLineData.get(level);
        var owned = data.controllerAt(pos);
        boolean conflicting = owned != null && removed != null && !owned.matches(removed.controllerId(), removed.ownerId(), pos);
        if (owned != null && removed != null && !conflicting) removed.recordLootLevels(owned.upgrades.state().levels());
        if (capturing(level)) {
            var id = removed != null ? removed.controllerId() : owned == null ? null : owned.controllerId;
            var owner = removed != null ? removed.ownerId() : owned == null ? null : owned.ownerId;
            var pending = positions(level).compute(pos.immutable(),
                    (ignored, earlier) -> earlier != null && earlier.controller() != null ? earlier : new Pending(id, owner, owned));
            if (owned != null && pending.hosted() == owned && owned.pendingDismantle == PendingDismantle.NONE) {
                // A level may save and unload before the first stable post-tick observation.
                owned.pendingDismantle = pending.matches(owned.controllerId, owned.ownerId)
                        ? PendingDismantle.WORLD : PendingDismantle.OWNER_ONLY;
                data.setDirty();
            }
            return null;
        }
        return retire(level, data, owned, conflicting);
    }

    static Dismantle retire(ServerLevel level, LiveLineData data, LiveLineData.PlayerLines owned, boolean conflicting) {
        if (owned == null || !data.removeController(owned)) return null;
        boolean ownerOnly = conflicting || owned.pendingDismantle == PendingDismantle.OWNER_ONLY;
        var dismantle = new Dismantle(level, data, owned, ownerOnly ? owned.ownerId : null);
        for (var line : owned.all()) line.dismantle = dismantle;
        LiveLineService.pause(data, owned, false);
        FactoryScheduler.untrack(level, owned.controllerPos, owned.controllerId);
        ControllerAccess.invalidateHost(level, owned.controllerId);
        RegistrarWorldEvents.invalidateHost(level, owned.controllerId);
        return dismantle;
    }

    record Dismantle(ServerLevel level, LiveLineData data, LiveLineData.PlayerLines hosted, UUID recoveryOwner) {
        void finish() {
            // Only this retired host owns the card; relinquish it before any callback can reenter.
            var card = hosted.upgrades.takeCard();
            try {
                RegistrarSessions.invalidateHost(level, hosted.controllerId);
            } finally {
                try {
                    if (!card.isEmpty()) data.dropAt(level, hosted.controllerPos, card, recoveryOwner);
                } finally {
                    for (var line : hosted.all()) settle(line);
                }
            }
        }

        void settle(LiveLineData.Line line) {
            if (line.dismantle != this || line.dag.dispatching) return;
            var items = DagLineStore.drainedEscrow(line.dag, level.registryAccess());
            line.dismantle = null;
            // No callback may observe the old escrow or use the removed program again.
            line.installGraph(DagLineState.empty());
            for (var stack : items) data.dropAt(level, hosted.controllerPos, stack, recoveryOwner);
        }
    }

    private static void reconcile(ServerLevel level) {
        var positions = PENDING.get(level);
        if (positions == null || capturing(level)) return;
        for (int attempts = Math.min(positions.size(), 32); attempts > 0 && !positions.isEmpty(); attempts--) {
            var entry = positions.pollFirstEntry();
            var pos = entry.getKey();
            var chunk = FactoryController.loadedChunk(level, pos);
            var current = chunk == null ? null : FactoryController.loaded(level, pos);
            if (chunk == null || (current == null && chunk.getBlockState(pos).is(FactoryController.BLOCK.get()))) {
                positions.put(pos, entry.getValue());
                continue;
            }
            var former = entry.getValue().hosted();
            var data = LiveLineData.existing(level);
            if (former != null && data != null && data.controllerAt(pos) == former) {
                if (current != null && former.matches(current.controllerId(), current.ownerId(), pos)) {
                    former.pendingDismantle = PendingDismantle.NONE;
                    data.setDirty();
                } else {
                    boolean collides = current != null && former.controllerId.equals(current.controllerId());
                    var removed = retire(level, data, former, collides);
                    if (collides && FactoryController.loaded(level, pos) == current) current.renewIdentity();
                    if (removed != null) removed.finish();
                }
            }
            if (current != null) current.trackController();
        }
        if (positions.isEmpty()) PENDING.remove(level, positions);
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void protectController(BlockEvent.BreakEvent event) {
        if (!(event.getLevel() instanceof ServerLevel level) || !event.getState().is(FactoryController.BLOCK.get())) return;
        var controller = FactoryController.loaded(level, event.getPos());
        var player = event.getPlayer();
        if (player.hasPermissions(2) || controller != null && controller.ownedBy(player.getUUID())) return;
        event.setCanceled(true);
        player.displayClientMessage(Component.translatable("autoui.controller.not_owner"), true);
    }

    @SubscribeEvent
    public static void loadRecoveryQueue(LevelEvent.Load event) {
        // The last controller in a dimension may have been dismantled before the next save.
        if (event.getLevel() instanceof ServerLevel level) {
            for (var hosted : LiveLineData.get(level).controllers()) deferPendingDismantle(level, hosted);
        }
    }

    @SubscribeEvent
    public static void settleWorldChanges(ServerTickEvent.Post event) {
        boolean retry = event.getServer().getTickCount() % 20 == 0;
        if (!retry && PENDING.isEmpty()) return;
        for (var level : event.getServer().getAllLevels()) {
            reconcile(level);
            if (retry) {
                var data = LiveLineData.existing(level);
                if (data != null) data.retryDrops(level);
            }
        }
    }

    @SubscribeEvent
    public static void unload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) PENDING.remove(level);
    }

    @SubscribeEvent
    public static void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) clear(player);
    }

    @SubscribeEvent
    public static void onDimensionChange(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) clear(player);
    }

    @SubscribeEvent
    public static void onClone(PlayerEvent.Clone event) {
        if (event.getOriginal() instanceof ServerPlayer original) clear(original);
    }

    @SubscribeEvent
    public static void onRespawn(PlayerEvent.PlayerRespawnEvent event) {
        if (event.getEntity() instanceof ServerPlayer player && !event.isEndConquered()) clear(player);
    }

    private static void clear(ServerPlayer player) {
        LineRequestLimits.clear(player);
        CanvasEditService.clear(player);
    }
}
