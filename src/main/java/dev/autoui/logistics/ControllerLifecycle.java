package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.LiveLineNetwork.ControlEdit;
import dev.autoui.logistics.LiveLineNetwork.OpenConsolePayload;
import dev.autoui.logistics.LiveLineNetwork.RouteEdit;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import java.util.UUID;

@EventBusSubscriber(modid = AutoUi.ID)
final class ControllerLifecycle {
    private ControllerLifecycle() {}

    static void activate(ServerPlayer player, BlockPos pos) {
        var level = player.serverLevel();
        var data = LiveLineData.get(level);
        var owned = data.editLines(player.getUUID());
        if (!pos.equals(owned.controllerPos)) {
            if (owned.controllerPos != null) pause(level, data, player.getUUID(), owned, false);
            owned.controllerPos = pos.immutable();
            data.setDirty();
        }
        if (player.connection != null && NetworkRegistry.hasChannel(player.connection, Snapshot.ID.id())) {
            LiveLineService.sendSnapshot(player, owned, RouteEdit.NONE, ControlEdit.NONE);
            if (NetworkRegistry.hasChannel(player.connection, OpenConsolePayload.ID.id())) {
                PacketDistributor.sendToPlayer(player, new OpenConsolePayload());
            }
        }
    }

    static void removed(ServerLevel level, BlockPos pos, UUID owner) {
        var data = LiveLineData.get(level);
        if (owner != null) {
            detach(level, data, owner, pos);
        } else {
            // The block entity can be cleared before block replacement; the saved pointer still has to be revoked.
            for (var anchored : data.ownersAt(pos)) detach(level, data, anchored, pos);
        }
    }

    private static void detach(ServerLevel level, LiveLineData data, UUID owner, BlockPos pos) {
        var owned = data.findLines(owner);
        if (owned == null || !pos.equals(owned.controllerPos)) return;
        owned.controllerPos = null;
        pause(level, data, owner, owned, false);
        data.setDirty();
    }

    static String toggleAutoResume(ServerPlayer player, LiveLineData data, String expectedLine) {
        var owned = data.findLines(player.getUUID());
        if (owned == null || !owned.active().id.equals(expectedLine)) return "line_changed";
        var line = owned.active();
        if (!line.autoResume && !ControllerAccess.available(player.serverLevel(), player, owned.controllerPos)) {
            return "controller_required";
        }
        line.autoResume = !line.autoResume;
        if (!line.autoResume) {
            line.desiredRunning = line.running;
            line.media.keepOnlyActiveIntent();
        }
        data.setDirty();
        return null;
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
        var data = LiveLineData.get(level);
        var owned = data.findLines(player.getUUID());
        if (owned != null) {
            boolean keep = allowResume && ControllerAccess.available(level, player, owned.controllerPos);
            pause(level, data, player.getUUID(), owned, keep);
        }
        LiveLineService.clearRequests(player);
    }

    static void pause(ServerLevel level, LiveLineData data, UUID owner, LiveLineData.PlayerLines owned, boolean keepResume) {
        for (var line : owned.all()) {
            if (!keepResume || !line.autoResume) {
                if (line.autoResume && (line.desiredRunning || line.media.hasResumeIntent())) data.setDirty();
                line.releaseTiming();
                line.stop();
                line.media.pauseAll();
            }
            LiveLineService.stopRelay(level, line, owner);
        }
    }
}
