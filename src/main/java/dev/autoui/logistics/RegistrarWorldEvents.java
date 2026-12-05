package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.model.Availability;
import dev.autoui.logistics.registry.RegistrarRegistry.Located;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

@EventBusSubscriber(modid = AutoUi.ID)
final class RegistrarWorldEvents {
    private static final int BREAK_LIMIT = 128, VERIFY_EVERY = 10, VERIFY_BUDGET = 16;
    private static final Map<ServerLevel, LinkedHashMap<BlockPos, LinkedHashMap<UUID, BreakCheck>>> BREAKS = new WeakHashMap<>();
    private static final Map<ServerLevel, LinkedHashSet<UUID>> CHANGED = new WeakHashMap<>();

    private RegistrarWorldEvents() {}

    private record BreakCheck(UUID deviceId, BlockEntity oldEntity, LevelChunk chunk) {}

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void breaking(BlockEvent.BreakEvent event) {
        if (!(event.getLevel() instanceof ServerLevel level) || !event.getPlayer().mayInteract(level, event.getPos())) return;
        var data = LiveLineData.existing(level);
        if (data == null) return;
        var pos = event.getPos().immutable();
        var registered = data.registrar.registrationsAt(pos);
        if (registered.isEmpty()) return;
        var block = BuiltInRegistries.BLOCK.getKey(event.getState().getBlock());
        var chunk = loadedChunk(level, pos);
        if (chunk == null) return;
        var oldEntity = level.getBlockEntity(pos);
        var pending = BREAKS.computeIfAbsent(level, ignored -> new LinkedHashMap<>());
        if (!pending.containsKey(pos) && pending.size() >= BREAK_LIMIT) return;
        for (var at : registered) {
            if (!at.device().block().equals(block)) continue;
            var hosts = pending.computeIfAbsent(pos, ignored -> new LinkedHashMap<>());
            var host = at.library().controllerId();
            var prior = hosts.get(host);
            if (prior == null || !prior.deviceId().equals(at.device().id()) || prior.chunk() != chunk) {
                hosts.put(host, new BreakCheck(at.device().id(), oldEntity, chunk));
            }
        }
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void tick(ServerTickEvent.Post event) {
        var server = event.getServer();
        boolean verify = server.getTickCount() % VERIFY_EVERY == 0;
        var governor = FactoryScheduler.workBudget(server);
        governor.beginTick(server.getTickCount());
        for (var level : server.getAllLevels()) {
            var pending = BREAKS.get(level);
            var data = LiveLineData.existing(level);
            if (data == null) continue;
            if (pending != null) {
                // BreakEvent fires before removal; late cancellation must not turn a device into a tombstone.
                try (var work = governor.work(new WorkBudgetGovernor.Context(null, level.dimension().location().toString(), null))) {
                    while (!pending.isEmpty() && work.maintenance(1)) {
                        var entry = pending.firstEntry();
                        var pos = entry.getKey();
                        var observed = entry.getValue().pollFirstEntry();
                        if (entry.getValue().isEmpty()) pending.remove(pos);
                        var host = data.findController(observed.getKey());
                        var at = host == null ? null : host.registrar.at(pos);
                        var check = observed.getValue();
                        if (at != null && check.deviceId().equals(at.device().id()) && loadedChunk(level, pos) == check.chunk()) {
                            observe(level, data, at, check.oldEntity());
                        }
                    }
                }
                if (pending.isEmpty()) BREAKS.remove(level);
            }
            if (verify && data.registrar.activeCount() > 0) {
                int attempts = Math.min(VERIFY_BUDGET, data.registrar.activeCount());
                try (var work = governor.work(new WorkBudgetGovernor.Context(null, level.dimension().location().toString(), null))) {
                    for (int i = 0; i < attempts && work.maintenance(1); i++) {
                        // Claim the maintenance slot before advancing the library's stable round-robin cursor.
                        var at = data.registrar.nextActive();
                        if (at == null) break;
                        var id = at.library().controllerId();
                        var host = data.findController(id);
                        if (host == null || host.registrar != at.library()) continue;
                        var scope = ControllerAccess.world(level, id, host.controllerPos);
                        if (RegistrarService.access(scope, at.device().pos()) == Availability.AVAILABLE) {
                            observe(level, data, at, null);
                        }
                    }
                }
            }
            var changed = CHANGED.get(level);
            if (changed != null) {
                try (var work = governor.work(new WorkBudgetGovernor.Context(null, level.dimension().location().toString(), null))) {
                    while (!changed.isEmpty() && work.maintenance(1)) {
                        var host = changed.removeFirst();
                        RegistrarSessions.refresh(level, host);
                    }
                }
                if (changed.isEmpty()) CHANGED.remove(level);
            }
        }
    }

    @SubscribeEvent
    public static void unload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) {
            BREAKS.remove(level);
            CHANGED.remove(level);
        }
    }

    static void observe(ServerLevel level, LiveLineData data, Located at, BlockEntity previous) {
        if (physicalLoss(level, at, previous)) recordLoss(level, data, at);
    }

    private static boolean physicalLoss(ServerLevel level, Located at, BlockEntity previous) {
        if (at == null || at.device().lost()) return false;
        var before = at.device();
        var pos = before.pos();
        if (!level.isInWorldBounds(pos) || !level.hasChunkAt(pos)) return false;
        return !before.block().equals(UniversalDeviceAdapter.blockId(level, pos))
                || previous != null && previous.isRemoved() && level.getBlockEntity(pos) != previous;
    }

    /** Check a pending break before an active route could use a same-kind replacement. */
    static boolean pendingLoss(ServerLevel level, Located at) {
        var checks = BREAKS.get(level);
        if (checks == null || at == null) return false;
        var pos = at.device().pos();
        var hosts = checks.get(pos);
        var check = hosts == null ? null : hosts.get(at.library().controllerId());
        return check != null && at.device().id().equals(check.deviceId()) && loadedChunk(level, pos) == check.chunk()
                && physicalLoss(level, at, check.oldEntity());
    }

    private static LevelChunk loadedChunk(ServerLevel level, BlockPos pos) {
        return level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
    }

    static void recordLoss(ServerLevel level, LiveLineData data, Located at) {
        var before = at.device();
        var id = at.library().controllerId();
        var host = data.findController(id);
        if (before.lost() || host == null || host.registrar != at.library() || host.registrar.at(before.pos()) != at) return;
        // A later explicit rebind, even to the same coordinates, starts a new physical binding.
        var pending = BREAKS.get(level);
        var hosts = pending == null ? null : pending.get(before.pos());
        if (hosts != null) {
            hosts.remove(id);
            if (hosts.isEmpty()) pending.remove(before.pos());
        }
        if (RegistrarGraphEdits.projectLoss(host, before)) {
            at.library().put(before.withBinding(before.pos(), before.front(), true));
        } else {
            at.library().remove(before.id());
        }
        data.setDirty();
        // Refresh can probe other edges; do not call it from inside the current attempt.
        CHANGED.computeIfAbsent(level, ignored -> new LinkedHashSet<>()).add(id);
    }

    static void invalidateHost(ServerLevel level, UUID id) {
        var pending = BREAKS.get(level);
        if (pending != null) {
            pending.values().removeIf(hosts -> {
                hosts.remove(id);
                return hosts.isEmpty();
            });
        }
        var changed = CHANGED.get(level);
        if (changed != null) changed.remove(id);
    }
}
