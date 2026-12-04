package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.RegistrarService.Context;
import dev.autoui.logistics.registry.RegistrarNetwork;
import dev.autoui.logistics.registry.RegistrarNetwork.Op;
import dev.autoui.logistics.registry.RegistrarNetwork.Request;
import dev.autoui.logistics.registry.RegistrarSnapshot;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.WeakHashMap;

/** Connects each write to a recent view of the same dimension, scope and active graph. */
@EventBusSubscriber(modid = AutoUi.ID)
final class RegistrarSessions {
    private static final Map<ServerPlayer, Session> SESSIONS = new WeakHashMap<>();

    private RegistrarSessions() {}

    private static final class Session {
        View view;
        Integer lastEdit, lastSync;

        boolean admit(int tick, boolean sync) {
            var last = sync ? lastSync : lastEdit;
            if (last != null && tick - last < (sync ? 10 : 2)) return false;
            if (sync) lastSync = tick;
            else lastEdit = tick;
            return true;
        }
    }

    private record View(UUID token, LiveLineData data, BlockPos anchor, UUID graph, long revision) {
        View(Context ctx) {
            this(UUID.randomUUID(), ctx.data(), ctx.owner().controllerPos, ctx.owner().active().graphRevision,
                    ctx.library().revision());
        }

        boolean current(Context ctx) {
            return data == ctx.data() && Objects.equals(anchor, ctx.owner().controllerPos)
                    && graph.equals(ctx.owner().active().graphRevision) && revision == ctx.library().revision();
        }
    }

    static void request(ServerPlayer player, Request request) {
        var session = SESSIONS.computeIfAbsent(player, ignored -> new Session());
        boolean sync = request.op() == Op.SYNC;
        if (!session.admit(player.serverLevel().getServer().getTickCount(), sync)) return;
        var ctx = RegistrarService.context(player, false);
        if (ctx == null) {
            if (!sync) RegistrarService.feedback(player, "denied");
            send(player, null, false);
            return;
        }
        if (!sync && (session.view == null || !session.view.token().equals(request.view()) || !session.view.current(ctx))) {
            RegistrarService.feedback(player, "stale");
        } else {
            var before = ctx.owner().active().graphRevision;
            RegistrarService.feedback(player, RegistrarService.apply(player, ctx, request));
            if (!before.equals(ctx.owner().active().graphRevision)) LiveLineService.syncGraph(player);
        }
        send(player, ctx, false);
    }

    static void send(ServerPlayer player, Context ctx, boolean open) {
        if (!RegistrarNetwork.supports(player)) return;
        var session = SESSIONS.computeIfAbsent(player, ignored -> new Session());
        if (ctx == null) {
            session.view = null;
            RegistrarNetwork.publish(player, false, RegistrarNetwork.NO_VIEW, RegistrarSnapshot.empty());
            return;
        }
        if (session.view == null || !session.view.current(ctx)) session.view = new View(ctx);
        RegistrarNetwork.publish(player, open, session.view.token(), RegistrarService.snapshot(ctx));
    }

    static void refresh(ServerLevel level, UUID owner) {
        var player = level.getServer().getPlayerList().getPlayer(owner);
        if (player == null || player.serverLevel() != level || !SESSIONS.containsKey(player)) return;
        var ctx = RegistrarService.context(player, false);
        send(player, ctx, false);
        if (ctx != null) LiveLineService.syncGraph(player);
    }

    @SubscribeEvent
    public static void logout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) SESSIONS.remove(player);
    }

    @SubscribeEvent
    public static void cloned(PlayerEvent.Clone event) {
        if (event.getOriginal() instanceof ServerPlayer player) SESSIONS.remove(player);
    }

    @SubscribeEvent
    public static void dimensionChanged(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer player && SESSIONS.remove(player) != null
                && RegistrarNetwork.supports(player)) {
            RegistrarNetwork.publish(player, false, RegistrarNetwork.NO_VIEW, RegistrarSnapshot.empty());
        }
    }
}
