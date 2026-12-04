package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.RegistrarService.Context;
import dev.autoui.logistics.registry.RegistrarNetwork;
import dev.autoui.logistics.registry.RegistrarNetwork.Op;
import dev.autoui.logistics.registry.RegistrarNetwork.Request;
import dev.autoui.logistics.registry.RegistrarNetwork.Response;
import dev.autoui.logistics.registry.RegistrarSnapshot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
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
public final class RegistrarSessions {
    private static final Map<ServerPlayer, Session> SESSIONS = new WeakHashMap<>();

    private RegistrarSessions() {}

    private static final class Session {
        View view;
        UUID openIntent;
        String openLine;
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

    public static void open(ServerPlayer player) {
        if (!RegistrarService.held(player)) return;
        var ctx = RegistrarService.context(player, true);
        if (ctx == null) {
            RegistrarService.feedback(player, "denied");
            send(player, null, false);
            return;
        }
        if (ctx.config().deleting()) {
            ctx.config().opened();
            ctx.dirty();
        }
        send(player, ctx, true);
    }

    public static void click(ServerPlayer player, BlockPos pos, Direction side, boolean sneak) {
        if (!RegistrarService.held(player)) return;
        if (pos == null || !player.canInteractWithBlock(pos, 1.0)) {
            RegistrarService.feedback(player, "unavailable");
            return;
        }
        var ctx = RegistrarService.context(player, true);
        if (ctx == null) {
            RegistrarService.feedback(player, "denied");
            return;
        }
        var before = ctx.owner().active().graphRevision;
        RegistrarService.feedback(player, RegistrarService.click(ctx, pos, side, sneak));
        send(player, ctx, false);
        syncChangedGraph(player, ctx, before);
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
            syncChangedGraph(player, ctx, before);
        }
        if (!sync || !PagedNetwork.queued(player, PagedWire.Kind.REGISTRAR, ctx.owner().active().id,
                ctx.owner().active().graphRevision)) send(player, ctx, false);
    }

    private static void syncChangedGraph(ServerPlayer player, Context ctx, UUID before) {
        if (!before.equals(ctx.owner().active().graphRevision)) LiveLineNetwork.syncActive(player);
    }

    private static void send(ServerPlayer player, Context ctx, boolean open) {
        if (!LiveLineNetwork.supports(player, PagedWire.Page.ID)) return;
        var session = SESSIONS.computeIfAbsent(player, ignored -> new Session());
        if (ctx == null) {
            session.view = null;
            session.openIntent = null;
            sendEmpty(player);
            return;
        }
        if (session.view == null || !session.view.current(ctx)) session.view = new View(ctx);
        var view = session.view;
        var line = ctx.owner().active();
        if (open) {
            session.openIntent = UUID.randomUUID();
            session.openLine = line.id;
        } else if (!line.id.equals(session.openLine) || !RegistrarService.held(player)) {
            session.openIntent = null;
        }
        try {
            var response = new Response(open, view.token(), RegistrarService.snapshot(ctx), session.openIntent);
            PagedNetwork.send(player, PagedWire.Kind.REGISTRAR, line.id, line.graphRevision, null, () -> {
                var current = RegistrarService.context(player, false);
                return current != null && SESSIONS.get(player) == session && session.view == view && view.current(current);
            }, RegistrarNetwork.pages(response));
        } catch (IllegalArgumentException exceeded) {
            session.view = null;
            sendEmpty(player);
        }
    }

    private static void sendEmpty(ServerPlayer player) {
        var response = new Response(false, RegistrarNetwork.NO_VIEW, RegistrarSnapshot.empty());
        PagedNetwork.send(player, PagedWire.Kind.REGISTRAR, null, null, null, () -> true, RegistrarNetwork.pages(response));
    }

    static void refresh(ServerLevel level, UUID owner) {
        var player = level.getServer().getPlayerList().getPlayer(owner);
        if (player == null || player.serverLevel() != level || !SESSIONS.containsKey(player)) return;
        var ctx = RegistrarService.context(player, false);
        send(player, ctx, false);
        if (ctx != null) LiveLineNetwork.syncActive(player);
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
                && LiveLineNetwork.supports(player, PagedWire.Page.ID)) {
            sendEmpty(player);
        }
    }
}
