package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.LiveLineNetwork.OpenConsolePayload;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.network.PacketDistributor;

@EventBusSubscriber(modid = AutoUi.ID)
final class ControllerLifecycle {
    private ControllerLifecycle() {}

    static void activate(ServerPlayer player, BlockPos pos) {
        var level = player.serverLevel();
        var controller = FactoryController.loaded(level, pos);
        if (controller == null) return;
        var data = LiveLineData.get(level);
        var owned = data.findController(controller.controllerId());
        if (owned != null && owned.matches(controller.controllerId(), controller.ownerId(), pos)) openConsole(player, owned);
    }

    static void openConsole(ServerPlayer player, LiveLineData.PlayerLines owned) {
        if (LiveLineNetwork.supports(player, PagedWire.Page.ID)) {
            LiveLineNetwork.sendSnapshot(player, owned);
            if (LiveLineNetwork.supports(player, OpenConsolePayload.ID)) {
                PacketDistributor.sendToPlayer(player, new OpenConsolePayload());
            }
        }
    }

    static void removed(ServerLevel level, BlockPos pos, FactoryController.Entity removed) {
        var data = LiveLineData.get(level);
        var owned = data.controllerAt(pos);
        if (owned == null || removed != null && !owned.matches(removed.controllerId(), removed.ownerId(), pos)
                || !data.removeController(owned)) return;
        LiveLineService.pause(data, owned, false);
    }

    @SubscribeEvent
    public static void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) leave(player.serverLevel(), player, true);
    }

    @SubscribeEvent
    public static void onDimensionChange(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            var previous = player.serverLevel().getServer().getLevel(event.getFrom());
            if (previous != null) leave(previous, player, true);
        }
    }

    @SubscribeEvent
    public static void onClone(PlayerEvent.Clone event) {
        if (event.getOriginal() instanceof ServerPlayer original) leave(original.serverLevel(), original, !event.isWasDeath());
    }

    @SubscribeEvent
    public static void onRespawn(PlayerEvent.PlayerRespawnEvent event) {
        if (event.getEntity() instanceof ServerPlayer player && !event.isEndConquered()) leave(player.serverLevel(), player, false);
    }

    static void leave(ServerLevel level, ServerPlayer player, boolean allowResume) {
        LineRequestLimits.clear(player);
        CanvasEditService.clear(player);
    }
}
