package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.media.MediaLinkService;
import dev.autoui.logistics.media.MediaSnapshot;
import dev.autoui.logistics.profiling.LineTimingSnapshot;
import dev.autoui.logistics.telemetry.LineTelemetry.RateSnapshot;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

@EventBusSubscriber(modid = AutoUi.ID)
public final class LiveLineNetwork {
    private static final String PROTOCOL = "18";
    static final int MAX_LINE_ID_LENGTH = 24;
    private static final Pattern LINE_ID = Pattern.compile("line-[1-9][0-9]{0,18}");

    private LiveLineNetwork() {}

    static ResourceLocation channel(String name) {
        return ResourceLocation.fromNamespaceAndPath(AutoUi.ID, name + "_v" + PROTOCOL);
    }

    static boolean validLineId(String line) {
        return line != null && LINE_ID.matcher(line).matches();
    }

    public enum Action { SYNC, START, STOP, RECOVER, PREV_LINE, NEXT_LINE, CREATE_LINE, DELETE_LINE, TOGGLE_AUTO_RESUME }
    public enum BlockingReason {
        NONE, UNAUTHORIZED, CONTROLLER_REQUIRED, EMPTY_GRAPH, INVALID_GRAPH, NO_ENABLED_EDGE,
        UNLOADED, MISSING, INACCESSIBLE, EDGE_FAULT
    }
    public enum MediaAction { BIND_SOURCE, BIND_TARGET, CLEAR, START, STOP, SET_HELD_FILTER, CLEAR_FILTER }

    public record MediaRequest(MediaKind kind, MediaAction action, String expectedLine) implements CustomPacketPayload {
        public static final Type<MediaRequest> ID = new Type<>(channel("line_media"));
        static final StreamCodec<FriendlyByteBuf, MediaRequest> CODEC = StreamCodec.of(
                (buf, request) -> {
                    if (!request.valid()) throw new IllegalArgumentException("Invalid media request");
                    buf.writeEnum(request.kind()).writeEnum(request.action()).writeUtf(request.expectedLine(), MAX_LINE_ID_LENGTH);
                }, buf -> {
                    var request = new MediaRequest(MediaSnapshot.readEnum(buf, MediaKind.values()),
                            MediaSnapshot.readEnum(buf, MediaAction.values()), buf.readUtf(MAX_LINE_ID_LENGTH));
                    if (!request.valid()) throw new DecoderException("Invalid media request");
                    return request;
                });

        public boolean valid() {
            return kind != null && action != null && validLineId(expectedLine)
                    && (kind == MediaKind.FLUID || action != MediaAction.SET_HELD_FILTER && action != MediaAction.CLEAR_FILTER);
        }

        @Override public Type<MediaRequest> type() { return ID; }
    }

    public record MediaReply(MediaKind kind, MediaLinkService.Edit edit) implements CustomPacketPayload {
        private static final Type<MediaReply> ID = new Type<>(channel("line_media_reply"));
        static final StreamCodec<FriendlyByteBuf, MediaReply> CODEC = StreamCodec.of(
                (buf, reply) -> buf.writeEnum(reply.kind()).writeEnum(reply.edit()),
                buf -> new MediaReply(MediaSnapshot.readEnum(buf, MediaKind.values()),
                        MediaSnapshot.readEnum(buf, MediaLinkService.Edit.values())));

        public String feedbackKey() {
            var key = edit.name().toLowerCase(Locale.ROOT);
            return edit == MediaLinkService.Edit.CONTROLLER_RANGE || edit == MediaLinkService.Edit.CONTROLLER_REQUIRED ? key : "media." + key;
        }

        @Override public Type<MediaReply> type() { return ID; }
    }

    public record LineSelection(String id, String name, int index, int count, boolean canDelete) {
        public static final int MAX_NAME_LENGTH = 32;
        private static final Pattern EDGE_SPACE = Pattern.compile("\\A\\s+|\\s+\\z", Pattern.UNICODE_CHARACTER_CLASS);
        public enum NameValidity { VALID, EMPTY, INVALID }

        public boolean canCreate() { return count < LiveLineData.MAX_LINES; }

        public static NameValidity validateDraft(String value) {
            if (value.length() > MAX_NAME_LENGTH || !value.codePoints().allMatch(LineSelection::nameCharacter)) {
                return NameValidity.INVALID;
            }
            return EDGE_SPACE.matcher(value).replaceAll("").isEmpty() ? NameValidity.EMPTY : NameValidity.VALID;
        }

        public static String cleanName(String value) {
            var text = new StringBuilder();
            value.codePoints().filter(LineSelection::nameCharacter).forEach(text::appendCodePoint);
            var name = EDGE_SPACE.matcher(text).replaceAll("");
            if (name.length() <= MAX_NAME_LENGTH) return name;
            int end = Character.isHighSurrogate(name.charAt(MAX_NAME_LENGTH - 1)) ? MAX_NAME_LENGTH - 1 : MAX_NAME_LENGTH;
            return EDGE_SPACE.matcher(name.substring(0, end)).replaceAll("");
        }

        private static boolean nameCharacter(int cp) {
            return !Character.isISOControl(cp) && cp != '\u00a7' && switch (Character.getType(cp)) {
                case Character.FORMAT, Character.SURROGATE, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> false;
                default -> true;
            };
        }
    }

    public record LineOverview(String id, String name, boolean running, boolean hasFault, double outputPerMin,
                               LineTimingSnapshot timing) {}

    static final StreamCodec<FriendlyByteBuf, LineTimingSnapshot> TIMING_CODEC = StreamCodec.of(
            (buf, timing) -> {
                buf.writeVarLong(timing.samples());
                if (!timing.sampled()) return;
                buf.writeVarLong(timing.lastMicros());
                buf.writeDouble(timing.avgMicros());
                buf.writeVarLong(timing.p95Micros()).writeVarLong(timing.maxMicros());
                buf.writeDouble(timing.tickBudgetPercent());
            }, buf -> {
                long samples = buf.readVarLong();
                if (samples == 0) return LineTimingSnapshot.EMPTY;
                if (samples < 0) throw new DecoderException("Negative timing sample count");
                long last = buf.readVarLong();
                double avg = buf.readDouble();
                long p95 = buf.readVarLong(), max = buf.readVarLong();
                double percent = buf.readDouble();
                if (last < 0 || p95 < 0 || last > max || p95 > max || !validRate(avg) || !validRate(percent)) {
                    throw new DecoderException("Invalid line timing");
                }
                return new LineTimingSnapshot(samples, last, avg, p95, max, percent);
            });

    public record Request(Action action, String lineId) implements CustomPacketPayload {
        public static final Type<Request> ID = new Type<>(channel("line_request"));
        static final StreamCodec<FriendlyByteBuf, Request> CODEC = StreamCodec.of(
                (buf, req) -> {
                    if (!req.valid()) throw new IllegalArgumentException("Invalid line request");
                    buf.writeEnum(req.action());
                    writeLineId(buf, req.lineId());
                }, buf -> {
                    var req = new Request(Action.values()[DagNetwork.readRange(buf, 0, Action.values().length - 1, "line action")],
                            readLineId(buf));
                    if (!req.valid()) throw new DecoderException("Invalid line request");
                    return req;
                });

        private boolean valid() {
            return action != null && (validLineId(lineId) || action == Action.SYNC && lineId == null);
        }

        @Override public Type<Request> type() { return ID; }
    }

    public record RenameLineRequest(String lineId, String name) implements CustomPacketPayload {
        private static final int MAX_REQUEST_NAME_LENGTH = 128;
        public static final Type<RenameLineRequest> ID = new Type<>(channel("rename_line"));
        static final StreamCodec<FriendlyByteBuf, RenameLineRequest> CODEC =
                StreamCodec.of((buf, req) -> {
                    writeLineId(buf, req.lineId());
                    buf.writeUtf(req.name(), MAX_REQUEST_NAME_LENGTH);
                }, buf -> new RenameLineRequest(readLineId(buf), buf.readUtf(MAX_REQUEST_NAME_LENGTH)));

        @Override public Type<RenameLineRequest> type() { return ID; }
    }

    public record SelectLineRequest(String lineId) implements CustomPacketPayload {
        public static final Type<SelectLineRequest> ID = new Type<>(channel("select_line"));
        static final StreamCodec<FriendlyByteBuf, SelectLineRequest> CODEC =
                StreamCodec.of((buf, req) -> writeLineId(buf, req.lineId()), buf -> new SelectLineRequest(readLineId(buf)));

        @Override public Type<SelectLineRequest> type() { return ID; }
    }

    public record OpenConsolePayload() implements CustomPacketPayload {
        public static final Type<OpenConsolePayload> ID = new Type<>(channel("open_console"));
        static final StreamCodec<FriendlyByteBuf, OpenConsolePayload> CODEC = StreamCodec.unit(new OpenConsolePayload());

        @Override public Type<OpenConsolePayload> type() { return ID; }
    }

    public record Snapshot(LineSelection selection, boolean running, boolean runnable, BlockingReason blockingReason,
                           int blockedNode, int blockedEdge, List<NodeView> nodes, List<EdgeView> edges, int pending,
                           RateSnapshot rates, List<LineOverview> overview, MediaSnapshot media, BlockPos controllerPos,
                           boolean controllerAvailable, boolean autoResume, boolean resumePending) implements CustomPacketPayload {
        public static final Type<Snapshot> ID = new Type<>(channel("line_snapshot"));
        static final StreamCodec<FriendlyByteBuf, Snapshot> CODEC = StreamCodec.of(Snapshot::encode, Snapshot::decode);

        public Snapshot {
            nodes = List.copyOf(nodes);
            edges = List.copyOf(edges);
            overview = List.copyOf(overview);
        }

        static Snapshot empty(BlockingReason reason, BlockPos controllerPos) {
            return new Snapshot(null, false, false, reason, -1, -1, List.of(), List.of(), 0, RateSnapshot.EMPTY,
                    List.of(), MediaSnapshot.EMPTY, controllerPos, false, false, false);
        }

        public String lineId() { return selection == null ? null : selection.id(); }
        public boolean canStop() { return running || resumePending; }
        public LineTimingSnapshot timing() {
            return selection == null ? LineTimingSnapshot.EMPTY : overview.get(selection.index()).timing();
        }

        @Override public Type<Snapshot> type() { return ID; }

        private static void encode(FriendlyByteBuf buf, Snapshot snap) {
            snap.validate();
            writeLineId(buf, snap.lineId());
            if (snap.selection != null) {
                buf.writeUtf(snap.selection.name(), LineSelection.MAX_NAME_LENGTH)
                        .writeVarInt(snap.selection.index()).writeVarInt(snap.selection.count()).writeBoolean(snap.selection.canDelete());
            }
            buf.writeBoolean(snap.running).writeBoolean(snap.runnable).writeEnum(snap.blockingReason)
                    .writeVarInt(snap.blockedNode).writeVarInt(snap.blockedEdge);
            DagNetwork.writeTopology(buf, snap.nodes, snap.edges);
            buf.writeVarInt(snap.pending).writeDouble(snap.rates.feedPerMin()).writeDouble(snap.rates.outputPerMin())
                    .writeVarInt(snap.rates.idleTicks()).writeVarInt(snap.overview.size());
            for (var line : snap.overview) {
                buf.writeUtf(line.id(), MAX_LINE_ID_LENGTH).writeUtf(line.name(), LineSelection.MAX_NAME_LENGTH)
                        .writeBoolean(line.running()).writeBoolean(line.hasFault()).writeDouble(line.outputPerMin());
                TIMING_CODEC.encode(buf, line.timing());
            }
            snap.media.write(buf);
            buf.writeNullable(snap.controllerPos, (buffer, pos) -> buffer.writeBlockPos(pos));
            buf.writeBoolean(snap.controllerAvailable).writeBoolean(snap.autoResume).writeBoolean(snap.resumePending);
        }

        private static Snapshot decode(FriendlyByteBuf buf) {
            var id = readLineId(buf);
            var selection = id == null ? null : new LineSelection(id, buf.readUtf(LineSelection.MAX_NAME_LENGTH),
                    buf.readVarInt(), buf.readVarInt(), buf.readBoolean());
            boolean running = buf.readBoolean(), runnable = buf.readBoolean();
            var reasons = BlockingReason.values();
            var reason = reasons[DagNetwork.readRange(buf, 0, reasons.length - 1, "line blocking reason")];
            int node = buf.readVarInt(), edge = buf.readVarInt();
            var topology = DagNetwork.readTopology(buf);
            int pending = buf.readVarInt();
            var rates = new RateSnapshot(buf.readDouble(), buf.readDouble(), buf.readVarInt());
            int count = DagNetwork.readRange(buf, 0, LiveLineData.MAX_LINES, "line overview count");
            var lines = new ArrayList<LineOverview>(count);
            for (int i = 0; i < count; i++) {
                lines.add(new LineOverview(buf.readUtf(MAX_LINE_ID_LENGTH), buf.readUtf(LineSelection.MAX_NAME_LENGTH),
                        buf.readBoolean(), buf.readBoolean(), buf.readDouble(), TIMING_CODEC.decode(buf)));
            }
            var snap = new Snapshot(selection, running, runnable, reason, node, edge, topology.nodes(), topology.edges(),
                    pending, rates, lines, MediaSnapshot.read(buf), buf.readNullable(buffer -> buffer.readBlockPos()),
                    buf.readBoolean(), buf.readBoolean(), buf.readBoolean());
            try {
                snap.validate();
            } catch (IllegalArgumentException invalid) {
                throw new DecoderException("Invalid line snapshot", invalid);
            }
            return snap;
        }

        private void validate() {
            if (blockingReason == null || runnable != (blockingReason == BlockingReason.NONE)
                    || runnable && (blockedNode != -1 || blockedEdge != -1)
                    || blockedNode != -1 && nodes.stream().noneMatch(node -> node.id() == blockedNode)
                    || blockedEdge != -1 && edges.stream().noneMatch(edge -> edge.id() == blockedEdge)
                    || pending < 0 || !validRate(rates.feedPerMin()) || !validRate(rates.outputPerMin()) || rates.idleTicks() < -1
                    || controllerAvailable && controllerPos == null || resumePending && (!autoResume || running)) {
                throw new IllegalArgumentException("Invalid line snapshot state");
            }
            if (selection == null) {
                if (running || runnable || autoResume || pending != 0 || !overview.isEmpty() || !nodes.isEmpty() || !edges.isEmpty()) {
                    throw new IllegalArgumentException("Line state without a selection");
                }
                return;
            }
            int index = selection.index();
            if (index < 0 || index >= selection.count() || selection.count() > LiveLineData.MAX_LINES
                    || selection.count() != overview.size() || selection.canDelete() && selection.count() < 2
                    || !overview.get(index).id().equals(selection.id()) || !overview.get(index).name().equals(selection.name())) {
                throw new IllegalArgumentException("Invalid active line selection");
            }
            var ids = new HashSet<String>();
            for (var line : overview) {
                if (!validLineId(line.id()) || !ids.add(line.id())
                        || LineSelection.validateDraft(line.name()) != LineSelection.NameValidity.VALID || !validRate(line.outputPerMin())) {
                    throw new IllegalArgumentException("Invalid line overview entry");
                }
            }
        }
    }

    private static boolean validRate(double value) { return Double.isFinite(value) && value >= 0; }

    static void writeLineId(FriendlyByteBuf buf, String id) {
        if (id != null && !validLineId(id)) throw new IllegalArgumentException("Invalid line id");
        buf.writeBoolean(id != null);
        if (id != null) buf.writeUtf(id, MAX_LINE_ID_LENGTH);
    }

    static String readLineId(FriendlyByteBuf buf) {
        if (!buf.readBoolean()) return null;
        var id = buf.readUtf(MAX_LINE_ID_LENGTH);
        if (!validLineId(id)) throw new DecoderException("Invalid line id");
        return id;
    }

    private static Snapshot lastSnapshot;
    private static MediaReply lastMediaReply;
    private static boolean openConsoleRequested;

    public static Snapshot snapshot() { return lastSnapshot; }

    public static void clearSnapshot() {
        lastSnapshot = null;
        lastMediaReply = null;
        openConsoleRequested = false;
    }

    public static MediaReply takeMediaReply() {
        var reply = lastMediaReply;
        lastMediaReply = null;
        return reply;
    }

    public static boolean takeOpenConsoleRequest() {
        boolean requested = openConsoleRequested;
        openConsoleRequested = false;
        return requested;
    }

    @SubscribeEvent
    public static void register(RegisterPayloadHandlersEvent event) {
        var registrar = event.registrar(PROTOCOL).optional();
        DagNetwork.register(registrar);
        registrar.playToServer(Request.ID, Request.CODEC, (req, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player) LiveLineService.handle(player, req.action(), req.lineId());
        });
        registrar.playToClient(Snapshot.ID, Snapshot.CODEC, (snap, ctx) -> {
            if (lastSnapshot != null && !Objects.equals(lastSnapshot.lineId(), snap.lineId())) clearSnapshot();
            lastSnapshot = snap;
        });
        registrar.playToClient(OpenConsolePayload.ID, OpenConsolePayload.CODEC, (payload, ctx) -> openConsoleRequested = true);
        registrar.playToServer(RenameLineRequest.ID, RenameLineRequest.CODEC, (req, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player) LiveLineService.handleRename(player, req.lineId(), req.name());
        });
        registrar.playToServer(SelectLineRequest.ID, SelectLineRequest.CODEC, (req, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player) LiveLineService.handleSelect(player, req.lineId());
        });
        registrar.playToServer(MediaRequest.ID, MediaRequest.CODEC, (req, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player && LiveLineService.acceptRequest(player, false)) {
                var reply = new MediaReply(req.kind(), MediaLinkService.apply(player, req));
                var owned = LiveLineData.get(player.serverLevel()).editLines(player.getUUID());
                LiveLineService.sendSnapshot(player, owned);
                LiveLineService.feedback(player, reply.feedbackKey());
                if (NetworkRegistry.hasChannel(player.connection, MediaReply.ID.id())) PacketDistributor.sendToPlayer(player, reply);
            }
        });
        registrar.playToClient(MediaReply.ID, MediaReply.CODEC, (reply, ctx) -> lastMediaReply = reply);
    }
}
