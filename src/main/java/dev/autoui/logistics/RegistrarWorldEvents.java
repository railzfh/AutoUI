package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.model.Availability;
import dev.autoui.logistics.registry.RegistrarRegistry.Located;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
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
    private static final Map<ServerLevel, LinkedHashMap<BlockPos, BreakCheck>> BREAKS = new WeakHashMap<>();
    private static final Map<ServerLevel, LinkedHashSet<UUID>> CHANGED = new WeakHashMap<>();

    private RegistrarWorldEvents() {}

    private record BreakCheck(UUID deviceId, BlockEntity oldEntity) {}

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void breaking(BlockEvent.BreakEvent event) {
        if (!(event.getLevel() instanceof ServerLevel level) || !event.getPlayer().mayInteract(level, event.getPos())) return;
        var data = LiveLineData.get(level);
        var pos = event.getPos().immutable();
        var at = data.registrar.at(pos);
        if (at == null || at.device().lost() || !at.device().block().equals(BuiltInRegistries.BLOCK.getKey(event.getState().getBlock()))) {
            return;
        }
        var pending = BREAKS.computeIfAbsent(level, ignored -> new LinkedHashMap<>());
        var old = pending.get(pos);
        if (old == null ? pending.size() < BREAK_LIMIT : !old.deviceId().equals(at.device().id())) {
            pending.put(pos, new BreakCheck(at.device().id(), level.getBlockEntity(pos)));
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
                        var entry = pending.pollFirstEntry();
                        var at = data.registrar.at(entry.getKey());
                        if (at != null && at.device().id().equals(entry.getValue().deviceId())) {
                            observe(level, data, at, entry.getValue().oldEntity());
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
                        var id = at.library().owner();
                        var owner = data.findLines(id);
                        var player = server.getPlayerList().getPlayer(id);
                        if (owner == null) continue;
                        var scope = player != null && player.serverLevel() == level
                                ? ControllerAccess.graph(player, owner.controllerPos) : ControllerAccess.world(level, id, owner.controllerPos);
                        if (scope != null && RegistrarService.access(scope, at.device().pos()) == Availability.AVAILABLE) {
                            observe(level, data, at, null);
                        }
                    }
                }
            }
            var changed = CHANGED.get(level);
            if (changed != null) {
                try (var work = governor.work(new WorkBudgetGovernor.Context(null, level.dimension().location().toString(), null))) {
                    while (!changed.isEmpty() && work.maintenance(1)) {
                        var owner = changed.removeFirst();
                        RegistrarSessions.refresh(level, owner);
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
        if (at == null || at.device().lost()) return;
        var before = at.device();
        var pos = before.pos();
        if (!level.isInWorldBounds(pos) || !level.hasChunkAt(pos)) return;
        if (before.block().equals(UniversalDeviceAdapter.blockId(level, pos))
                && (previous == null || !previous.isRemoved() || level.getBlockEntity(pos) == previous)) return;
        recordLoss(level, data, at);
    }

    /** Check a pending break before an active route could use a same-kind replacement. */
    static boolean brokenBeforeUse(ServerLevel level, LiveLineData data, Located at) {
        var checks = BREAKS.get(level);
        if (checks == null || at == null) return false;
        var pos = at.device().pos();
        var check = checks.get(pos);
        if (check == null || !at.device().id().equals(check.deviceId())) return false;
        observe(level, data, at, check.oldEntity());
        return data.registrar.at(pos) != at;
    }

    static void recordLoss(ServerLevel level, LiveLineData data, Located at) {
        var before = at.device();
        if (before.lost() || data.registrar.at(before.pos()) != at) return;
        // A later explicit rebind, even to the same coordinates, starts a new physical binding.
        var pending = BREAKS.get(level);
        if (pending != null) pending.remove(before.pos());
        var id = at.library().owner();
        var owner = data.findLines(id);
        if (owner != null && RegistrarGraphEdits.projectLoss(owner, before)) {
            at.library().put(before.withBinding(before.pos(), before.front(), true));
        } else {
            at.library().remove(before.id());
        }
        data.setDirty();
        // Refresh can probe other edges; do not call it from inside the current attempt.
        CHANGED.computeIfAbsent(level, ignored -> new LinkedHashSet<>()).add(id);
    }
}
