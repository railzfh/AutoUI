package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.item.DeviceRegistrar;
import dev.autoui.logistics.ControllerAccess.HostRef;
import dev.autoui.logistics.RegistrarService.Context;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.model.Availability;
import dev.autoui.logistics.registry.RegistrarNetwork;
import dev.autoui.logistics.registry.RegistrarNetwork.Op;
import dev.autoui.logistics.registry.RegistrarNetwork.PageWriter;
import dev.autoui.logistics.registry.RegistrarNetwork.ProjectedPages;
import dev.autoui.logistics.registry.RegistrarNetwork.Request;
import dev.autoui.logistics.registry.RegistrarNetwork.Response;
import dev.autoui.logistics.registry.RegistrarNetwork.Source;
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
import net.minecraft.world.item.ItemStack;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.EnumMap;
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
    private static final Map<ServerPlayer, Map<Source, Session>> SESSIONS = new WeakHashMap<>();
    private static final Map<MinecraftServer, ProjectionQueue> PROJECTIONS = new WeakHashMap<>();
    // At most four partially encoded batches may hold a wire/NBT budget at once.
    private static final int ACTIVE_PROJECTIONS = 4, ROWS_PER_SLICE = 64, RETRY_TICKS = 100;
    private static final long SLICE_NANOS = 400_000;
    private static final int RECHECK_INTERVAL = 20, RECHECK_GRACE_TICKS = 100;
    private static final long RECHECK_SLICE_NANOS = 200_000;

    private RegistrarSessions() {}

    private record Lane(ServerPlayer player, Source source) {
        Context resolve() { return RegistrarService.context(player, source); }

        Session session() {
            var states = SESSIONS.get(player);
            return states == null ? null : states.get(source);
        }

        Session startSession() {
            return SESSIONS.computeIfAbsent(player, unused -> new EnumMap<>(Source.class))
                    .computeIfAbsent(source, unused -> new Session());
        }
    }

    private static final class Session {
        View view;
        HostToken redaction;
        UUID openIntent;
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

    private record View(UUID token, LiveLineData data, RegistrarService.Authority authority, int radius,
                        UUID graph, long revision, List<LineStamp> lines) {
        View(Context ctx) {
            this(UUID.randomUUID(), ctx.data(), ctx.authority(), ctx.access().controllerRadius(), ctx.line().graphRevision,
                    ctx.library().revision(), ctx.owner().all().stream().map(LineStamp::new).toList());
        }

        boolean sameAuthority(Context ctx) {
            return ctx != null && data == ctx.data() && authority.equals(ctx.authority());
        }

        HostToken wireToken() {
            return new HostToken(authority.host().hostId(), authority.consoleSession() == null ? token : authority.consoleSession(),
                    authority.host().dimension().location());
        }

        boolean current(Context ctx) {
            if (!sameAuthority(ctx) || radius != ctx.access().controllerRadius()
                    || !graph.equals(ctx.line().graphRevision) || revision != ctx.library().revision()) return false;
            var current = ctx.owner().all();
            if (current.size() != lines.size()) return false;
            for (int i = 0; i < lines.size(); i++) if (!lines.get(i).current(current.get(i))) return false;
            return true;
        }
    }

    private record Viewer(Component key) {
        static Viewer of(ServerPlayer player) {
            return new Viewer(player.getMainHandItem().get(DataComponents.CUSTOM_NAME));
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
            return session != null && session.view == view && view.current(ctx) && viewer.equals(Viewer.of(player))
                    && Objects.equals(session.openIntent, intent) && supportsLibrary(player, ctx);
        }

        void start(Context ctx) {
            var line = ctx.line();
            devices = ctx.library().devices().iterator();
            writer = PageWriter.start(open, view.token(), intent, ctx.library(), RegistrarService.lineNames(ctx),
                    line.id, ctx.access().level().dimension().location(), device -> RegistrarGraphEdits.refs(ctx.owner(), device),
                    ctx.rowsAuthority());
        }
    }

    private static final class ProjectionQueue {
        final LinkedHashMap<Lane, Projection> waiting = new LinkedHashMap<>();
        final LinkedHashMap<Lane, Published> published = new LinkedHashMap<>();
        int active;

        void cancel(Lane lane) { release(waiting.remove(lane)); }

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
        final View view;
        final WorkBudgetGovernor.Context metering;
        final LongList positions;
        int next, recheckAt, expireAt;

        Published(View view, WorkBudgetGovernor.Context metering, LongList positions, int now) {
            this.view = view;
            this.metering = metering;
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

    public static void bind(ServerPlayer player, ItemStack wand, BlockPos pos) {
        var level = player.serverLevel();
        var host = ControllerAccess.hostAt(level, pos);
        var graph = host == null ? null : ControllerAccess.boundGraph(player, host);
        var lane = new Lane(player, Source.WAND);
        if (wand.isEmpty() || wand != DeviceRegistrar.held(player) || pos == null || !player.canInteractWithBlock(pos, 1.0)
                || graph == null || graph.scope() == null || !graph.role().canWrite()) {
            RegistrarService.feedback(player, "wand_unavailable");
            send(lane, null, false);
            return;
        }
        wand.set(DeviceRegistrar.HOST.get(), host);
        send(lane, null, false);
        player.displayClientMessage(Component.translatable("autoui.registrar.feedback.wand_bound",
                pos.getX(), pos.getY(), pos.getZ()), true);
    }

    public static void open(ServerPlayer player) {
        var lane = new Lane(player, Source.WAND);
        var ctx = lane.resolve();
        if (ctx == null) {
            wandDenied(lane);
            return;
        }
        if (ctx.writable() && ctx.config().deleting()) {
            ctx.config().opened();
            ctx.dirty();
        }
        send(lane, ctx, true);
    }

    private static void wandDenied(Lane lane) {
        var player = lane.player();
        var ref = DeviceRegistrar.binding(DeviceRegistrar.held(player));
        RegistrarService.feedback(player, ref == null ? "wand_unbound"
                : !ref.dimension().equals(player.serverLevel().dimension()) ? "wand_wrong_dimension" : "wand_unavailable");
        send(lane, null, false);
    }

    public record DeviceRead(UUID host, UUID consoleSession, String line, UUID device) {}

    /** Jade asks about only its current target, through the real actor's current source and physical access. */
    public static DeviceRead deviceRead(ServerPlayer player, BlockPos pos) {
        if (pos == null || !player.canInteractWithBlock(pos, 1.0)) return null;
        var source = DeviceRegistrar.binding(DeviceRegistrar.held(player)) == null ? Source.CONSOLE : Source.WAND;
        var ctx = RegistrarService.context(player, source);
        if (ctx == null || ctx.access().level() != player.serverLevel() || !ctx.library().storageAvailable()) return null;
        var at = ctx.library().at(pos);
        if (at == null || RegistrarService.access(ctx.access(), pos) != Availability.AVAILABLE) return null;
        var device = at.device();
        if (!device.block().equals(UniversalDeviceAdapter.blockId(ctx.access().level(), pos))) return null;
        return new DeviceRead(ctx.graph().hostId(), ctx.graph().sessionId(), ctx.line().id, device.id());
    }

    public static void click(ServerPlayer player, BlockPos pos, Direction side, boolean sneak) {
        var lane = new Lane(player, Source.WAND);
        var ctx = lane.resolve();
        if (ctx == null) {
            wandDenied(lane);
            return;
        }
        if (!ctx.writable()) {
            RegistrarService.feedback(player, "denied");
            return;
        }
        if (pos == null || !player.canInteractWithBlock(pos, 1.0)) {
            RegistrarService.feedback(player, "unavailable");
            return;
        }
        var level = ctx.access().level();
        var clicked = pos.immutable();
        int chunkX = SectionPos.blockToSectionCoord(clicked.getX()), chunkZ = SectionPos.blockToSectionCoord(clicked.getZ());
        var chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
        if (chunk == null) {
            RegistrarService.feedback(player, "unavailable");
            return;
        }
        var block = chunk.getBlockState(clicked);
        var entity = chunk.getBlockEntities().get(clicked);
        var stamp = new View(ctx);
        var owner = ctx.owner();
        var estimate = owner.all().stream()
                .mapToLong(line -> 3L * GraphWorkQueue.estimate(line.dag.graph)).sum();
        GraphWorkQueue.submit(ctx.graph(), ctx.line().id, UUID.randomUUID(),
                (int) Math.min(Integer.MAX_VALUE, estimate), 0, () -> {
                    if (!player.canInteractWithBlock(clicked, 1.0)) return "denied";
                    var current = lane.resolve();
                    if (!stamp.sameAuthority(current) || !current.writable()) return "denied";
                    if (!stamp.current(current) || level.getChunkSource().getChunkNow(chunkX, chunkZ) != chunk
                            || chunk.getBlockState(clicked) != block
                            || chunk.getBlockEntities().get(clicked) != entity) return "stale";
                    return null;
                }, compiler -> {
                    var current = lane.resolve();
                    if (!stamp.current(current)) return;
                    var before = current.line().graphRevision;
                    RegistrarService.feedback(player, RegistrarService.click(current, clicked, side, sneak, compiler),
                            current.access().controllerRadius());
                    send(lane, lane.resolve(), false);
                    syncChangedGraph(player, current, before);
                }, diagnostic -> {
                    var current = lane.resolve();
                    if (current == null) wandDenied(lane);
                    else RegistrarService.feedback(player, diagnostic);
                });
    }

    static void request(ServerPlayer player, Request request) {
        var lane = new Lane(player, request.source());
        boolean sync = request.op() == Op.SYNC;
        var session = lane.startSession();
        if (!session.admit(player.serverLevel().getServer().getTickCount(), sync)) return;
        var ctx = lane.resolve();
        if (sync && lane.source() == Source.WAND) {
            var host = DeviceRegistrar.binding(DeviceRegistrar.held(player));
            if (host != null && host.hostId().equals(request.host())) {
                WandRangeNetwork.send(player, host, ctx == null ? null : ctx.graph());
            }
        }
        if (ctx == null) {
            if (!sync) RegistrarService.feedback(player, "denied");
            send(lane, null, false);
            return;
        }
        if (!ctx.matches(request)) {
            if (!sync) RegistrarService.feedback(player, "stale");
            return;
        }
        if (!sync && (session.view == null || !session.view.token().equals(request.view()) || !session.view.current(ctx))) {
            RegistrarService.feedback(player, "stale");
        } else if (request.op().canvasEdit()) {
            if (lane.source() != Source.CONSOLE || !ctx.writable()) {
                RegistrarService.feedback(player, "denied");
                return;
            }
            var view = session.view;
            var line = ctx.line();
            int estimate = (int) Math.min(Integer.MAX_VALUE, 2L * GraphWorkQueue.estimate(line.dag.graph));
            GraphWorkQueue.submit(ctx.graph(), line.id, UUID.randomUUID(), estimate, 0, () -> {
                var current = lane.resolve();
                if (!view.sameAuthority(current) || !current.writable()) return "denied";
                return lane.session() == session && session.view == view && view.current(current) ? null : "stale";
            }, compiler -> {
                var current = lane.resolve();
                if (lane.session() != session || session.view != view || !view.current(current)) return;
                var before = line.graphRevision;
                RegistrarService.feedback(player, RegistrarService.apply(player, current, request, compiler),
                        current.access().controllerRadius());
                send(lane, lane.resolve(), false);
                syncChangedGraph(player, current, before);
            }, diagnostic -> {
                RegistrarService.feedback(player, diagnostic);
                var current = lane.resolve();
                if (view.sameAuthority(current) || current == null) send(lane, current, false);
            });
            return;
        } else {
            var before = ctx.line().graphRevision;
            RegistrarService.feedback(player, RegistrarService.apply(player, ctx, request));
            syncChangedGraph(player, ctx, before);
        }
        if (!sync || session.view == null || !session.view.current(ctx) || !PagedNetwork.queued(player, lane.source().kind(),
                ctx.line().id, ctx.line().graphRevision)) send(lane, ctx, false);
    }

    private static void syncChangedGraph(ServerPlayer player, Context ctx, UUID before) {
        if (before.equals(ctx.line().graphRevision)) return;
        var console = ControllerAccess.activeGraph(player);
        if (console != null && console.scope() != null && ctx.graph().hostId().equals(console.hostId())) {
            GraphWorkQueue.refreshAfterReceipt(player);
        }
    }

    private static void send(Lane lane, Context ctx, boolean open) {
        var player = lane.player();
        if (!LiveLineNetwork.supports(player, PagedWire.Page.ID)) return;
        var server = player.serverLevel().getServer();
        if (ctx == null) {
            var queue = PROJECTIONS.get(server);
            if (queue != null && lane.session() != null) retire(lane, queue, lane.session(), null);
            return;
        }
        var session = lane.startSession();
        var queue = PROJECTIONS.computeIfAbsent(server, unused -> new ProjectionQueue());
        var previous = session.view != null ? session.view : session.refused == null ? null : session.refused.view();
        if (previous != null && !previous.sameAuthority(ctx)) {
            retire(lane, queue, session, null);
        }
        if (open) session.openIntent = UUID.randomUUID();
        var viewer = Viewer.of(player);
        boolean compatible = supportsLibrary(player, ctx);
        var refused = session.refused;
        if (refused != null && (refused.reason != Unavailable.UPGRADE || !compatible)
                && refused.waiting(ctx, viewer, server.getTickCount())) {
            if (open) player.displayClientMessage(refused.reason.feedback, true);
            if (!refused.redacted && sendEmpty(lane, refused.view().wireToken())) session.refused = refused.afterRedaction();
            return;
        }
        if (session.view == null || !session.view.current(ctx)) session.view = new View(ctx);
        var view = session.view;
        session.redaction = null;
        if (!compatible) {
            queue.cancel(lane);
            refuse(lane, session, view, viewer, Unavailable.UPGRADE, open);
            return;
        }
        if (!ctx.library().storageAvailable()) {
            queue.cancel(lane);
            refuse(lane, session, view, viewer, Unavailable.STORAGE, open);
            return;
        }
        var pending = queue.waiting.get(lane);
        if (pending != null && pending.current(ctx, player, session)) return;
        queue.cancel(lane);
        if (queue.waiting.size() >= PagedWire.MAX_PENDING) {
            refuse(lane, session, view, viewer, Unavailable.BUSY, open);
            return;
        }
        queue.waiting.put(lane, new Projection(view, viewer, open, session.openIntent));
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
            var lane = entry.getKey();
            var projection = entry.getValue();
            if (advance(server, lane, queue, projection, governor, start)) queue.waiting.put(lane, projection);
            else queue.release(projection);
            if (System.nanoTime() - start >= SLICE_NANOS) break;
        }
    }

    private static boolean advance(MinecraftServer server, Lane lane, ProjectionQueue queue,
                                   Projection projection, WorkBudgetGovernor governor, long start) {
        var player = lane.player();
        if (server.getPlayerList().getPlayer(player.getUUID()) != player || !LiveLineNetwork.supports(player, PagedWire.Page.ID)) return false;
        var session = lane.session();
        var ctx = lane.resolve();
        if (!projection.current(ctx, player, session)) {
            if (session != null && session.view == projection.view) {
                if (projection.view.sameAuthority(ctx)) send(lane, ctx, projection.open);
                else retire(lane, queue, session, null);
            }
            return false;
        }
        var line = ctx.line();
        var metering = GraphWorkQueue.context(ctx.access(), line.id);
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
            var sent = PagedNetwork.sendGuarded(player, lane.source().kind(), view.wireToken(), line.id, view.graph,
                    () -> projection.current(lane.resolve(), player, lane.session()),
                    pages.batch(), page -> checkPage(lane, view, governor, metering, pages, page), () -> {
                queue.published.put(lane, new Published(view, metering, pages.positions(), server.getTickCount()));
            }, failure -> {
                if (session.view != view) return;
                if (failure == PagedNetwork.Failure.REVOKED) {
                    var current = lane.resolve();
                    retire(lane, queue, session, view.sameAuthority(current) ? current : null);
                } else if (queue.waiting.containsKey(lane)) {
                    return;
                } else if (failure == PagedNetwork.Failure.BUSY) {
                    refuse(lane, session, view, projection.viewer, Unavailable.BUSY, projection.open);
                } else {
                    retire(lane, queue, session, null);
                }
            });
            if (sent) session.refused = null;
            else refuse(lane, session, view, projection.viewer, Unavailable.BUSY, projection.open);
        } catch (IllegalArgumentException exceeded) {
            refuse(lane, session, projection.view, projection.viewer, Unavailable.LIMIT, projection.open);
        }
        return false;
    }

    private static PagedNetwork.PageGate checkPage(Lane lane, View view, WorkBudgetGovernor governor,
                                                  WorkBudgetGovernor.Context metering, ProjectedPages pages, int page) {
        int start = pages.through(page - 1), end = pages.through(page);
        if (start == end) return PagedNetwork.PageGate.SEND;
        var ctx = lane.resolve();
        if (!view.current(ctx)) return PagedNetwork.PageGate.REVOKED;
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
        for (var lane : expired) retire(lane, queue, lane.session(), null);
        var governor = GraphWorkQueue.budget(server);
        long start = System.nanoTime();
        for (int turns = queue.published.size(); turns > 0 && !queue.published.isEmpty(); turns--) {
            var entry = queue.published.pollFirstEntry();
            var lane = entry.getKey();
            var player = lane.player();
            var view = entry.getValue();
            var session = lane.session();
            if (session != null && server.getPlayerList().getPlayer(player.getUUID()) == player
                    && (now - view.recheckAt < 0 || recheck(lane, queue, session, view, governor, now, start))) {
                queue.published.put(lane, view);
            }
            if (System.nanoTime() - start >= RECHECK_SLICE_NANOS) break;
        }
    }

    private static boolean recheck(Lane lane, ProjectionQueue queue, Session session, Published view,
                                   WorkBudgetGovernor governor, int now, long start) {
        try (var work = governor.work(view.metering)) {
            if (!work.recheck(1)) return true;
            var ctx = lane.resolve();
            if (!view.view.sameAuthority(ctx)) {
                // A delayed stream for one host must not bootstrap a view of the next host.
                retire(lane, queue, session, null);
                return false;
            }
            if (view.view.radius() != ctx.access().controllerRadius()) {
                retire(lane, queue, session, ctx);
                return false;
            }
            int end = Math.min(view.positions.size(), view.next + ROWS_PER_SLICE);
            for (; view.next < end; view.next++) {
                if (System.nanoTime() - start >= RECHECK_SLICE_NANOS || !work.recheck(1)) return true;
                if (!accessible(ctx, view.positions.getLong(view.next))) {
                    retire(lane, queue, session, ctx);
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

    private static void retire(Lane lane, ProjectionQueue queue, Session session, Context refresh) {
        var pending = queue.waiting.get(lane);
        queue.cancel(lane);
        var published = queue.published.remove(lane);
        if (session == null) return;
        var view = session.view != null ? session.view : session.refused != null ? session.refused.view()
                : published == null ? null : published.view;
        if (view != null) session.redaction = view.wireToken();
        PagedNetwork.cancelServer(lane.player(), lane.source().kind());
        session.view = null;
        session.refused = null;
        if (refresh == null) session.openIntent = null;
        if (session.redaction != null) sendEmpty(lane, session.redaction);
        if (refresh != null) send(lane, refresh, pending != null && pending.open);
    }

    private static void refuse(Lane lane, Session session, View view, Viewer viewer, Unavailable reason, boolean open) {
        var player = lane.player();
        var previous = session.refused;
        session.view = null;
        boolean notify = open || previous == null || previous.reason != reason;
        if (notify) player.displayClientMessage(reason.feedback, true);
        boolean redacted = !notify && previous.redacted || sendEmpty(lane, view.wireToken());
        session.refused = new Refused(view, viewer, reason, player.serverLevel().getServer().getTickCount(), redacted);
    }

    private static boolean sendEmpty(Lane lane, HostToken host) {
        var player = lane.player();
        var queue = PROJECTIONS.get(player.serverLevel().getServer());
        if (queue != null) queue.published.remove(lane);
        var response = new Response(false, RegistrarNetwork.NO_VIEW, RegistrarSnapshot.empty());
        PagedNetwork.cancelServer(player, lane.source().kind());
        return PagedNetwork.sendCompact(player, lane.source().kind(), host, null, RegistrarNetwork.pages(response));
    }

    private static void forget(ServerPlayer player, boolean redact) {
        var queue = PROJECTIONS.get(player.serverLevel().getServer());
        var sessions = SESSIONS.remove(player);
        if (sessions == null || queue == null) return;
        for (var source : sessions.keySet()) {
            var lane = new Lane(player, source);
            if (redact) retire(lane, queue, sessions.get(source), null);
            else {
                queue.cancel(lane);
                queue.published.remove(lane);
            }
        }
    }

    @SubscribeEvent
    public static void stopped(ServerStoppedEvent event) {
        var queue = PROJECTIONS.remove(event.getServer());
        if (queue != null) queue.waiting.values().forEach(queue::release);
        SESSIONS.keySet().removeIf(player -> player.serverLevel().getServer() == event.getServer());
    }

    public static void refresh(ServerLevel level, UUID host) {
        for (var lane : lanes(level, host)) {
            var ctx = lane.resolve();
            if (ctx == null || !host.equals(ctx.graph().hostId())) send(lane, null, false);
            else {
                send(lane, ctx, false);
                if (lane.source() == Source.CONSOLE) LiveLineNetwork.syncActive(lane.player());
            }
        }
    }

    static void rangeChanged(ServerLevel level, HostRef host) {
        WandRangeNetwork.changed(level, host);
        var queue = PROJECTIONS.get(level.getServer());
        if (queue == null) return;
        for (var lane : lanes(level, host.hostId())) {
            var session = lane.session();
            var view = session == null ? null : session.view != null ? session.view
                    : session.refused == null ? null : session.refused.view();
            if (view == null) continue;
            var ctx = lane.resolve();
            if (!view.sameAuthority(ctx)) retire(lane, queue, session, null);
            else if (view.radius() != ctx.access().controllerRadius()) retire(lane, queue, session, ctx);
        }
    }

    public static void invalidateHost(ServerLevel level, UUID host) {
        for (var lane : lanes(level, host)) send(lane, null, false);
    }

    public static void invalidateConsole(ServerPlayer player) {
        send(new Lane(player, Source.CONSOLE), null, false);
    }

    static void supersedeWandOpen(ServerPlayer player) {
        var lane = new Lane(player, Source.WAND);
        var session = lane.session();
        if (session == null || session.openIntent == null) return;
        session.openIntent = null;
        PagedNetwork.cancelServer(player, Source.WAND.kind());
        send(lane, lane.resolve(), false);
    }

    private static List<Lane> lanes(ServerLevel level, UUID host) {
        return SESSIONS.entrySet().stream().filter(entry -> entry.getKey().serverLevel().getServer() == level.getServer())
                .flatMap(entry -> entry.getValue().entrySet().stream().filter(state -> {
                    var session = state.getValue();
                    var view = session.view != null ? session.view : session.refused == null ? null : session.refused.view();
                    if (view == null) return false;
                    var ref = view.authority().host();
                    return ref.dimension().equals(level.dimension()) && ref.hostId().equals(host);
                }).map(state -> new Lane(entry.getKey(), state.getKey()))).toList();
    }

    @SubscribeEvent
    public static void logout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) forget(player, false);
    }

    @SubscribeEvent
    public static void cloned(PlayerEvent.Clone event) {
        if (event.getOriginal() instanceof ServerPlayer player) forget(player, false);
    }

    @SubscribeEvent
    public static void dimensionChanged(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) forget(player, true);
    }
}
