package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.PagedWire.Batch;
import dev.autoui.logistics.PagedWire.Control;
import dev.autoui.logistics.PagedWire.GraphState;
import dev.autoui.logistics.PagedWire.Kind;
import dev.autoui.logistics.PagedWire.Page;
import dev.autoui.logistics.productivity.CanvasEditNetwork;
import dev.autoui.logistics.registry.RegistrarNetwork;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

import static dev.autoui.logistics.PagedWire.IDLE_TICKS;
import static dev.autoui.logistics.PagedWire.MAX_PENDING;
import static dev.autoui.logistics.PagedWire.PER_PLAYER_TICK;
import static dev.autoui.logistics.PagedWire.PER_SERVER_TICK;

@EventBusSubscriber(modid = AutoUi.ID)
public final class PagedNetwork {
    private static final Map<MinecraftServer, Outbox<ServerPlayer>> OUTBOXES = new WeakHashMap<>();
    private static final BooleanSupplier NO_GRAPH = () -> true;
    private static PagedWire.Inbox inbox = new PagedWire.Inbox();
    private static Connection clientConnection;
    private static long clientTick;

    private PagedNetwork() {}

    static void register(PayloadRegistrar registrar) {
        registrar.playToClient(Page.ID, Page.CODEC, PagedNetwork::receive);
        registrar.playToClient(Control.ID, Control.CODEC, PagedNetwork::receiveControl);
    }

    static BooleanSupplier graphGuard(ServerPlayer player, String line, UUID revision) {
        return viewGuard(player, line, revision, true);
    }

    static BooleanSupplier liveGuard(ServerPlayer player, String line, UUID revision) {
        return viewGuard(player, line, revision, false);
    }

    private static BooleanSupplier viewGuard(ServerPlayer player, String line, UUID revision, boolean graph) {
        if (line == null) return NO_GRAPH;
        var level = player.serverLevel();
        var data = LiveLineData.get(level);
        var owner = data.findLines(player.getUUID());
        if (owner == null || revision == null) return () -> false;
        var anchor = owner.controllerPos;
        var graphLine = owner.active();
        return () -> {
            return level == player.serverLevel() && LiveLineData.get(level) == data && data.findLines(player.getUUID()) == owner
                    && Objects.equals(anchor, owner.controllerPos) && owner.active() == graphLine && line.equals(graphLine.id)
                    && revision.equals(graphLine.graphRevision) && (graph
                    ? ControllerAccess.graph(player, level, data, anchor) != null
                    : ControllerAccess.denial(player, anchor) == null);
        };
    }

    static boolean queued(ServerPlayer player, Kind kind, String line, UUID revision) {
        var outbox = OUTBOXES.get(player.serverLevel().getServer());
        return outbox != null && outbox.current(player, kind, line, revision);
    }

    static void cancelServer(ServerPlayer player, Kind kind) {
        var outbox = OUTBOXES.get(player.serverLevel().getServer());
        if (outbox != null) outbox.remove(new Outbox.Key<>(player, kind));
    }

    public static boolean send(ServerPlayer player, Kind kind, String line, UUID revision, UUID request,
                               BooleanSupplier authorized, Batch batch) {
        return send(player, kind, line, revision, request, authorized, batch, ignored -> {});
    }

    enum Failure { BUSY, STALE, REVOKED }
    enum PageGate { SEND, DEFER, REVOKED }

    static boolean send(ServerPlayer player, Kind kind, String line, UUID revision, UUID request,
                        BooleanSupplier authorized, Batch batch, Consumer<Failure> abort) {
        var delivery = Delivery.create(player, kind, request);
        return delivery != null && delivery.bulk(line, revision, batch, authorized, abort);
    }

    static boolean sendGuarded(ServerPlayer player, Kind kind, String line, UUID revision, BooleanSupplier authorized,
                               Batch batch, IntFunction<PageGate> beforePage, Runnable complete, Consumer<Failure> abort) {
        var delivery = Delivery.create(player, kind, null);
        return delivery != null && delivery.bulk(line, revision, batch, authorized, beforePage, complete, abort);
    }

    static void sendLive(ServerPlayer player, DagGraphPages.LiveDelivery view, BooleanSupplier statusGuard,
                         BooleanSupplier graphGuard) {
        var send = Delivery.create(player, Kind.LIVE, null);
        if (send == null) return;
        var status = view.control();
        var busy = status.selection() == null ? status : status.withoutTopology(GraphState.BUSY);
        var denied = LiveLineNetwork.Snapshot.empty(LiveLineNetwork.BlockingReason.CONTROLLER_REQUIRED, null);
        var redacted = send.live(denied);
        BooleanSupplier mayRetainTopology = status.graphState() == GraphState.PENDING
                ? () -> statusGuard.getAsBoolean() && graphGuard.getAsBoolean() : statusGuard;
        if (view.bulk() == null) {
            send.control(send.live(status), mayRetainTopology, redacted);
            return;
        }
        var noGraph = status.selection() == null ? redacted : send.live(status.withoutGraphAuthority());
        if (send.bulk(status.lineId(), status.graphRevision(), view.bulk(), graphGuard, reason ->
                send.control(reason == Failure.BUSY ? send.live(busy) : noGraph, statusGuard, redacted))) {
            if (send.outbox.current(player, Kind.LIVE, status.lineId(), status.graphRevision())) {
                send.control(send.live(status), mayRetainTopology, redacted);
            }
        } else {
            send.control(graphGuard.getAsBoolean() ? send.live(busy) : noGraph, statusGuard, redacted);
        }
    }

    static void sendReply(ServerPlayer player, Kind kind, UUID request, DagNetwork.Reply reply) {
        var send = Delivery.create(player, kind, request);
        if (send == null) return;
        var allowed = graphGuard(player, reply.lineId(), reply.revision());
        var redacted = send.reply(DagLineView.emptyReply("stale"), null);
        if (reply.lineId() == null || !reply.hasTopology()) {
            send.control(send.reply(reply, null), allowed, redacted);
            return;
        }
        var busy = send.reply(reply.withoutTopology(GraphState.BUSY), null);
        try {
            if (!send.bulk(reply.lineId(), reply.revision(), DagGraphPages.reply(reply, null), allowed,
                    failure -> send.control(failure == Failure.BUSY ? busy : redacted, allowed, redacted))) {
                send.control(busy, allowed, redacted);
            }
        } catch (PagedWire.LimitExceeded tooLarge) {
            send.control(send.reply(reply.withoutTopology(GraphState.LIMIT), null), allowed, redacted);
        } catch (IllegalArgumentException malformed) {
            send.control(send.reply(reply.withoutTopology(GraphState.UNAVAILABLE), null), allowed, redacted);
        }
    }

    static CanvasEditNetwork.Result redacted(CanvasEditNetwork.Result result) {
        if (result.view().lineId() == null) return result;
        return new CanvasEditNetwork.Result(result.id(), DagLineView.emptyReply(
                "ok".equals(result.view().diagnostic()) ? "edit_applied_refresh" : "stale"), null, null);
    }

    public static void sendEdit(ServerPlayer player, CanvasEditNetwork.Result receipt) {
        var send = Delivery.create(player, Kind.EDIT, receipt.id());
        if (send == null) return;
        var reply = receipt.view();
        var authorized = graphGuard(player, reply.lineId(), reply.revision());
        if (reply.lineId() != null && reply.hasTopology()) {
            Batch one = null;
            try {
                one = DagGraphPages.singleReply(reply, receipt);
            } catch (RuntimeException requiresRead) {
                // The result stays true even when its graph needs a separate read.
            }
            if (one != null && send.now(reply.lineId(), reply.revision(), one, authorized)) return;
        }
        var compact = DagGraphPages.compactReceipt(receipt, reply.hasTopology() ? GraphState.PENDING : reply.graphState());
        var safe = redacted(receipt);
        send.control(send.reply(compact.view(), compact), authorized, send.reply(safe.view(), safe));
    }

    static boolean sendCompact(ServerPlayer player, Kind kind, UUID request, Batch batch) {
        var send = Delivery.create(player, kind, request);
        if (send == null) return false;
        var compact = new Control(batch.page(kind, send.sequence, send.dimension(), null, null, request, 0), GraphState.COMPLETE);
        return send.control(compact, NO_GRAPH, compact);
    }

    private record Delivery(ServerPlayer player, ServerLevel level, ServerGamePacketListenerImpl connection,
                            Outbox<ServerPlayer> outbox, Kind kind, UUID request, long sequence) {
        static Delivery create(ServerPlayer player, Kind kind, UUID request) {
            if (!LiveLineNetwork.supports(player, Page.ID)) return null;
            var level = player.serverLevel();
            var outbox = OUTBOXES.computeIfAbsent(level.getServer(), ignored -> new Outbox<>());
            return new Delivery(player, level, player.connection, outbox, kind, request, outbox.nextSequence());
        }

        int tick() { return level.getServer().getTickCount(); }
        String dimension() { return level.dimension().location().toString(); }
        boolean current() {
            return player.connection == connection && connection.getConnection().isConnected() && player.serverLevel() == level
                    && level.getServer().getPlayerList().getPlayer(player.getUUID()) == player;
        }
        boolean writable() { return connection.getConnection().channel().isWritable(); }
        void deliver(CustomPacketPayload payload) {
            PacketDistributor.sendToPlayer(player, payload);
        }

        boolean bulk(String line, UUID revision, Batch batch, BooleanSupplier allowed, Consumer<Failure> abort) {
            return bulk(line, revision, batch, allowed, null, () -> {}, abort);
        }

        boolean bulk(String line, UUID revision, Batch batch, BooleanSupplier allowed, IntFunction<PageGate> beforePage,
                     Runnable complete, Consumer<Failure> abort) {
            return outbox.offer(player, kind, line, revision, batch, tick(), () -> current() && allowed.getAsBoolean(),
                    this::writable, beforePage, i -> {
                        deliver(batch.page(kind, sequence, dimension(), line, revision, request, i));
                        if (i == batch.size() - 1) complete.run();
                    },
                    failure -> { if (current()) abort.accept(failure); });
        }

        boolean now(String line, UUID revision, Batch batch, BooleanSupplier allowed) {
            return outbox.sendOneNow(player, batch, tick(), () -> current() && allowed.getAsBoolean(), this::writable,
                    index -> deliver(batch.page(kind, sequence, dimension(), line, revision, request, index)));
        }

        Control live(LiveLineNetwork.Snapshot snap) {
            return new Control(DagGraphPages.live(snap).page(kind, sequence, dimension(), snap.lineId(), snap.graphRevision(),
                    request, 0), snap.graphState());
        }

        Control reply(DagNetwork.Reply reply, CanvasEditNetwork.Result receipt) {
            return new Control(DagGraphPages.reply(reply, receipt).page(kind, sequence, dimension(), reply.lineId(),
                    reply.revision(), request, 0), reply.graphState());
        }

        boolean control(Control packet, BooleanSupplier allowed, Control redacted) {
            boolean supported = LiveLineNetwork.supports(player, Control.ID);
            if (!supported && packet.graphState() != GraphState.COMPLETE) return false;
            return outbox.offerControl(player, kind, request, sequence, tick(), this::current, this::writable, () -> {
                var result = allowed.getAsBoolean() ? packet : redacted;
                deliver(supported ? result : result.page());
            });
        }
    }

    private static void receiveControl(Control control, IPayloadContext ctx) {
        var page = control.page();
        if (!expected(page, ctx)) return;
        try {
            var registries = ctx.player().registryAccess();
            switch (page.kind()) {
                case REGISTRAR -> {
                    if (inbox.acceptControl(control, clientTick) == PagedWire.Inbox.ControlAcceptance.ACCEPT) {
                        RegistrarNetwork.receive(List.of(page), registries);
                    }
                }
                case BLUEPRINT -> {
                    var value = BlueprintScanNetwork.decodePages(List.of(page), registries);
                    if (inbox.acceptControl(control, clientTick) == PagedWire.Inbox.ControlAcceptance.ACCEPT) {
                        BlueprintScanNetwork.receive(value);
                    }
                }
                default -> {
                    var result = DagGraphPages.decodeControl(control, registries);
                    publishControl(page, result, inbox.acceptControl(control, clientTick));
                }
            }
        } catch (RuntimeException malformed) {
            // A malformed publication never replaces the last confirmed view.
        }
    }

    private static boolean expected(Page page, IPayloadContext ctx) {
        if (clientConnection != ctx.connection() || !ctx.connection().isConnected()
                || !page.dimension().equals(ctx.player().level().dimension().location().toString())) return false;
        return switch (page.kind()) {
            case LIVE -> true;
            case READ -> DagNetwork.expectsRead(page.request(), page.line());
            case EDIT -> CanvasEditNetwork.expects(page.request(), page.line());
            case JUMP -> DagNetwork.expectsJump(page.request(), page.line());
            case REGISTRAR -> true;
            case BLUEPRINT -> BlueprintScanNetwork.expects(page.request(), page.line());
        };
    }

    private static void receive(Page page, IPayloadContext ctx) {
        if (!expected(page, ctx)) return;
        if (page.kind() == Kind.EDIT && page.total() == 1) {
            try {
                var result = DagGraphPages.decode(List.of(page), ctx.player().registryAccess());
                publishControl(page, result, inbox.acceptPublication(page, false, clientTick));
            } catch (RuntimeException malformed) {
                // Reject malformed single-page results before advancing edit state.
            }
            return;
        }
        var pages = inbox.accept(page, clientTick);
        if (pages == null) return;
        try {
            if (page.kind() == Kind.REGISTRAR) {
                RegistrarNetwork.receive(pages, ctx.player().registryAccess());
                return;
            }
            if (page.kind() == Kind.BLUEPRINT) {
                BlueprintScanNetwork.receive(BlueprintScanNetwork.decodePages(pages, ctx.player().registryAccess()));
                return;
            }
            publish(page, DagGraphPages.decode(pages, ctx.player().registryAccess()));
        } catch (RuntimeException malformed) {
            // A malformed complete batch never replaces the last confirmed view.
        }
    }

    private static void publishControl(Page page, DagGraphPages.Decoded result, PagedWire.Inbox.ControlAcceptance accepted) {
        if (accepted == PagedWire.Inbox.ControlAcceptance.ACCEPT) publish(page, result);
        else if (accepted == PagedWire.Inbox.ControlAcceptance.STALE) {
            // Delivery of a confirmed outcome does not reauthorize an older graph.
            if (page.kind() == Kind.EDIT) CanvasEditNetwork.receive(redacted(result.receipt()));
            else if (page.kind() == Kind.READ) DagNetwork.receiveRead(DagLineView.emptyReply("stale"));
            else if (page.kind() == Kind.JUMP) DagNetwork.receiveJump(page.request(), DagLineView.emptyReply("stale"));
        }
    }

    private static void publish(Page page, DagGraphPages.Decoded result) {
        switch (page.kind()) {
            case LIVE -> LiveLineNetwork.receive(result.live());
            case READ -> DagNetwork.receiveRead(result.reply());
            case EDIT -> CanvasEditNetwork.receive(result.receipt());
            case JUMP -> DagNetwork.receiveJump(page.request(), result.reply());
            default -> { }
        }
    }

    public static void cancel(Kind kind) { inbox.cancel(kind); }
    public static boolean inProgress(Kind kind) { return inbox.pending(kind); }

    public static void clientTick() { inbox.expire(++clientTick); }

    public static void clientConnection(Connection connection) {
        if (clientConnection == connection) return;
        clientConnection = connection;
        inbox = new PagedWire.Inbox();
    }

    public static void clearClient() {
        // Keep sequence watermarks across a screen or dimension change on the same connection.
        for (var kind : Kind.values()) inbox.cancel(kind);
        if (clientConnection != null && !clientConnection.isConnected()) {
            clientConnection(null);
        }
    }

    @SubscribeEvent
    public static void tick(ServerTickEvent.Post event) {
        var server = event.getServer();
        GraphWorkQueue.tick(server);
        var outbox = OUTBOXES.get(server);
        int tick = server.getTickCount();
        Outbox.Maintenance<ServerPlayer> maintenance = (player, line, units, operation) -> {
            try (var work = GraphWorkQueue.budget(server).work(
                    GraphWorkQueue.context(player.serverLevel(), player.getUUID(), line))) {
                if (!work.maintenance(units)) return false;
                operation.run();
                return true;
            }
        };
        if ((tick & 1) == 0) BlueprintUploads.expire(server, tick, maintenance);
        if (outbox != null) outbox.pump(tick, maintenance);
        if ((tick & 1) != 0) BlueprintUploads.expire(server, tick, maintenance);
    }

    @SubscribeEvent
    public static void stopped(ServerStoppedEvent event) {
        OUTBOXES.remove(event.getServer());
        BlueprintUploads.stop(event.getServer());
        GraphWorkQueue.stop(event.getServer());
        LiveLineNetwork.stopRefreshes(event.getServer());
    }

    @SubscribeEvent
    public static void logout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) drop(player);
    }

    @SubscribeEvent
    public static void cloned(PlayerEvent.Clone event) {
        if (event.getOriginal() instanceof ServerPlayer player) drop(player);
    }

    @SubscribeEvent
    public static void changedDimension(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) drop(player);
    }

    private static void drop(ServerPlayer player) {
        var outbox = OUTBOXES.get(player.serverLevel().getServer());
        if (outbox != null) outbox.drop(player);
        BlueprintUploads.drop(player);
        GraphWorkQueue.drop(player);
        LiveLineNetwork.dropRefresh(player);
    }

    static final class Outbox<P> {
        private static final int MAX_COST = 48 * 1024 * 1024, MAX_PER_PLAYER = 12 * 1024 * 1024;
        private static final int MAX_CONTROL_PENDING_PER_GROUP = 128, MAX_REPLIES_PER_PLAYER = 8;
        private static final int CONTROL_PER_PLAYER_TICK = 2, CONTROL_PER_SERVER_TICK = 16;
        private final LinkedHashMap<Key<P>, Transfer> pending = new LinkedHashMap<>();
        private final LinkedHashMap<ControlKey<P>, Notice> controls = new LinkedHashMap<>();
        private final Map<P, Integer> sent = new HashMap<>();
        private final Map<P, Integer> controlSent = new HashMap<>();
        private long sequence;
        private int cost, tick, totalSent, totalControlSent;

        interface Maintenance<P> {
            boolean run(P owner, String line, int units, Runnable operation);
        }

        long nextSequence() { return ++sequence; }

        boolean current(P player, Kind kind, String line, UUID revision) {
            var transfer = pending.get(new Key<>(player, kind));
            return transfer != null && Objects.equals(line, transfer.line) && Objects.equals(revision, transfer.revision)
                    && transfer.authorized.getAsBoolean();
        }

        boolean offer(P player, Kind kind, String line, UUID revision, Batch batch, int now,
                      BooleanSupplier authorized, BooleanSupplier writable, IntConsumer send) {
            return offer(player, kind, line, revision, batch, now, authorized, writable, send, ignored -> {});
        }

        boolean offer(P player, Kind kind, String line, UUID revision, Batch batch, int now,
                      BooleanSupplier authorized, BooleanSupplier writable, IntConsumer send, Consumer<Failure> abort) {
            return offer(player, kind, line, revision, batch, now, authorized, writable, null, send, abort);
        }

        boolean offer(P player, Kind kind, String line, UUID revision, Batch batch, int now, BooleanSupplier authorized,
                      BooleanSupplier writable, IntFunction<PageGate> beforePage, IntConsumer send, Consumer<Failure> abort) {
            var key = new Key<>(player, kind);
            remove(key);
            if (!authorized.getAsBoolean()) return false;
            startTick(now);
            var transfer = new Transfer(line, revision, batch, now, authorized, writable, beforePage, send, abort);
            // Guarded pages always use the metered pump, including their first page.
            boolean immediate = beforePage == null && pending.isEmpty() && canSend(player, transfer);
            if (transfer.pages == 1 && immediate) {
                sendOne(player, transfer);
                return true;
            }
            if (pending.size() >= MAX_PENDING || transfer.cost > MAX_COST - cost
                    || transfer.cost > MAX_PER_PLAYER - playerCost(player)) return false;
            if (immediate) sendOne(player, transfer);
            pending.put(key, transfer);
            cost += transfer.cost;
            return true;
        }

        boolean sendOneNow(P player, Batch batch, int now, BooleanSupplier authorized, BooleanSupplier writable, IntConsumer send) {
            startTick(now);
            if (batch.size() != 1 || !pending.isEmpty() || !authorized.getAsBoolean()) return false;
            var transfer = new Transfer(null, null, batch, now, authorized, writable, null, send, ignored -> {});
            if (!canSend(player, transfer)) return false;
            sendOne(player, transfer);
            return true;
        }

        boolean offerControl(P player, Kind kind, UUID request, long sequence, int now,
                             BooleanSupplier current, BooleanSupplier writable, Runnable send) {
            if (!current.getAsBoolean()) return false;
            startTick(now);
            var key = new ControlKey<>(player, kind, request);
            var previous = controls.get(key);
            if (previous != null && previous.sequence > sequence) return false;
            if (previous == null) {
                // A full reply queue must still leave room for the coalesced per-player live status.
                boolean live = kind == Kind.LIVE;
                if (controls.keySet().stream().filter(k -> (k.kind == Kind.LIVE) == live).count() >= MAX_CONTROL_PENDING_PER_GROUP
                        || !live && controls.keySet().stream().filter(k -> k.kind != Kind.LIVE && k.player.equals(player))
                            .count() >= MAX_REPLIES_PER_PLAYER) return false;
            }
            var notice = new Notice(sequence, now, current, writable, send);
            if ((controls.isEmpty() || previous != null) && canSendControl(player, notice)) {
                controls.remove(key);
                sendControl(player, notice);
            } else controls.put(key, notice);
            return true;
        }

        void pump(int now) {
            pump(now, (owner, line, units, operation) -> {
                operation.run();
                return true;
            });
        }

        void pump(int now, Maintenance<P> maintenance) {
            startTick(now);
            // Compact corrective receipts retain their separately bounded lane regardless of bulk maintenance.
            for (var key : new ArrayList<>(controls.keySet())) {
                var notice = controls.get(key);
                if (notice == null) continue;
                if (now - notice.created >= IDLE_TICKS || !notice.current.getAsBoolean()) controls.remove(key);
                else if (canSendControl(key.player, notice)) {
                    controls.remove(key);
                    sendControl(key.player, notice);
                }
            }
            for (int round = 0; round < PER_PLAYER_TICK; round++) {
                int sentBefore = totalSent;
                int visits = pending.size();
                for (int i = 0; i < visits && totalSent < PER_SERVER_TICK && !pending.isEmpty(); i++) {
                    var entry = pending.firstEntry();
                    var key = entry.getKey();
                    var transfer = entry.getValue();
                    if (!maintenance.run(key.player, transfer.line, transfer.batch.maintenanceUnits(transfer.next),
                            () -> pumpTransfer(key, transfer, now))) return;
                }
                if (sentBefore == totalSent) break;
            }
        }

        private void pumpTransfer(Key<P> key, Transfer transfer, int now) {
            boolean authorized = transfer.authorized.getAsBoolean();
            if (pending.get(key) != transfer) return; // Authorization hooks can revoke or replace a queued view.
            if (!authorized || now - transfer.last >= IDLE_TICKS
                    || now - transfer.created >= PagedWire.hardTicks(transfer.pages)) {
                remove(key);
                transfer.abort.accept(authorized ? Failure.BUSY : Failure.STALE);
                return;
            }
            pending.putLast(key, transfer);
            if (canSend(key.player, transfer)) {
                if (transfer.beforePage != null) {
                    var gate = transfer.beforePage.apply(transfer.next);
                    if (pending.get(key) != transfer) return;
                    if (gate == PageGate.REVOKED) {
                        remove(key);
                        transfer.abort.accept(Failure.REVOKED);
                    }
                    if (gate != PageGate.SEND) return;
                }
                try {
                    sendOne(key.player, transfer);
                } finally {
                    if (transfer.next == transfer.pages && pending.get(key) == transfer) remove(key);
                }
            }
        }

        void drop(P player) {
            for (var kind : Kind.values()) remove(new Key<>(player, kind));
            controls.keySet().removeIf(key -> key.player.equals(player));
            sent.remove(player);
            controlSent.remove(player);
        }

        private int playerCost(P player) {
            int result = 0;
            for (var kind : Kind.values()) {
                var transfer = pending.get(new Key<>(player, kind));
                if (transfer != null) result += transfer.cost;
            }
            return result;
        }

        private void remove(Key<P> key) {
            var transfer = pending.remove(key);
            if (transfer != null) cost -= transfer.cost;
        }

        private boolean canSend(P player, Transfer transfer) {
            return totalSent < PER_SERVER_TICK && sent.getOrDefault(player, 0) < PER_PLAYER_TICK
                    && transfer.writable.getAsBoolean();
        }

        private void sendOne(P player, Transfer transfer) {
            totalSent++;
            sent.merge(player, 1, Integer::sum);
            transfer.last = tick;
            transfer.send.accept(transfer.next++);
        }

        private boolean canSendControl(P player, Notice notice) {
            return totalControlSent < CONTROL_PER_SERVER_TICK && controlSent.getOrDefault(player, 0) < CONTROL_PER_PLAYER_TICK
                    && notice.writable.getAsBoolean();
        }

        private void sendControl(P player, Notice notice) {
            totalControlSent++;
            controlSent.merge(player, 1, Integer::sum);
            notice.send.run();
        }

        private void startTick(int now) {
            if (tick == now) return;
            tick = now;
            totalSent = 0;
            totalControlSent = 0;
            sent.clear();
            controlSent.clear();
        }

        private record Key<P>(P player, Kind kind) {}
        private record ControlKey<P>(P player, Kind kind, UUID request) {}
        private record Notice(long sequence, int created, BooleanSupplier current, BooleanSupplier writable, Runnable send) {}
        private static final class Transfer {
            final String line;
            final UUID revision;
            final Batch batch;
            final int pages, cost, created;
            final BooleanSupplier authorized, writable;
            final IntFunction<PageGate> beforePage;
            final IntConsumer send;
            final Consumer<Failure> abort;
            int next, last;

            Transfer(String line, UUID revision, Batch batch, int created,
                     BooleanSupplier authorized, BooleanSupplier writable, IntFunction<PageGate> beforePage,
                     IntConsumer send, Consumer<Failure> abort) {
                this.line = line;
                this.revision = revision;
                this.batch = batch;
                this.pages = batch.size();
                this.cost = batch.cost();
                this.created = last = created;
                this.authorized = authorized;
                this.writable = writable;
                this.beforePage = beforePage;
                this.send = send;
                this.abort = abort;
            }
        }
    }
}
