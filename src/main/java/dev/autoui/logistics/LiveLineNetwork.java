package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.ControllerAccess.ActiveGraph;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.PagedWire.GraphState;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.productivity.CanvasEditNetwork;
import dev.autoui.logistics.profiling.LineTimingSnapshot;
import dev.autoui.logistics.registry.RegistrarNetwork;
import dev.autoui.logistics.telemetry.LineTelemetry.RateSnapshot;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

import static dev.autoui.logistics.LineRequestLimits.Lane.CONSOLE_SELECT;
import static dev.autoui.logistics.LineRequestLimits.Lane.CONSOLE_SYNC;
import static dev.autoui.logistics.LineRequestLimits.Lane.CONSOLE_WRITE;
import static dev.autoui.logistics.LineRequestLimits.Lane.RUN_STOP;

@EventBusSubscriber(modid = AutoUi.ID)
public final class LiveLineNetwork {
    static final String PROTOCOL = "29";
    public static final int MAX_LINE_ID_LENGTH = 24;
    private static final int MAX_LINE_ID_BYTES = 2 + MAX_LINE_ID_LENGTH;
    private static final Pattern LINE_ID = Pattern.compile("line-[1-9][0-9]{0,18}");
    private static final Map<ServerPlayer, LastLimit> OVERSIZED = new WeakHashMap<>();
    private static final Map<ServerPlayer, HostView> OPENED = new WeakHashMap<>();
    private static final Map<MinecraftServer, LinkedHashMap<ServerPlayer, LiveRefresh>> REFRESHES = new WeakHashMap<>();
    private static final int REFRESH_ROWS = 32, REFRESH_VISITS = 16;

    private LiveLineNetwork() {}

    private record LastLimit(HostToken host, UUID revision, int tick) {
        boolean recent(HostToken host, UUID revision, int now) {
            return this.host.equals(host) && this.revision.equals(revision) && now - tick < 100;
        }
    }

    public static ResourceLocation channel(String name) {
        return ResourceLocation.fromNamespaceAndPath(AutoUi.ID, name + "_v" + PROTOCOL);
    }

    public static boolean validLineId(String line) {
        return line != null && LINE_ID.matcher(line).matches();
    }

    public enum Action { SYNC, START, STOP, RECOVER, PREV_LINE, NEXT_LINE, CREATE_LINE, DELETE_LINE, TOGGLE_AUTO_RESUME }
    public enum BlockingReason {
        NONE, UNAUTHORIZED, CONTROLLER_REQUIRED, EMPTY_GRAPH, INVALID_GRAPH, NO_ENABLED_EDGE,
        UNLOADED, MISSING, INACCESSIBLE, EDGE_FAULT, OUT_OF_RANGE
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

    public record Request(HostToken host, Action action, String lineId) implements CustomPacketPayload {
        public Request(Action action, String lineId) { this(hostToken(), action, lineId); }
        public static final Type<Request> ID = new Type<>(channel("line_request"));
        static final StreamCodec<FriendlyByteBuf, Request> CODEC = StreamCodec.of(
                (buf, req) -> {
                    if (!req.valid()) throw new IllegalArgumentException("Invalid line request");
                    HostToken.CODEC.encode(buf, req.host());
                    buf.writeEnum(req.action());
                    writeLineId(buf, req.lineId());
                }, buf -> DagNetwork.decodeBounded(buf, HostToken.MAX_WIRE_BYTES + 1 + MAX_LINE_ID_BYTES, "line request", input -> {
                    var req = new Request(HostToken.CODEC.decode(input),
                            Action.values()[DagNetwork.readRange(input, 0, Action.values().length - 1, "line action")],
                            readLineId(input));
                    if (!req.valid()) throw new DecoderException("Invalid line request");
                    return req;
                }));

        private boolean valid() {
            return host != null && action != null && (validLineId(lineId) || action == Action.SYNC && lineId == null);
        }

        @Override public Type<Request> type() { return ID; }
    }

    public record RenameLineRequest(HostToken host, String lineId, String name) implements CustomPacketPayload {
        public RenameLineRequest(String lineId, String name) { this(hostToken(), lineId, name); }
        private static final int MAX_REQUEST_NAME_LENGTH = 128;
        public static final Type<RenameLineRequest> ID = new Type<>(channel("rename_line"));
        static final StreamCodec<FriendlyByteBuf, RenameLineRequest> CODEC =
                StreamCodec.of((buf, req) -> {
                    HostToken.CODEC.encode(buf, req.host());
                    writeTargetLineId(buf, req.lineId());
                    buf.writeUtf(req.name(), MAX_REQUEST_NAME_LENGTH);
                }, buf -> DagNetwork.decodeBounded(buf, HostToken.MAX_WIRE_BYTES + MAX_LINE_ID_BYTES
                                + 2 + 3 * MAX_REQUEST_NAME_LENGTH, "rename request",
                        input -> new RenameLineRequest(HostToken.CODEC.decode(input),
                                readTargetLineId(input), input.readUtf(MAX_REQUEST_NAME_LENGTH))));

        @Override public Type<RenameLineRequest> type() { return ID; }
    }

    public record SelectLineRequest(HostToken host, String lineId) implements CustomPacketPayload {
        public SelectLineRequest(String lineId) { this(hostToken(), lineId); }
        public static final Type<SelectLineRequest> ID = new Type<>(channel("select_line"));
        static final StreamCodec<FriendlyByteBuf, SelectLineRequest> CODEC = StreamCodec.of(
                (buf, req) -> {
                    HostToken.CODEC.encode(buf, req.host());
                    writeTargetLineId(buf, req.lineId());
                }, buf -> DagNetwork.decodeBounded(buf, HostToken.MAX_WIRE_BYTES + MAX_LINE_ID_BYTES, "select request",
                        input -> new SelectLineRequest(HostToken.CODEC.decode(input), readTargetLineId(input))));

        @Override public Type<SelectLineRequest> type() { return ID; }
    }

    public record HostView(HostToken token, BlockPos pos, String name, ControllerRole role) {
        public HostView {
            if (token == null || pos == null || name == null || LineSelection.validateDraft(name) != LineSelection.NameValidity.VALID
                    || role == null || role == ControllerRole.DENIED) {
                throw new IllegalArgumentException("Invalid controller description");
            }
            pos = pos.immutable();
        }

        public UUID hostId() { return token.hostId(); }
        public ResourceLocation dimension() { return token.dimension(); }

        private void writeDetails(FriendlyByteBuf buf) {
            buf.writeBlockPos(pos).writeUtf(name, LineSelection.MAX_NAME_LENGTH).writeEnum(role);
        }

        private static HostView readDetails(FriendlyByteBuf buf, HostToken token) {
            var pos = buf.readBlockPos();
            var name = buf.readUtf(LineSelection.MAX_NAME_LENGTH);
            var roles = ControllerRole.values();
            return new HostView(token, pos, name, roles[DagNetwork.readRange(buf, 0, roles.length - 1, "controller role")]);
        }
    }

    public record OpenConsolePayload(HostView host) implements CustomPacketPayload {
        public static final Type<OpenConsolePayload> ID = new Type<>(channel("open_console"));
        static final StreamCodec<FriendlyByteBuf, OpenConsolePayload> CODEC = StreamCodec.of((buf, payload) -> {
            HostToken.CODEC.encode(buf, payload.host().token());
            payload.host().writeDetails(buf);
        }, buf -> DagNetwork.decodeBounded(buf, HostToken.MAX_WIRE_BYTES + 12 + 3 * LineSelection.MAX_NAME_LENGTH,
                "open console", input -> new OpenConsolePayload(HostView.readDetails(input, HostToken.CODEC.decode(input)))));

        @Override public Type<OpenConsolePayload> type() { return ID; }
    }

    /** A client can cancel an explicit Start while it waits. */
    public record StartWaitPayload() implements CustomPacketPayload {
        static final Type<StartWaitPayload> ID = new Type<>(channel("start_wait"));
        static final StreamCodec<FriendlyByteBuf, StartWaitPayload> CODEC = StreamCodec.unit(new StartWaitPayload());

        @Override public Type<StartWaitPayload> type() { return ID; }
    }

    public record Snapshot(LineSelection selection, boolean running, boolean runnable, BlockingReason blockingReason,
                           int blockedNode, int blockedEdge, List<NodeView> nodes, List<EdgeView> edges, int pending,
                           RateSnapshot rates, List<LineOverview> overview, ExecutionProfile profile, BlockPos controllerPos,
                           boolean controllerAvailable, boolean autoResume, boolean resumePending, UUID graphRevision,
                           GraphState graphState, HostView host) {
        static final StreamCodec<FriendlyByteBuf, Snapshot> CODEC = StreamCodec.of(Snapshot::encode,
                buf -> DagNetwork.decodeBounded(buf, DagNetwork.MAX_GRAPH_PACKET_BYTES, "line snapshot", Snapshot::decode));

        public Snapshot {
            nodes = List.copyOf(nodes);
            edges = List.copyOf(edges);
            overview = List.copyOf(overview);
        }

        public Snapshot(LineSelection selection, boolean running, boolean runnable, BlockingReason blockingReason,
                        int blockedNode, int blockedEdge, List<NodeView> nodes, List<EdgeView> edges, int pending,
                        RateSnapshot rates, List<LineOverview> overview, ExecutionProfile profile, BlockPos controllerPos,
                        boolean controllerAvailable, boolean autoResume, boolean resumePending, UUID graphRevision,
                        GraphState graphState) {
            this(selection, running, runnable, blockingReason, blockedNode, blockedEdge, nodes, edges, pending,
                    rates, overview, profile, controllerPos, controllerAvailable, autoResume, resumePending,
                    graphRevision, graphState, null);
        }

        public Snapshot(LineSelection selection, boolean running, boolean runnable, BlockingReason blockingReason,
                        int blockedNode, int blockedEdge, List<NodeView> nodes, List<EdgeView> edges, int pending,
                        RateSnapshot rates, List<LineOverview> overview, ExecutionProfile profile, BlockPos controllerPos,
                        boolean controllerAvailable, boolean autoResume, boolean resumePending, UUID graphRevision) {
            this(selection, running, runnable, blockingReason, blockedNode, blockedEdge, nodes, edges, pending,
                    rates, overview, profile, controllerPos, controllerAvailable, autoResume, resumePending, graphRevision,
                    GraphState.COMPLETE);
        }

        public Snapshot(LineSelection selection, boolean running, boolean runnable, BlockingReason blockingReason,
                        int blockedNode, int blockedEdge, List<NodeView> nodes, List<EdgeView> edges, int pending,
                        RateSnapshot rates, List<LineOverview> overview, ExecutionProfile profile, BlockPos controllerPos,
                        boolean controllerAvailable, boolean autoResume, boolean resumePending) {
            this(selection, running, runnable, blockingReason, blockedNode, blockedEdge, nodes, edges, pending,
                    rates, overview, profile, controllerPos, controllerAvailable, autoResume, resumePending, null, GraphState.COMPLETE);
        }

        static Snapshot empty(BlockingReason reason, BlockPos controllerPos) {
            return new Snapshot(null, false, false, reason, -1, -1, List.of(), List.of(), 0, RateSnapshot.EMPTY,
                    List.of(), ExecutionProfile.DEFAULT, controllerPos, false, false, false);
        }

        public String lineId() { return selection == null ? null : selection.id(); }
        public boolean canStop() { return running || resumePending; }
        public boolean hasTopology() { return graphState == GraphState.COMPLETE; }
        public LineTimingSnapshot timing() {
            return selection == null ? LineTimingSnapshot.EMPTY : overview.get(selection.index()).timing();
        }

        private static void encode(FriendlyByteBuf buf, Snapshot snap) {
            snap.validate();
            if (!snap.hasTopology()) throw new IllegalArgumentException("Compact snapshot requires its own envelope");
            writeMetadata(buf, snap, input -> DagNetwork.writeTopology(input, snap.nodes, snap.edges, snap.profile), true);
        }

        static void writeMetadata(FriendlyByteBuf buf, Snapshot snap, Consumer<FriendlyByteBuf> topology, boolean standalone) {
            writeLineId(buf, snap.lineId());
            if (snap.selection != null) {
                buf.writeUtf(snap.selection.name(), LineSelection.MAX_NAME_LENGTH)
                        .writeVarInt(snap.selection.index()).writeVarInt(snap.selection.count()).writeBoolean(snap.selection.canDelete());
            }
            buf.writeBoolean(snap.running).writeBoolean(snap.runnable).writeEnum(snap.blockingReason)
                    .writeVarInt(snap.blockedNode).writeVarInt(snap.blockedEdge);
            DagNetwork.PROFILE_CODEC.encode(buf, snap.profile);
            topology.accept(buf);
            buf.writeVarInt(snap.pending).writeDouble(snap.rates.feedPerMin()).writeDouble(snap.rates.outputPerMin())
                    .writeVarInt(snap.rates.idleTicks()).writeVarInt(snap.overview.size());
            for (var line : snap.overview) {
                buf.writeUtf(line.id(), MAX_LINE_ID_LENGTH).writeUtf(line.name(), LineSelection.MAX_NAME_LENGTH)
                        .writeBoolean(line.running()).writeBoolean(line.hasFault()).writeDouble(line.outputPerMin());
                TIMING_CODEC.encode(buf, line.timing());
            }
            buf.writeNullable(snap.controllerPos, (buffer, pos) -> buffer.writeBlockPos(pos));
            buf.writeBoolean(snap.controllerAvailable).writeBoolean(snap.autoResume).writeBoolean(snap.resumePending);
            buf.writeBoolean(snap.graphRevision != null);
            if (snap.graphRevision != null) buf.writeUUID(snap.graphRevision);
            buf.writeBoolean(snap.host != null);
            if (snap.host != null) {
                if (standalone) HostToken.CODEC.encode(buf, snap.host.token());
                snap.host.writeDetails(buf);
            }
        }

        private static Snapshot decode(FriendlyByteBuf buf) {
            var snap = readMetadata(buf, profile -> DagNetwork.readTopology(buf, profile), null);
            snap.validate();
            return snap;
        }

        static Snapshot readMetadata(FriendlyByteBuf buf, Function<ExecutionProfile, DagNetwork.Topology> topologyReader,
                                     HostToken envelope) {
            var id = readLineId(buf);
            var selection = id == null ? null : new LineSelection(id, buf.readUtf(LineSelection.MAX_NAME_LENGTH),
                    buf.readVarInt(), buf.readVarInt(), DagNetwork.readFlag(buf, "line deletable"));
            boolean running = DagNetwork.readFlag(buf, "line running"), runnable = DagNetwork.readFlag(buf, "line runnable");
            var reasons = BlockingReason.values();
            var reason = reasons[DagNetwork.readRange(buf, 0, reasons.length - 1, "line blocking reason")];
            int node = buf.readVarInt(), edge = buf.readVarInt();
            var profile = DagNetwork.PROFILE_CODEC.decode(buf);
            var topology = topologyReader.apply(profile);
            int pending = buf.readVarInt();
            var rates = new RateSnapshot(buf.readDouble(), buf.readDouble(), buf.readVarInt());
            int count = DagNetwork.readRange(buf, 0, LiveLineData.MAX_LINES, "line overview count");
            var lines = new ArrayList<LineOverview>(count);
            for (int i = 0; i < count; i++) {
                lines.add(new LineOverview(buf.readUtf(MAX_LINE_ID_LENGTH), buf.readUtf(LineSelection.MAX_NAME_LENGTH),
                        DagNetwork.readFlag(buf, "overview running"), DagNetwork.readFlag(buf, "overview fault"),
                        buf.readDouble(), TIMING_CODEC.decode(buf)));
            }
            var snapshot = new Snapshot(selection, running, runnable, reason, node, edge, topology.nodes(), topology.edges(),
                    pending, rates, lines, profile, DagNetwork.readFlag(buf, "controller presence") ? buf.readBlockPos() : null,
                    DagNetwork.readFlag(buf, "controller available"), DagNetwork.readFlag(buf, "auto-resume"),
                    DagNetwork.readFlag(buf, "resume pending"),
                    DagNetwork.readFlag(buf, "line graph revision") ? buf.readUUID() : null);
            return !DagNetwork.readFlag(buf, "line host") ? snapshot
                    : snapshot.withHost(HostView.readDetails(buf, envelope == null ? HostToken.CODEC.decode(buf) : envelope));
        }

        Snapshot withTopology(List<NodeView> nodes, List<EdgeView> edges) {
            return new Snapshot(selection, running, runnable, blockingReason, blockedNode, blockedEdge, nodes, edges,
                    pending, rates, overview, profile, controllerPos, controllerAvailable, autoResume, resumePending,
                    graphRevision, GraphState.COMPLETE, host);
        }

        Snapshot withHost(HostView host) {
            return new Snapshot(selection, running, runnable, blockingReason, blockedNode, blockedEdge, nodes, edges,
                    pending, rates, overview, profile, controllerPos, controllerAvailable, autoResume, resumePending,
                    graphRevision, graphState, host);
        }

        Snapshot withoutTopology(GraphState state) {
            return new Snapshot(selection, running, runnable, blockingReason, -1, -1, List.of(), List.of(),
                    pending, rates, overview, profile, controllerPos, controllerAvailable, autoResume, resumePending,
                    graphRevision, state, host);
        }

        void validate() {
            DagNetwork.validateLocation(nodes, edges, blockedNode, blockedEdge);
            DagNetwork.validatePeerLines(nodes, lineId());
            if (profile == null || graphState == null || !hasTopology()
                    && (selection == null || graphRevision == null || !nodes.isEmpty() || !edges.isEmpty())
                    || blockingReason == null || runnable != (blockingReason == BlockingReason.NONE)
                    || runnable && (blockedNode != -1 || blockedEdge != -1)
                    || pending < 0 || !validRate(rates.feedPerMin()) || !validRate(rates.outputPerMin()) || rates.idleTicks() < -1
                    || host != null && (selection == null || !host.pos().equals(controllerPos))
                    || controllerAvailable && controllerPos == null || resumePending && (running || !autoResume && !runnable)) {
                throw new IllegalArgumentException("Invalid line snapshot state");
            }
            if (selection == null) {
                if (running || runnable || autoResume || pending != 0 || graphRevision != null
                        || !overview.isEmpty() || !nodes.isEmpty() || !edges.isEmpty()) {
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
        if (!DagNetwork.readFlag(buf, "line ID presence")) return null;
        var id = buf.readUtf(MAX_LINE_ID_LENGTH);
        if (!validLineId(id)) throw new DecoderException("Invalid line id");
        return id;
    }

    private static void writeTargetLineId(FriendlyByteBuf buf, String id) {
        if (id == null) throw new IllegalArgumentException("Missing target line id");
        writeLineId(buf, id);
    }

    private static String readTargetLineId(FriendlyByteBuf buf) {
        var id = readLineId(buf);
        if (id == null) throw new DecoderException("Missing target line id");
        return id;
    }

    private static Snapshot lastSnapshot;
    private static HostToken clientToken;
    private static HostView clientHost;
    private static boolean openConsoleRequested;

    public static Snapshot snapshot() { return lastSnapshot; }
    public static HostView host() { return clientHost; }
    public static HostToken hostToken() { return clientToken; }

    public static void clearSnapshot() {
        clientToken = null;
        clientHost = null;
        openConsoleRequested = false;
        clearViews();
    }

    private static void clearViews() {
        lastSnapshot = null;
        ControllerUpgradeNetwork.clear();
        PagedNetwork.cancel(PagedWire.Kind.LIVE);
        PagedNetwork.cancel(PagedWire.Kind.REGISTRAR);
        DagNetwork.clearRead();
        DagNetwork.clearJump();
        CanvasEditNetwork.clear();
        BlueprintScanNetwork.clear();
    }

    static void receive(Snapshot snapshot) {
        var previous = lastSnapshot;
        if (snapshot.graphState() == GraphState.PENDING && previous != null && previous.hasTopology()
                && sameHost(previous.host(), snapshot.host())
                && previous.profile().equals(snapshot.profile())
                && Objects.equals(previous.lineId(), snapshot.lineId())
                && Objects.equals(previous.graphRevision(), snapshot.graphRevision())) {
            snapshot = snapshot.withTopology(previous.nodes(), previous.edges());
        }
        lastSnapshot = snapshot;
        clientHost = snapshot.host();
        if (clientHost == null) {
            DagNetwork.clearRead();
            DagNetwork.clearJump();
            CanvasEditNetwork.clear();
            BlueprintScanNetwork.clear();
            PagedNetwork.cancel(PagedWire.Kind.REGISTRAR);
        }
    }

    private static boolean sameHost(HostView prior, HostView next) {
        return prior != null && next != null && prior.token().equals(next.token()) && prior.role() == next.role();
    }

    public static boolean takeOpenConsoleRequest() {
        boolean requested = openConsoleRequested;
        openConsoleRequested = false;
        return requested;
    }

    public static boolean supports(ServerPlayer player, CustomPacketPayload.Type<?> type) {
        return player.connection != null && NetworkRegistry.hasChannel(player.connection, type.id());
    }

    static boolean canWaitForStart(ServerPlayer player) {
        return supports(player, StartWaitPayload.ID) && supports(player, PagedWire.Control.ID);
    }

    static HostToken token(ActiveGraph target) {
        if (target == null || target.scope() == null || target.hostId() == null || target.sessionId() == null) return null;
        return new HostToken(target.hostId(), target.sessionId(), target.scope().level().dimension().location());
    }

    static String targetError(ActiveGraph target, HostToken expected, String line) {
        var current = token(target);
        if (current == null) return "denied";
        if (!current.equals(expected) || target.line() == null
                || line != null && !line.equals(target.line().id)) return "stale";
        return null;
    }

    public static void openConsole(ServerPlayer player) {
        var graph = ControllerAccess.activeGraph(player);
        var host = describe(graph);
        if (host == null || !supports(player, OpenConsolePayload.ID)) return;
        RegistrarSessions.supersedeWandOpen(player);
        dropRefresh(player);
        CanvasEditService.clear(player);
        BlueprintUploads.drop(player);
        BlueprintScanService.drop(player);
        OPENED.put(player, host);
        PacketDistributor.sendToPlayer(player, new OpenConsolePayload(host));
        sendSnapshot(player, graph, true, true);
    }

    private static HostView describe(ActiveGraph graph) {
        var token = token(graph);
        if (token == null || graph.owner() == null) return null;
        var pos = graph.hostRef().pos();
        return new HostView(token, pos, FactoryController.BLOCK.get().getName().getString(), graph.role());
    }

    static void sendSnapshot(ServerPlayer player, PlayerLines owned) {
        var graph = ControllerAccess.activeGraph(player);
        if (graph.owner() == owned) sendSnapshot(player, graph, true, true);
    }

    private static void sendSnapshot(ServerPlayer player, ActiveGraph graph, boolean refreshControl,
                                     boolean inline) {
        if (!supports(player, PagedWire.Page.ID)) return;
        var host = describe(graph);
        if (host == null || graph.line() == null) return;
        var line = graph.line();
        var level = graph.scope().level();
        var server = level.getServer();
        var target = new GraphWorkQueue.Target(graph);
        BooleanSupplier guard = () -> {
            var current = ControllerAccess.activeGraph(player);
            return target.error(current, "stale") == null && current.role() == host.role();
        };
        if (!guard.getAsBoolean()) return;
        var refreshes = REFRESHES.get(server);
        var old = refreshes == null ? null : refreshes.get(player);
        boolean pending = old != null && old.graph().getAsBoolean()
                || PagedNetwork.queued(player, PagedWire.Kind.LIVE, line.id, line.graphRevision);
        if (pending && !refreshControl) return;

        if (old != null) refreshes.remove(player).close();
        PagedNetwork.cancelServer(player, PagedWire.Kind.LIVE);
        int now = server.getTickCount();
        var last = OVERSIZED.get(player);
        var state = last != null && last.recent(host.token(), line.graphRevision, now) ? GraphState.LIMIT : GraphState.PENDING;
        var control = DagLineView.control(graph, state, canWaitForStart(player)).withHost(host);
        if (control.graphState() == GraphState.PENDING && (refreshes == null || refreshes.size() < PagedWire.MAX_PENDING)) {
            var context = GraphWorkQueue.context(graph.scope(), line.id);
            var refresh = new LiveRefresh(player.connection, host.token(), line.graphRevision, guard, context,
                    new LiveGraphRefresh(control, line, graph.scope()), now);
            if (inline && DagLineView.inlineReceipt(line)) {
                try (var work = GraphWorkQueue.budget(server).work(context)) {
                    var delivery = refresh.projection().advance(work, REFRESH_ROWS);
                    if (delivery != null) {
                        refresh.close();
                        if (guard.getAsBoolean()) publishLive(player, refresh, delivery, now);
                        return;
                    }
                }
            }
            REFRESHES.computeIfAbsent(server, ignored -> new LinkedHashMap<>()).put(player, refresh);
        } else if (control.graphState() == GraphState.PENDING) {
            control = control.withoutTopology(GraphState.BUSY);
        }
        PagedNetwork.sendLive(player, host.token(), new DagGraphPages.LiveDelivery(control, null), guard);
    }

    private record LiveRefresh(ServerGamePacketListenerImpl connection, HostToken host, UUID revision,
                               BooleanSupplier graph, WorkBudgetGovernor.Context context, LiveGraphRefresh projection,
                               int created) implements AutoCloseable {
        @Override public void close() { projection.close(); }
    }

    private static void publishLive(ServerPlayer player, LiveRefresh refresh, DagGraphPages.LiveDelivery delivery, int tick) {
        if (delivery.control().graphState() == GraphState.LIMIT) {
            OVERSIZED.put(player, new LastLimit(refresh.host(), refresh.revision(), tick));
        }
        PagedNetwork.sendLive(player, refresh.host(), delivery, refresh.graph());
    }

    @SubscribeEvent
    public static void refreshViews(ServerTickEvent.Post event) {
        var server = event.getServer();
        var queue = REFRESHES.get(server);
        if (queue == null || queue.isEmpty()) return;
        int now = server.getTickCount();
        var governor = GraphWorkQueue.budget(server);
        for (int visits = Math.min(queue.size(), REFRESH_VISITS); visits > 0 && !queue.isEmpty(); visits--) {
            var entry = queue.pollFirstEntry();
            var player = entry.getKey();
            var job = entry.getValue();
            if (player.connection != job.connection() || !job.connection().getConnection().isConnected()
                    || server.getPlayerList().getPlayer(player.getUUID()) != player || !job.graph().getAsBoolean()
                    || now - job.created() >= PagedWire.hardTicks(PagedWire.MAX_PAGES)) {
                job.close();
                continue;
            }
            try (var work = governor.work(job.context())) {
                var delivery = job.projection().advance(work, REFRESH_ROWS);
                if (delivery == null) {
                    queue.putLast(player, job);
                    if (work.paused()) break;
                } else {
                    job.close();
                    if (job.graph().getAsBoolean()) publishLive(player, job, delivery, now);
                }
            }
        }
    }

    static void dropRefresh(ServerPlayer player) {
        var queue = REFRESHES.get(player.serverLevel().getServer());
        var old = queue == null ? null : queue.remove(player);
        if (old != null) old.close();
        OVERSIZED.remove(player);
    }

    static void stopRefreshes(MinecraftServer server) {
        var queue = REFRESHES.remove(server);
        if (queue != null) queue.values().forEach(LiveRefresh::close);
        OPENED.keySet().removeIf(player -> player.serverLevel().getServer() == server);
    }

    static void closeConsole(ServerPlayer player) {
        OPENED.remove(player);
        dropRefresh(player);
    }

    private static void sendEmpty(ServerPlayer player, HostToken host, BlockingReason reason) {
        dropRefresh(player);
        PagedNetwork.cancelServer(player, PagedWire.Kind.LIVE);
        PagedNetwork.sendLive(player, host, DagGraphPages.prepareLive(Snapshot.empty(reason, null)), () -> true);
    }

    static void syncActive(ServerPlayer player) {
        var graph = ControllerAccess.activeGraph(player);
        if (token(graph) != null) sendSnapshot(player, graph, true, false);
        else {
            var host = OPENED.get(player);
            if (host != null) sendEmpty(player, host.token(),
                    ControllerAccess.canAct(player) ? BlockingReason.CONTROLLER_REQUIRED : BlockingReason.UNAUTHORIZED);
        }
    }

    static void finishStart(ServerPlayer player, HostToken host, String diagnostic) {
        if (!host.equals(token(ControllerAccess.activeGraph(player)))) return;
        if (!"ok".equals(diagnostic) && !DagStart.WAITING.equals(diagnostic)) startFeedback(player, diagnostic);
        syncActive(player);
    }

    private static ActiveGraph acceptConsoleRequest(ServerPlayer player, LineRequestLimits.Lane lane,
                                                     HostToken host, String line, boolean write) {
        if (host == null || !supports(player, PagedWire.Page.ID) || !LineRequestLimits.admit(player, lane)) return null;
        var target = ControllerAccess.activeGraph(player);
        var error = targetError(target, host, line);
        if (error == null && write && !target.role().canWrite()) {
            feedback(player, "read_only");
            return null;
        }
        if (error == null) return target;
        if (lane != CONSOLE_SYNC) feedback(player, !ControllerAccess.canAct(player) ? "unauthorized"
                : host.equals(token(target)) ? "line_changed" : "session_expired");
        var opened = OPENED.get(player);
        if (opened != null && opened.token().equals(host)) syncActive(player);
        return null;
    }

    static void handleAction(ServerPlayer player, Request request) {
        var action = request.action();
        boolean write = switch (action) { case SYNC, PREV_LINE, NEXT_LINE -> false; default -> true; };
        var lane = switch (action) {
            case SYNC -> CONSOLE_SYNC;
            case PREV_LINE, NEXT_LINE -> CONSOLE_SELECT;
            case STOP -> RUN_STOP;
            default -> CONSOLE_WRITE;
        };
        var graph = acceptConsoleRequest(player, lane, request.host(), request.lineId(), write);
        if (graph == null) return;
        var data = graph.data();
        var owned = graph.owner();
        var line = graph.line();
        switch (action) {
            case SYNC -> { }
            case PREV_LINE, NEXT_LINE -> {
                int i = owned.all().indexOf(line) + (action == Action.PREV_LINE ? -1 : 1);
                ControllerAccess.selectLine(player, owned.all().get(Math.floorMod(i, owned.size())).id);
            }
            case CREATE_LINE, DELETE_LINE -> {
                var result = LiveLineService.manageLine(data, owned, line, action);
                if ("line_created".equals(result) || "line_deleted".equals(result)) {
                    ControllerAccess.selectLine(player, owned.active().id);
                }
                feedback(player, result);
            }
            case START -> {
                var server = graph.scope().level().getServer();
                var result = DagStart.request(graph, FactoryScheduler.workBudget(server), server.getTickCount(),
                        canWaitForStart(player), diagnostic -> finishStart(player, request.host(), diagnostic));
                finishStart(player, request.host(), result);
                return;
            }
            case STOP -> LiveLineService.stop(data, line);
            case TOGGLE_AUTO_RESUME -> feedback(player, LiveLineService.toggleAutoResume(graph));
            case RECOVER -> {
                if (!line.running && line.hasPendingItems()) {
                    LiveLineService.recover(player, data, line);
                    feedback(player, line.hasPendingItems() ? "recovery_failed" : "recovered");
                }
            }
        }
        var selected = ControllerAccess.activeGraph(player);
        if (request.host().equals(token(selected))) sendSnapshot(player, selected, action != Action.SYNC, true);
    }

    private static void feedback(ServerPlayer player, String key) {
        if (key != null) player.displayClientMessage(Component.translatable("autoui.live.feedback." + key), true);
    }

    private static void startFeedback(ServerPlayer player, String diagnostic) {
        player.displayClientMessage(Component.translatable("autoui.dag.status." + diagnostic), true);
    }

    @SubscribeEvent
    public static void register(RegisterPayloadHandlersEvent event) {
        var registrar = event.registrar(PROTOCOL);
        PagedNetwork.register(registrar);
        RegistrarNetwork.register(registrar, RegistrarSessions::request);
        ControllerUpgradeNetwork.register(registrar);
        WandRangeNetwork.register(registrar);
        DagNetwork.register(registrar);
        CanvasEditNetwork.register(registrar, CanvasEditService::enqueue);
        registrar.playToClient(StartWaitPayload.ID, StartWaitPayload.CODEC, (payload, ctx) -> {});
        registrar.playToServer(Request.ID, Request.CODEC, (req, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player) handleAction(player, req);
        });
        registrar.playToClient(OpenConsolePayload.ID, OpenConsolePayload.CODEC, (payload, ctx) -> {
            clearViews();
            clientToken = payload.host().token();
            clientHost = payload.host();
            openConsoleRequested = true;
        });
        registrar.playToServer(RenameLineRequest.ID, RenameLineRequest.CODEC, (req, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player) {
                var graph = acceptConsoleRequest(player, CONSOLE_WRITE, req.host(), req.lineId(), true);
                if (graph != null) {
                    feedback(player, LiveLineService.renameLine(graph.data(), graph.line(), req.name()));
                    syncActive(player);
                }
            }
        });
        registrar.playToServer(SelectLineRequest.ID, SelectLineRequest.CODEC, (req, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player) {
                if (acceptConsoleRequest(player, CONSOLE_SELECT, req.host(), null, false) != null) {
                    if (!ControllerAccess.selectLine(player, req.lineId())) feedback(player, "line_changed");
                    syncActive(player);
                }
            }
        });
    }
}
