package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.RegistrarService.Context;
import dev.autoui.logistics.model.Availability;
import dev.autoui.logistics.registry.RegistrarNetwork;
import dev.autoui.logistics.registry.RegistrarNetwork.Op;
import dev.autoui.logistics.registry.RegistrarNetwork.PageWriter;
import dev.autoui.logistics.registry.RegistrarNetwork.ProjectedPages;
import dev.autoui.logistics.registry.RegistrarNetwork.Request;
import dev.autoui.logistics.registry.RegistrarNetwork.Response;
import dev.autoui.logistics.registry.RegistrarRegistry.Device;
import dev.autoui.logistics.registry.RegistrarSnapshot;
import it.unimi.dsi.fastutil.longs.LongList;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.WeakHashMap;

/** Connects each write to a recent view of the same dimension, scope and active graph. */
@EventBusSubscriber(modid = AutoUi.ID)
public final class RegistrarSessions {
    private static final Map<ServerPlayer, Session> SESSIONS = new WeakHashMap<>();
    private static final Map<MinecraftServer, ProjectionQueue> PROJECTIONS = new WeakHashMap<>();
    // At most four partially encoded batches may hold a wire/NBT budget at once.
    private static final int ACTIVE_PROJECTIONS = 4, ROWS_PER_SLICE = 64, RETRY_TICKS = 100;
    private static final long SLICE_NANOS = 400_000;
    private static final int RECHECK_INTERVAL = 20, RECHECK_GRACE_TICKS = 100;
    private static final long RECHECK_SLICE_NANOS = 200_000;

    private RegistrarSessions() {}

    private static final class Session {
        View view;
        UUID openIntent;
        String openLine;
        Integer lastEdit, lastSync;
        Refused refused;

        boolean admit(int tick, boolean sync) {
            var last = sync ? lastSync : lastEdit;
            if (last != null && tick - last < (sync ? 10 : 2)) return false;
            if (sync) lastSync = tick;
            else lastEdit = tick;
            return true;
        }
    }

    private record LineStamp(LiveLineData.Line line, String name, UUID graph) {
        LineStamp(LiveLineData.Line line) { this(line, line.name, line.graphRevision); }
        boolean current(LiveLineData.Line next) { return next == line && name.equals(next.name) && graph.equals(next.graphRevision); }
    }

    private record View(UUID token, LiveLineData data, BlockPos anchor, UUID graph, long revision, List<LineStamp> lines) {
        View(Context ctx) {
            this(UUID.randomUUID(), ctx.data(), ctx.owner().controllerPos, ctx.owner().active().graphRevision,
                    ctx.library().revision(), ctx.owner().all().stream().map(LineStamp::new).toList());
        }

        boolean current(Context ctx) {
            var current = ctx.owner().all();
            if (data != ctx.data() || !Objects.equals(anchor, ctx.owner().controllerPos)
                    || !graph.equals(ctx.owner().active().graphRevision) || revision != ctx.library().revision()
                    || current.size() != lines.size()) return false;
            for (int i = 0; i < lines.size(); i++) if (!lines.get(i).current(current.get(i))) return false;
            return true;
        }
    }

    private record Viewer(BlockPos directPosition, Component key) {
        static Viewer of(ServerPlayer player, Context ctx) {
            return new Viewer(ctx.access().anchored() ? null : player.blockPosition(),
                    player.getMainHandItem().get(DataComponents.CUSTOM_NAME));
        }
    }

    private enum Unavailable {
        UPGRADE("registry_upgrade", "This device library requires a newer AutoUI client.", false),
        STORAGE("registry_storage_limit", "The device library exceeds its save byte budget.", false),
        LIMIT("registry_view_limit", "The full device library exceeds the sync budget.", true),
        BUSY("registry_view_busy", "The device library is busy. Retrying shortly.", true);

        final Component feedback;
        final boolean retry;
        Unavailable(String key, String fallback, boolean retry) {
            feedback = Component.translatableWithFallback("autoui.registrar.feedback." + key, fallback);
            this.retry = retry;
        }
    }

    private record Refused(View view, Viewer viewer, Unavailable reason, int tick, boolean redacted) {
        boolean waiting(Context ctx, Viewer current, int now) {
            return (!reason.retry || now - tick < RETRY_TICKS) && view.current(ctx) && viewer.equals(current);
        }

        Refused afterRedaction() { return new Refused(view, viewer, reason, tick, true); }
    }

    private static final class Projection {
        final View view;
        final Viewer viewer;
        final boolean open;
        final UUID intent;
        Iterator<Device> devices;
        PageWriter writer;

        Projection(View view, Viewer viewer, boolean open, UUID intent) {
            this.view = view;
            this.viewer = viewer;
            this.open = open;
            this.intent = intent;
        }

        boolean current(Context ctx, ServerPlayer player, Session session) {
            return session != null && session.view == view && view.current(ctx) && viewer.equals(Viewer.of(player, ctx))
                    && Objects.equals(session.openIntent, intent) && supportsLibrary(player, ctx);
        }

        void start(Context ctx) {
            var line = ctx.owner().active();
            devices = ctx.library().devices().iterator();
            writer = PageWriter.start(open, view.token(), intent, ctx.library(), RegistrarService.lineNames(ctx),
                    line.id, ctx.access().level().dimension().location(), device -> RegistrarGraphEdits.refs(ctx.owner(), device));
        }
    }

    private static final class ProjectionQueue {
        final LinkedHashMap<ServerPlayer, Projection> waiting = new LinkedHashMap<>();
        final LinkedHashMap<ServerPlayer, Published> published = new LinkedHashMap<>();
        int active;

        void cancel(ServerPlayer player) { release(waiting.remove(player)); }

        void release(Projection projection) {
            if (projection != null && projection.writer != null) {
                projection.writer.close();
                projection.writer = null;
                projection.devices = null;
                active--;
            }
        }
    }

    private static final class Published {
        final String line;
        final LongList positions;
        int next, recheckAt, expireAt;

        Published(String line, LongList positions, int now) {
            this.line = line;
            this.positions = positions;
            checked(now);
        }

        void checked(int now) {
            next = 0;
            recheckAt = now + RECHECK_INTERVAL;
            // If the budget never permits a complete sweep, retire the old view anyway.
            expireAt = recheckAt + Math.max(RECHECK_GRACE_TICKS, 8 * Math.ceilDiv(positions.size(), ROWS_PER_SLICE));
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
        var graph = ControllerAccess.activeGraph(player);
        if (graph.scope() == null) {
            RegistrarService.feedback(player, "denied");
            return;
        }
        var level = player.serverLevel();
        var clicked = pos.immutable();
        int chunkX = SectionPos.blockToSectionCoord(clicked.getX()), chunkZ = SectionPos.blockToSectionCoord(clicked.getZ());
        var chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
        if (chunk == null) {
            RegistrarService.feedback(player, "unavailable");
            return;
        }
        var block = chunk.getBlockState(clicked).getBlock();
        var entity = chunk.getBlockEntities().get(clicked);
        var owner = graph.owner();
        var target = owner == null ? null : new GraphWorkQueue.Target(graph);
        var revision = owner == null ? 0 : owner.registrar.revision();
        var estimate = owner == null ? 64 : owner.all().stream()
                .mapToLong(line -> 3L * GraphWorkQueue.estimate(line.dag.graph)).sum();
        GraphWorkQueue.submit(player, target == null ? null : target.line().id, UUID.randomUUID(),
                (int) Math.min(Integer.MAX_VALUE, estimate), 0, () -> {
                    if (!RegistrarService.held(player) || !player.canInteractWithBlock(clicked, 1.0)) return "denied";
                    var current = ControllerAccess.activeGraph(player);
                    if (!graph.scope().sameAuthority(current.scope())) return "denied";
                    if ((target != null && target.error(current, "stale") != null) || current.owner() != owner
                            || owner != null && owner.registrar.revision() != revision
                            || level.getChunkSource().getChunkNow(chunkX, chunkZ) != chunk || chunk.getBlockState(clicked).getBlock() != block
                            || chunk.getBlockEntities().get(clicked) != entity) return "stale";
                    return null;
                }, compiler -> {
                    var ctx = RegistrarService.context(player, true);
                    if (ctx == null) {
                        RegistrarService.feedback(player, "denied");
                        return;
                    }
                    var before = ctx.owner().active().graphRevision;
                    RegistrarService.feedback(player, RegistrarService.click(ctx, clicked, side, sneak, compiler));
                    send(player, ctx, false);
                    syncChangedGraph(player, ctx, before);
                }, diagnostic -> RegistrarService.feedback(player, diagnostic));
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
        } else if (request.op().canvasEdit()) {
            var view = session.view;
            var line = ctx.owner().active();
            int estimate = (int) Math.min(Integer.MAX_VALUE, 2L * GraphWorkQueue.estimate(line.dag.graph));
            GraphWorkQueue.submit(player, line.id, UUID.randomUUID(), estimate, 0, () -> {
                var current = RegistrarService.context(player, false);
                if (current == null || !ctx.access().sameAuthority(current.access())) return "denied";
                return SESSIONS.get(player) == session && session.view == view && view.current(current) ? null : "stale";
            }, compiler -> {
                var before = line.graphRevision;
                RegistrarService.feedback(player, RegistrarService.apply(player, ctx, request, compiler));
                send(player, ctx, false);
                syncChangedGraph(player, ctx, before);
            }, diagnostic -> {
                RegistrarService.feedback(player, diagnostic);
                send(player, RegistrarService.context(player, false), false);
            });
            return;
        } else {
            var before = ctx.owner().active().graphRevision;
            RegistrarService.feedback(player, RegistrarService.apply(player, ctx, request));
            syncChangedGraph(player, ctx, before);
        }
        if (!sync || !PagedNetwork.queued(player, PagedWire.Kind.REGISTRAR, ctx.owner().active().id,
                ctx.owner().active().graphRevision)) send(player, ctx, false);
    }

    private static void syncChangedGraph(ServerPlayer player, Context ctx, UUID before) {
        if (!before.equals(ctx.owner().active().graphRevision)) GraphWorkQueue.refreshAfterReceipt(player);
    }

    private static void send(ServerPlayer player, Context ctx, boolean open) {
        if (!LiveLineNetwork.supports(player, PagedWire.Page.ID)) return;
        var session = SESSIONS.computeIfAbsent(player, ignored -> new Session());
        var server = player.serverLevel().getServer();
        var queue = PROJECTIONS.computeIfAbsent(server, unused -> new ProjectionQueue());
        if (ctx == null) {
            queue.cancel(player);
            session.view = null;
            session.openIntent = null;
            session.refused = null;
            sendEmpty(player);
            return;
        }
        var line = ctx.owner().active();
        if (open) {
            session.openIntent = UUID.randomUUID();
            session.openLine = line.id;
        } else if (!line.id.equals(session.openLine) || !RegistrarService.held(player)) {
            session.openIntent = null;
        }
        var viewer = Viewer.of(player, ctx);
        boolean compatible = supportsLibrary(player, ctx);
        var refused = session.refused;
        if (refused != null && (refused.reason != Unavailable.UPGRADE || !compatible)
                && refused.waiting(ctx, viewer, server.getTickCount())) {
            if (open) player.displayClientMessage(refused.reason.feedback, true);
            if (!refused.redacted && sendEmpty(player)) session.refused = refused.afterRedaction();
            return;
        }
        if (session.view == null || !session.view.current(ctx)) session.view = new View(ctx);
        var view = session.view;
        if (!compatible) {
            queue.cancel(player);
            refuse(player, session, view, viewer, Unavailable.UPGRADE, open);
            return;
        }
        if (!ctx.library().storageAvailable()) {
            queue.cancel(player);
            refuse(player, session, view, viewer, Unavailable.STORAGE, open);
            return;
        }
        var pending = queue.waiting.get(player);
        if (pending != null && pending.current(ctx, player, session)) return;
        queue.cancel(player);
        if (queue.waiting.size() >= PagedWire.MAX_PENDING) {
            refuse(player, session, view, viewer, Unavailable.BUSY, open);
            return;
        }
        queue.waiting.put(player, new Projection(view, viewer, open, session.openIntent));
    }

    private static boolean supportsLibrary(ServerPlayer player, Context ctx) {
        return RegistrarNetwork.supportsLibrary(ctx.library().devices().size(),
                LiveLineNetwork.supports(player, RegistrarNetwork.ExpandedRequest.ID));
    }

    @SubscribeEvent(priority = EventPriority.HIGH)
    public static void project(ServerTickEvent.Post event) {
        var server = event.getServer();
        var queue = PROJECTIONS.get(server);
        if (queue == null || queue.waiting.isEmpty()) return;
        var governor = FactoryScheduler.workBudget(server);
        governor.beginTick(server.getTickCount());
        long start = System.nanoTime();
        for (int turns = queue.waiting.size(); turns > 0 && !queue.waiting.isEmpty(); turns--) {
            var entry = queue.waiting.pollFirstEntry();
            var player = entry.getKey();
            var projection = entry.getValue();
            if (advance(server, player, queue, projection, governor, start)) queue.waiting.put(player, projection);
            else queue.release(projection);
            if (System.nanoTime() - start >= SLICE_NANOS) break;
        }
    }

    private static boolean advance(MinecraftServer server, ServerPlayer player, ProjectionQueue queue,
                                   Projection projection, WorkBudgetGovernor governor, long start) {
        if (server.getPlayerList().getPlayer(player.getUUID()) != player || !LiveLineNetwork.supports(player, PagedWire.Page.ID)) return false;
        var session = SESSIONS.get(player);
        var ctx = RegistrarService.context(player, false);
        if (ctx == null || !projection.current(ctx, player, session)) {
            if (session != null) send(player, ctx, false);
            return false;
        }
        var line = ctx.owner().active();
        var level = ctx.access().level();
        var metering = GraphWorkQueue.context(level, player.getUUID(), line.id);
        try (var work = governor.work(metering)) {
            if (projection.writer == null) {
                if (queue.active >= ACTIVE_PROJECTIONS || !work.maintenance(1)) return true;
                projection.start(ctx);
                queue.active++;
            }
            for (int i = 0; i < ROWS_PER_SLICE && projection.devices.hasNext(); i++) {
                if (System.nanoTime() - start >= SLICE_NANOS || !work.maintenance(1)) return true;
                var device = projection.devices.next();
                // Omit unavailable rows here; emitted rows are checked anew when their page can be sent.
                if (device.lost() || RegistrarService.access(ctx.access(), device.pos()) == Availability.AVAILABLE) {
                    projection.writer.device(device, RegistrarGraphEdits.refs(ctx.owner(), device));
                }
            }
            if (projection.devices.hasNext()) return true;
            if (!work.maintenance(1)) return true;
            var view = projection.view;
            var pages = projection.writer.finishProjection();
            var sent = PagedNetwork.sendGuarded(player, PagedWire.Kind.REGISTRAR, line.id, view.graph, () -> {
                var current = RegistrarService.context(player, false);
                return current != null && projection.current(current, player, SESSIONS.get(player));
            }, pages.batch(), page -> checkPage(player, governor, metering, pages, page), () -> {
                if (pages.positions().isEmpty()) queue.published.remove(player);
                else queue.published.put(player, new Published(line.id, pages.positions(), server.getTickCount()));
            }, failure -> {
                if (session.view != view) return;
                if (failure == PagedNetwork.Failure.REVOKED) {
                    retire(player, queue, session, RegistrarService.context(player, false));
                } else if (queue.waiting.containsKey(player)) {
                    return;
                } else if (failure == PagedNetwork.Failure.BUSY) {
                    refuse(player, session, view, projection.viewer, Unavailable.BUSY, projection.open);
                } else {
                    session.view = null;
                    sendEmpty(player);
                }
            });
            if (sent) session.refused = null;
            else refuse(player, session, view, projection.viewer, Unavailable.BUSY, projection.open);
        } catch (IllegalArgumentException exceeded) {
            refuse(player, session, projection.view, projection.viewer, Unavailable.LIMIT, projection.open);
        }
        return false;
    }

    private static PagedNetwork.PageGate checkPage(ServerPlayer player, WorkBudgetGovernor governor,
                                                  WorkBudgetGovernor.Context metering, ProjectedPages pages, int page) {
        int start = pages.through(page - 1), end = pages.through(page);
        if (start == end) return PagedNetwork.PageGate.SEND;
        var ctx = RegistrarService.context(player, false);
        if (ctx == null) return PagedNetwork.PageGate.REVOKED;
        try (var work = governor.work(metering)) {
            // Never retain partial authorization: a deferred page starts fresh on its next send attempt.
            for (int i = start; i < end; i++) {
                if (!work.recheck(1)) return PagedNetwork.PageGate.DEFER;
                if (!accessible(ctx, pages.positions().getLong(i))) return PagedNetwork.PageGate.REVOKED;
            }
            return PagedNetwork.PageGate.SEND;
        }
    }

    @SubscribeEvent(priority = EventPriority.LOW)
    public static void recheckPublished(ServerTickEvent.Post event) {
        var server = event.getServer();
        var queue = PROJECTIONS.get(server);
        if (queue == null || queue.published.isEmpty()) return;
        int now = server.getTickCount();
        var expired = queue.published.entrySet().stream().filter(entry -> now - entry.getValue().expireAt >= 0)
                .map(Map.Entry::getKey).toList();
        for (var player : expired) retire(player, queue, SESSIONS.get(player), null);
        var governor = GraphWorkQueue.budget(server);
        long start = System.nanoTime();
        for (int turns = queue.published.size(); turns > 0 && !queue.published.isEmpty(); turns--) {
            var entry = queue.published.pollFirstEntry();
            var player = entry.getKey();
            var view = entry.getValue();
            var session = SESSIONS.get(player);
            if (session != null && server.getPlayerList().getPlayer(player.getUUID()) == player
                    && (now - view.recheckAt < 0 || recheck(player, queue, session, view, governor, now, start))) {
                queue.published.put(player, view);
            }
            if (System.nanoTime() - start >= RECHECK_SLICE_NANOS) break;
        }
    }

    private static boolean recheck(ServerPlayer player, ProjectionQueue queue, Session session, Published view,
                                   WorkBudgetGovernor governor, int now, long start) {
        try (var work = governor.work(GraphWorkQueue.context(player.serverLevel(), player.getUUID(), view.line))) {
            if (!work.maintenance(1)) return true;
            var ctx = RegistrarService.context(player, false);
            if (ctx == null) {
                retire(player, queue, session, null);
                return false;
            }
            int end = Math.min(view.positions.size(), view.next + ROWS_PER_SLICE);
            for (; view.next < end; view.next++) {
                if (System.nanoTime() - start >= RECHECK_SLICE_NANOS || !work.recheck(1)) return true;
                if (!accessible(ctx, view.positions.getLong(view.next))) {
                    retire(player, queue, session, ctx);
                    return false;
                }
            }
            if (view.next == view.positions.size()) view.checked(now);
            return true;
        }
    }

    private static boolean accessible(Context ctx, long pos) {
        return RegistrarService.access(ctx.access(), BlockPos.of(pos)) == Availability.AVAILABLE;
    }

    private static void retire(ServerPlayer player, ProjectionQueue queue, Session session, Context refresh) {
        queue.cancel(player);
        queue.published.remove(player);
        if (session == null) return;
        session.view = null;
        session.refused = null;
        sendEmpty(player);
        if (refresh != null) send(player, refresh, false);
    }

    private static void refuse(ServerPlayer player, Session session, View view, Viewer viewer, Unavailable reason, boolean open) {
        var previous = session.refused;
        session.view = null;
        boolean notify = open || previous == null || previous.reason != reason;
        if (notify) player.displayClientMessage(reason.feedback, true);
        boolean redacted = !notify && previous.redacted || sendEmpty(player);
        session.refused = new Refused(view, viewer, reason, player.serverLevel().getServer().getTickCount(), redacted);
    }

    private static boolean sendEmpty(ServerPlayer player) {
        var queue = PROJECTIONS.get(player.serverLevel().getServer());
        if (queue != null) queue.published.remove(player);
        var response = new Response(false, RegistrarNetwork.NO_VIEW, RegistrarSnapshot.empty());
        PagedNetwork.cancelServer(player, PagedWire.Kind.REGISTRAR);
        return PagedNetwork.sendCompact(player, PagedWire.Kind.REGISTRAR, null, RegistrarNetwork.pages(response));
    }

    private static void cancelProjection(ServerPlayer player) {
        var queue = PROJECTIONS.get(player.serverLevel().getServer());
        if (queue != null) {
            queue.cancel(player);
            queue.published.remove(player);
        }
    }

    @SubscribeEvent
    public static void stopped(ServerStoppedEvent event) {
        var queue = PROJECTIONS.remove(event.getServer());
        if (queue != null) queue.waiting.values().forEach(queue::release);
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
        if (event.getEntity() instanceof ServerPlayer player) {
            cancelProjection(player);
            SESSIONS.remove(player);
        }
    }

    @SubscribeEvent
    public static void cloned(PlayerEvent.Clone event) {
        if (event.getOriginal() instanceof ServerPlayer player) {
            cancelProjection(player);
            SESSIONS.remove(player);
        }
    }

    @SubscribeEvent
    public static void dimensionChanged(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            cancelProjection(player);
            if (SESSIONS.remove(player) != null && LiveLineNetwork.supports(player, PagedWire.Page.ID)) sendEmpty(player);
        }
    }
}
