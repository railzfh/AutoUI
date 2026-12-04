package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.PagedWire.Batch;
import dev.autoui.logistics.PagedWire.Kind;
import dev.autoui.logistics.PagedWire.Page;
import dev.autoui.logistics.productivity.CanvasEditNetwork;
import dev.autoui.logistics.registry.RegistrarNetwork;
import net.minecraft.network.Connection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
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
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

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
        if (!LiveLineNetwork.supports(player, Page.ID) || !authorized.getAsBoolean()) return false;
        var level = player.serverLevel();
        var dimension = level.dimension().location().toString();
        var server = level.getServer();
        var connection = player.connection;
        var outbox = OUTBOXES.computeIfAbsent(server, ignored -> new Outbox<>());
        long sequence = outbox.nextSequence();
        return outbox.offer(player, kind, line, revision, batch, server.getTickCount(),
                () -> player.connection == connection && connection.getConnection().isConnected()
                        && player.serverLevel() == level && server.getPlayerList().getPlayer(player.getUUID()) == player
                        && authorized.getAsBoolean(),
                () -> connection.getConnection().channel().isWritable(),
                index -> PacketDistributor.sendToPlayer(player,
                        batch.page(kind, sequence, dimension, line, revision, request, index)));
    }

    static boolean sendReply(ServerPlayer player, Kind kind, UUID request, DagNetwork.Reply reply) {
        try {
            return send(player, kind, reply.lineId(), reply.revision(), request,
                    graphGuard(player, reply.lineId(), reply.revision()), DagGraphPages.reply(reply, null));
        } catch (IllegalArgumentException tooLarge) {
            return sendReplyFailure(player, kind, request);
        }
    }

    private static boolean sendReplyFailure(ServerPlayer player, Kind kind, UUID request) {
        return send(player, kind, null, null, request, NO_GRAPH, DagGraphPages.reply(DagLineView.emptyReply("limit"), null));
    }

    public static void sendEdit(ServerPlayer player, CanvasEditNetwork.Result receipt) {
        var reply = receipt.view();
        try {
            send(player, Kind.EDIT, reply.lineId(), reply.revision(), receipt.id(),
                    graphGuard(player, reply.lineId(), reply.revision()), DagGraphPages.reply(reply, receipt));
        } catch (IllegalArgumentException tooLarge) {
            var failed = new CanvasEditNetwork.Result(receipt.id(), DagLineView.emptyReply("limit"), null, null);
            send(player, Kind.EDIT, null, null, receipt.id(), NO_GRAPH, DagGraphPages.reply(failed.view(), failed));
        }
    }

    private static void receive(Page page, IPayloadContext ctx) {
        if (clientConnection != ctx.connection() || !ctx.connection().isConnected()
                || !page.dimension().equals(ctx.player().level().dimension().location().toString())) return;
        boolean expected = switch (page.kind()) {
            case LIVE -> true;
            case READ -> DagNetwork.expectsRead(page.request(), page.line());
            case EDIT -> CanvasEditNetwork.expects(page.request(), page.line());
            case JUMP -> DagNetwork.expectsJump(page.request(), page.line());
            case REGISTRAR -> true;
            case BLUEPRINT -> BlueprintScanNetwork.expects(page.request(), page.line());
        };
        if (!expected) return;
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
            var result = DagGraphPages.decode(pages, ctx.player().registryAccess());
            switch (page.kind()) {
                case LIVE -> LiveLineNetwork.receive(result.live());
                case READ -> DagNetwork.receiveRead(result.reply());
                case EDIT -> CanvasEditNetwork.receive(result.receipt());
                case JUMP -> DagNetwork.receiveJump(page.request(), result.reply());
                default -> { }
            }
        } catch (RuntimeException malformed) {
            // A malformed complete batch never replaces the last confirmed view.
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
        var outbox = OUTBOXES.get(server);
        if (outbox != null) outbox.pump(server.getTickCount());
        BlueprintUploads.expire(server, server.getTickCount());
    }

    @SubscribeEvent
    public static void stopped(ServerStoppedEvent event) {
        OUTBOXES.remove(event.getServer());
        BlueprintUploads.stop(event.getServer());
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
    }

    static final class Outbox<P> {
        private static final int MAX_PENDING = 128, MAX_COST = 48 * 1024 * 1024, MAX_PER_PLAYER = 12 * 1024 * 1024;
        private static final int PER_PLAYER_TICK = 2, PER_SERVER_TICK = 16;
        private final LinkedHashMap<Key<P>, Transfer> pending = new LinkedHashMap<>();
        private final Map<P, Integer> sent = new HashMap<>();
        private long sequence;
        private int cost, tick, totalSent;

        long nextSequence() { return ++sequence; }

        boolean current(P player, Kind kind, String line, UUID revision) {
            var transfer = pending.get(new Key<>(player, kind));
            return transfer != null && Objects.equals(line, transfer.line) && Objects.equals(revision, transfer.revision)
                    && transfer.authorized.getAsBoolean();
        }

        boolean offer(P player, Kind kind, String line, UUID revision, Batch batch, int now,
                      BooleanSupplier authorized, BooleanSupplier writable, IntConsumer send) {
            var key = new Key<>(player, kind);
            remove(key);
            if (!authorized.getAsBoolean()) return false;
            startTick(now);
            var transfer = new Transfer(line, revision, batch.size(), batch.cost(), now, authorized, writable, send);
            if (transfer.pages == 1 && canSend(player, transfer)) {
                sendOne(player, transfer);
                return true;
            }
            if (pending.size() >= MAX_PENDING || transfer.cost > MAX_COST - cost
                    || transfer.cost > MAX_PER_PLAYER - playerCost(player)) return false;
            if (canSend(player, transfer)) sendOne(player, transfer);
            pending.put(key, transfer);
            cost += transfer.cost;
            return true;
        }

        void pump(int now) {
            startTick(now);
            for (int round = 0; round < PER_PLAYER_TICK; round++) {
                for (var key : new ArrayList<>(pending.keySet())) {
                    var transfer = pending.get(key);
                    if (now - transfer.created >= PagedWire.TTL_TICKS || !transfer.authorized.getAsBoolean()) {
                        remove(key);
                    } else if (canSend(key.player, transfer)) {
                        sendOne(key.player, transfer);
                        remove(key);
                        if (transfer.next < transfer.pages) {
                            pending.put(key, transfer);
                            cost += transfer.cost;
                        }
                    }
                }
            }
        }

        void drop(P player) {
            for (var kind : Kind.values()) remove(new Key<>(player, kind));
            sent.remove(player);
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
            transfer.send.accept(transfer.next++);
        }

        private void startTick(int now) {
            if (tick == now) return;
            tick = now;
            totalSent = 0;
            sent.clear();
        }

        private record Key<P>(P player, Kind kind) {}
        private static final class Transfer {
            final String line;
            final UUID revision;
            final int pages, cost, created;
            final BooleanSupplier authorized, writable;
            final IntConsumer send;
            int next;

            Transfer(String line, UUID revision, int pages, int cost, int created,
                     BooleanSupplier authorized, BooleanSupplier writable, IntConsumer send) {
                this.line = line;
                this.revision = revision;
                this.pages = pages;
                this.cost = cost;
                this.created = created;
                this.authorized = authorized;
                this.writable = writable;
                this.send = send;
            }
        }
    }
}
