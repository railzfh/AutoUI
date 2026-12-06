package dev.autoui.logistics;

import dev.autoui.AutoUi;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.gameevent.GameEvent;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.VanillaGameEvent;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.BlockDropsEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.WeakHashMap;

@EventBusSubscriber(modid = AutoUi.ID)
final class ControllerLifecycle {
    private static final Map<ServerLevel, LinkedHashMap<BlockPos, Pending>> PENDING = new WeakHashMap<>();
    private static final Map<ServerLevel, ArrayDeque<BlockDropsEvent>> CAPTURED_LOOT = new IdentityHashMap<>();
    private static final Map<FactoryController.Entity, AutomatedLoot> BEFORE_REMOVAL = new WeakHashMap<>();
    private static final StackWalker PUBLIC_CALLS = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    private ControllerLifecycle() {}

    private static final class Pending {
        final UUID controller, owner;
        final LiveLineData.PlayerLines hosted;
        WeakReference<FactoryController.Entity> detached;
        AutomatedLoot automatedLoot;

        Pending(UUID controller, UUID owner, LiveLineData.PlayerLines hosted) {
            this.controller = controller;
            this.owner = owner;
            this.hosted = hosted;
        }

        boolean matches(UUID id, UUID ownerId) { return id != null && id.equals(controller) && Objects.equals(owner, ownerId); }
    }

    private record AutomatedLoot(BlockState state, UUID breaker, ItemStack stack) {}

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
        positions(level).compute(hosted.controllerPos, (ignored, previous) -> previous != null && previous.hosted == hosted
                ? previous : new Pending(hosted.controllerId, hosted.ownerId, hosted));
        return true;
    }

    private static LinkedHashMap<BlockPos, Pending> positions(ServerLevel level) {
        return PENDING.computeIfAbsent(level, ignored -> new LinkedHashMap<>());
    }

    static boolean restoringIdentity(ServerLevel level, BlockPos pos, UUID id, UUID owner) {
        if (!level.restoringBlockSnapshots) return false;
        var original = pendingAt(level, pos);
        if (original == null || !original.matches(id, owner)) return false;
        original.detached = null;
        original.automatedLoot = null;
        var data = LiveLineData.existing(level);
        if (data != null && original.hosted != null && data.controllerAt(pos) == original.hosted
                && original.hosted.matches(id, owner, pos)) clearDismantle(data, original.hosted);
        return true;
    }

    static Dismantle detach(ServerLevel level, LevelChunk chunk, BlockPos pos, FactoryController.Entity removed) {
        if (chunk.getBlockState(pos).is(FactoryController.BLOCK.get()) || chunk.getBlockEntities().get(pos) != removed
                || removed != null && !pos.equals(removed.getBlockPos())) return null;
        var data = LiveLineData.get(level);
        var owned = data.controllerAt(pos);
        boolean conflicting = owned != null && removed != null && !owned.matches(removed.controllerId(), removed.ownerId(), pos);
        var automatedLoot = removed == null ? null : BEFORE_REMOVAL.remove(removed);
        if (owned != null && removed != null && !conflicting) removed.recordLootLevels(owned.upgrades.state().levels());
        if (capturing(level)) {
            var id = removed != null ? removed.controllerId() : owned == null ? null : owned.controllerId;
            var owner = removed != null ? removed.ownerId() : owned == null ? null : owned.ownerId;
            var pending = positions(level).compute(pos.immutable(),
                    (ignored, earlier) -> earlier != null && earlier.controller != null ? earlier : new Pending(id, owner, owned));
            if (owned != null && pending.hosted == owned) {
                if (owned.pendingDismantle == PendingDismantle.NONE) {
                    // A level may save and unload before the first stable post-tick observation.
                    owned.pendingDismantle = pending.matches(owned.controllerId, owned.ownerId)
                            ? PendingDismantle.WORLD : PendingDismantle.OWNER_ONLY;
                    data.setDirty();
                }
                if (removed != null && !conflicting && !level.restoringBlockSnapshots) {
                    pending.detached = new WeakReference<>(removed);
                    pending.automatedLoot = automatedLoot;
                    if (!owned.pendingControllerDrop.isEmpty()) {
                        owned.pendingControllerDrop = ItemStack.EMPTY;
                        data.setDirty();
                    }
                }
            }
            return null;
        }
        // A different physical host may come and go here before the previous capture is reconciled.
        // Its removal cannot change the earlier harvest's ownership or dispose of its recorded loot.
        if (conflicting && deferPendingDismantle(level, owned)) return null;
        return retire(level, data, owned, conflicting);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public static void watchCapturedLoot(BlockDropsEvent event) {
        if (!capturing(event.getLevel()) || !event.getState().is(FactoryController.BLOCK.get())) return;
        // Observe the final loot list at spawn time; another LOWEST listener can still edit or cancel it.
        CAPTURED_LOOT.computeIfAbsent(event.getLevel(), ignored -> new ArrayDeque<>()).addFirst(event);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public static void interceptCapturedLoot(EntityJoinLevelEvent event) {
        if (!(event.getLevel() instanceof ServerLevel level) || event.loadedFromDisk() || CAPTURED_LOOT.isEmpty()
                || !(event.getEntity() instanceof ItemEntity item) || !ControllerLevelLoot.isController(item.getItem())) return;
        var source = capturedLoot(level, item);
        if (source == null) return;
        event.setCanceled(true);
        if (!level.captureBlockSnapshots || level.restoringBlockSnapshots || source.isCanceled()
                || !(source.getBlockEntity() instanceof FactoryController.Entity controller)) return;
        var pos = source.getPos();
        if (controller.getLevel() != level || !controller.getBlockPos().equals(pos)) return;
        var breaker = source.getBreaker();
        if (breaker instanceof Player player && (player.isCreative() || player.isSpectator()
                || (!controller.ownedBy(player.getUUID()) && !player.hasPermissions(2)))) return;
        var data = LiveLineData.existing(level);
        var hosted = data == null ? null : data.controllerAt(pos);
        if (hosted == null || !hosted.matches(controller.controllerId(), controller.ownerId(), pos)) return;
        var stack = item.getItem().copyWithCount(1);
        if (FactoryController.loaded(level, pos) == controller) {
            // The same BLOCK_DESTROY event is emitted for destroyBlock(pos, false).
            // A separate dropResources call on a live block is not proof of a harvest.
            if (isVanillaHarvestDrop()) BEFORE_REMOVAL.put(controller, new AutomatedLoot(source.getState(), breakerId(breaker), stack));
        } else {
            var pending = pendingAt(level, pos);
            if (pending != null && pending.detached != null && pending.detached.get() == controller)
                journalLoot(level, pending, stack);
        }
    }

    private static boolean isVanillaHarvestDrop() {
        // Only on pre-removal loot inside a captured transaction. NeoForge 21.1 has no operation
        // token for this path. Recognize the direct public call; unknown callers fail closed.
        return PUBLIC_CALLS.walk(frames -> frames
                .dropWhile(f -> f.getDeclaringClass() != Block.class || !f.getMethodName().equals("dropResources"))
                .dropWhile(f -> f.getDeclaringClass() == Block.class && f.getMethodName().equals("dropResources"))
                .findFirst().map(f -> f.getDeclaringClass() == Level.class && f.getMethodName().equals("destroyBlock"))
                .orElse(false));
    }

    private static BlockDropsEvent capturedLoot(ServerLevel level, ItemEntity item) {
        var events = CAPTURED_LOOT.get(level);
        if (events != null) {
            for (var event : events) {
                for (var drop : event.getDrops()) if (drop == item) return event;
            }
        }
        return null;
    }

    @SubscribeEvent(receiveCanceled = true)
    public static void confirmAutomatedHarvest(VanillaGameEvent event) {
        if (!(event.getLevel() instanceof ServerLevel level) || !level.captureBlockSnapshots || level.restoringBlockSnapshots
                || event.getVanillaEvent() != GameEvent.BLOCK_DESTROY) return;
        var pos = BlockPos.containing(event.getEventPosition());
        var pending = pendingAt(level, pos);
        var loot = pending == null ? null : pending.automatedLoot;
        if (loot == null || loot.state() != event.getContext().affectedState() || !Objects.equals(loot.breaker(), breakerId(event.getCause()))) return;
        var chunk = FactoryController.loadedChunk(level, pos);
        if (chunk == null || chunk.getBlockState(pos).is(FactoryController.BLOCK.get())) return;
        pending.automatedLoot = null;
        journalLoot(level, pending, loot.stack());
    }

    private static Pending pendingAt(ServerLevel level, BlockPos pos) {
        var positions = PENDING.get(level);
        return positions == null ? null : positions.get(pos);
    }

    private static UUID breakerId(Entity breaker) { return breaker == null ? null : breaker.getUUID(); }

    private static void journalLoot(ServerLevel level, Pending pending, ItemStack stack) {
        var data = LiveLineData.existing(level);
        var hosted = pending.hosted;
        if (data == null || hosted == null || data.controllerAt(hosted.controllerPos) != hosted
                || hosted.pendingDismantle != PendingDismantle.WORLD || !hosted.pendingControllerDrop.isEmpty()) return;
        ControllerLevelLoot.applyLevels(stack, hosted.upgrades.state().levels());
        hosted.pendingControllerDrop = stack;
        data.setDirty();
    }

    private static void clearDismantle(LiveLineData data, LiveLineData.PlayerLines hosted) {
        if (hosted.pendingDismantle == PendingDismantle.NONE) return;
        hosted.pendingDismantle = PendingDismantle.NONE;
        hosted.pendingControllerDrop = ItemStack.EMPTY;
        data.setDirty();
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
            var salvage = hosted.pendingControllerDrop;
            hosted.pendingControllerDrop = ItemStack.EMPTY;
            try {
                RegistrarSessions.invalidateHost(level, hosted.controllerId);
            } finally {
                try {
                    try {
                        if (!salvage.isEmpty()) data.dropAt(level, hosted.controllerPos, salvage, recoveryOwner);
                    } finally {
                        if (!card.isEmpty()) data.dropAt(level, hosted.controllerPos, card, recoveryOwner);
                    }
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
            var former = entry.getValue().hosted;
            var data = LiveLineData.existing(level);
            if (former != null && data != null && data.controllerAt(pos) == former) {
                if (current != null && former.matches(current.controllerId(), current.ownerId(), pos)) {
                    clearDismantle(data, former);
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
        CAPTURED_LOOT.clear();
        BEFORE_REMOVAL.clear();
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
        if (event.getLevel() instanceof ServerLevel level) {
            PENDING.remove(level);
            CAPTURED_LOOT.remove(level);
            BEFORE_REMOVAL.keySet().removeIf(controller -> controller.getLevel() == level);
        }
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
