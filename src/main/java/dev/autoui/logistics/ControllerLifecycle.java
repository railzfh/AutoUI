package dev.autoui.logistics;

import dev.autoui.AutoUi;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

@EventBusSubscriber(modid = AutoUi.ID)
final class ControllerLifecycle {
    private ControllerLifecycle() {}

    static Dismantle detach(ServerLevel level, BlockPos pos, FactoryController.Entity removed) {
        if (level.getBlockState(pos).is(FactoryController.BLOCK.get()) || level.getBlockEntity(pos) != removed) return null;
        var data = LiveLineData.get(level);
        var owned = data.controllerAt(pos);
        if (owned == null || removed != null && (!pos.equals(removed.getBlockPos())
                || !owned.matches(removed.controllerId(), removed.ownerId(), pos)) || !data.removeController(owned)) return null;
        var dismantle = new Dismantle(level, data, owned);
        for (var line : owned.all()) line.dismantle = dismantle;
        LiveLineService.pause(data, owned, false);
        ControllerAccess.invalidateHost(level, owned.controllerId);
        RegistrarWorldEvents.invalidateHost(level, owned.controllerId);
        return dismantle;
    }

    record Dismantle(ServerLevel level, LiveLineData data, LiveLineData.PlayerLines hosted) {
        void finish() {
            for (var line : hosted.all()) settle(line);
        }

        void settle(LiveLineData.Line line) {
            if (line.dismantle != this || line.dag.dispatching) return;
            var items = DagLineStore.drainedEscrow(line.dag, level.registryAccess());
            line.dismantle = null;
            // No callback may observe the old escrow or use the removed program again.
            line.installGraph(DagLineState.empty());
            for (var stack : items) data.dropAt(level, hosted.controllerPos, stack);
        }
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
        if (event.getLevel() instanceof ServerLevel level) LiveLineData.get(level);
    }

    @SubscribeEvent
    public static void retryDismantleDrops(ServerTickEvent.Post event) {
        if (event.getServer().getTickCount() % 20 != 0) return;
        for (var level : event.getServer().getAllLevels()) {
            var data = LiveLineData.existing(level);
            if (data != null) data.retryDrops(level);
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
