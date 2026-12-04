package dev.autoui.logistics;

import com.mojang.logging.LogUtils;
import dev.autoui.AutoUi;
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
import org.slf4j.Logger;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

@EventBusSubscriber(modid = AutoUi.ID)
final class RegistrarWorldEvents {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int BREAK_LIMIT = 128, VERIFY_EVERY = 10, VERIFY_BUDGET = 16;
    private static final Map<ServerLevel, Map<BlockPos, BreakCheck>> BREAKS = new WeakHashMap<>();

    private RegistrarWorldEvents() {}

    private record BreakCheck(Located located, BlockEntity oldEntity) {}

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
        if (pending.size() < BREAK_LIMIT) pending.putIfAbsent(pos, new BreakCheck(at, level.getBlockEntity(pos)));
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void tick(ServerTickEvent.Post event) {
        var server = event.getServer();
        boolean verify = server.getTickCount() % VERIFY_EVERY == 0;
        for (var level : server.getAllLevels()) {
            var pending = BREAKS.remove(level);
            var data = LiveLineData.existing(level);
            if (data == null || pending == null && (!verify || data.registrar.activeCount() == 0)) continue;
            var changed = new HashSet<UUID>();
            if (pending != null) {
                // BreakEvent fires before removal; late cancellation must not turn a device into a tombstone.
                pending.forEach((pos, check) -> {
                    var at = data.registrar.at(pos);
                    if (at == check.located() && observe(level, data, at, check.oldEntity())) changed.add(at.library().owner());
                });
            }
            if (verify) {
                int attempts = Math.min(VERIFY_BUDGET, data.registrar.activeCount());
                for (int i = 0; i < attempts; i++) {
                    var at = data.registrar.nextActive();
                    if (at == null) break;
                    var id = at.library().owner();
                    var owner = data.findLines(id);
                    var player = server.getPlayerList().getPlayer(id);
                    if (owner == null) continue;
                    var scope = player != null && player.serverLevel() == level
                            ? ControllerAccess.graph(player, owner.controllerPos) : ControllerAccess.world(level, id, owner.controllerPos);
                    if (scope != null && RegistrarService.access(scope, at.device().pos()) == Availability.AVAILABLE
                            && observe(level, data, at, null)) changed.add(id);
                }
            }
            changed.forEach(owner -> RegistrarSessions.refresh(level, owner));
        }
    }

    @SubscribeEvent
    public static void unload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) BREAKS.remove(level);
    }

    static boolean observe(ServerLevel level, LiveLineData data, Located at, BlockEntity previous) {
        if (at == null || at.device().lost()) return false;
        var before = at.device();
        var pos = before.pos();
        if (!level.isInWorldBounds(pos) || !level.hasChunkAt(pos)) return false;
        if (before.block().equals(RegistrarService.block(level, pos))
                && (previous == null || !previous.isRemoved() || level.getBlockEntity(pos) == previous)) return false;
        var owner = data.findLines(at.library().owner());
        if (owner == null) return false;
        var missing = before.withBinding(pos, before.front(), true);
        var batch = new RegistrarGraphEdits.Batch(owner);
        try {
            batch.update(before, missing);
        } catch (IllegalArgumentException invalid) {
            LOGGER.warn("Unable to project loss of AutoUI device {} into its canvases", before.id(), invalid);
            return false;
        }
        batch.commit();
        at.library().put(missing);
        data.setDirty();
        return true;
    }
}
