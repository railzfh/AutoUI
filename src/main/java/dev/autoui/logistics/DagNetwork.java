package dev.autoui.logistics;

import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Pattern;

public final class DagNetwork {
    public static final int MAX_NODES = DagGraph.MAX_NODES, MAX_EDGES = DagGraph.MAX_EDGES;
    // A full topology is at most 187,026 bytes; either envelope fits below the clientbound limit.
    static final int MAX_GRAPH_PACKET_BYTES = 192 * 1024;
    private static final int POLICY_BYTES = 4 + Integer.BYTES;
    private static final int MAX_REQUEST_BYTES = 1 + LiveLineNetwork.MAX_LINE_ID_LENGTH + 2 + 4 * 5 + POLICY_BYTES;
    private static final int MAX_NAME = 256, MAX_KEY = 32;
    private static final MediaType[] MEDIA = MediaType.values();
    private static final Direction[] FACES = Direction.values();
    private static final EdgeRole[] ROLES = EdgeRole.values();
    private static final ThresholdRule.Mode[] MODES = ThresholdRule.Mode.values();
    private static final ThresholdRule.Unit[] UNITS = ThresholdRule.Unit.values();
    private static final Pattern KEY = Pattern.compile("[a-z][a-z0-9_]*");
    private static Reply latest;

    private DagNetwork() {}

    public enum Op {
        READ, ADD_NODE, REMOVE_NODE, ADD_EDGE, REMOVE_EDGE, SET_HELD, CLEAR_FILTER,
        BIND_RELAY, CLEAR_RELAY, TOGGLE_EDGE, TOGGLE_LINE, QUICK_CONNECT, SET_POLICY
    }

    public record Request(String expectedLine, Op op, int a, int b, MediaType mediaType, int fromFace,
                          int toFace, EdgeRole role, int priority, ThresholdRule threshold) implements CustomPacketPayload {
        private static final Op[] OPS = Op.values();
        public static final Type<Request> ID = new Type<>(LiveLineNetwork.channel("dag_request"));
        public static final StreamCodec<FriendlyByteBuf, Request> CODEC = StreamCodec.of(
                (buf, request) -> {
                    if (!request.validOnWire()) throw new IllegalArgumentException("Invalid DAG request");
                    buf.writeUtf(request.expectedLine(), LiveLineNetwork.MAX_LINE_ID_LENGTH)
                            .writeEnum(request.op()).writeVarInt(request.a()).writeVarInt(request.b())
                            .writeEnum(request.mediaType()).writeVarInt(request.fromFace()).writeVarInt(request.toFace());
                    writePolicy(buf, request.role(), request.priority(), request.threshold());
                }, buf -> decodeBounded(buf, MAX_REQUEST_BYTES, "DAG request", input -> {
                    var line = input.readUtf(LiveLineNetwork.MAX_LINE_ID_LENGTH);
                    var op = OPS[readRange(input, 0, OPS.length - 1, "DAG operation")];
                    int a = input.readVarInt(), b = input.readVarInt();
                    var media = readMedia(input);
                    int fromFace = readRange(input, DagGraph.DEFAULT_FACE, DagGraph.FACE_COUNT - 1, "DAG source face");
                    int toFace = readRange(input, DagGraph.DEFAULT_FACE, DagGraph.FACE_COUNT - 1, "DAG destination face");
                    var policy = readPolicy(input);
                    var request = new Request(line, op, a, b, media, fromFace, toFace, policy.role(), policy.priority(),
                            policy.threshold());
                    if (!request.validOnWire()) throw new DecoderException("Invalid DAG request");
                    return request;
                }));

        public Request(String expectedLine, Op op, int a, int b, MediaType mediaType, int fromFace, int toFace) {
            this(expectedLine, op, a, b, mediaType, fromFace, toFace, EdgeRole.NORMAL, 0, ThresholdRule.NONE);
        }

        public Request(String expectedLine, Op op, int a, int b) {
            this(expectedLine, op, a, b, MediaType.ITEM, DagGraph.DEFAULT_FACE, DagGraph.DEFAULT_FACE);
        }

        public MediaType media() { return mediaType; }

        public boolean valid() {
            if (!LiveLineNetwork.validLineId(expectedLine) || op == null || mediaType == null
                    || !validPolicy(role, priority, threshold)) return false;
            if (op != Op.ADD_EDGE && op != Op.SET_POLICY
                    && (role != EdgeRole.NORMAL || priority != 0 || !ThresholdRule.NONE.equals(threshold))) return false;
            boolean unspecifiedFaces = fromFace == DagGraph.DEFAULT_FACE && toFace == DagGraph.DEFAULT_FACE;
            return switch (op) {
                case READ, ADD_NODE, TOGGLE_LINE, QUICK_CONNECT -> unspecifiedFaces && unused(a) && unused(b);
                case REMOVE_NODE -> unspecifiedFaces && index(a, MAX_NODES) && unused(b);
                case BIND_RELAY -> unspecifiedFaces && index(a, MAX_EDGES) && index(b, MAX_NODES);
                case REMOVE_EDGE, SET_HELD, CLEAR_FILTER, CLEAR_RELAY, TOGGLE_EDGE ->
                        unspecifiedFaces && index(a, MAX_EDGES) && unused(b);
                case SET_POLICY -> unspecifiedFaces && index(a, MAX_EDGES) && b == -1;
                case ADD_EDGE -> index(a, MAX_NODES) && index(b, MAX_NODES)
                        && (explicitFaces() || mediaType == MediaType.ITEM && unspecifiedFaces);
            };
        }

        private boolean explicitFaces() { return DagGraph.explicitFace(fromFace) && DagGraph.explicitFace(toFace); }
        private boolean validOnWire() { return valid() && (op != Op.ADD_EDGE || explicitFaces()); }

        @Override public Type<Request> type() { return ID; }
    }

    public record NodeView(int id, String name, BlockPos pos, ResourceLocation block, Direction input, Direction output,
                           List<DagGraph.Port> ports) {
        public NodeView {
            ports = List.copyOf(ports);
            if (pos != null) pos = pos.immutable();
        }

        public NodeView(int id, String name, BlockPos pos, ResourceLocation block, Direction input, Direction output) {
            this(id, name, pos, block, input, output, List.of());
        }
    }

    public record EdgeView(int id, int from, int to, List<String> allow, boolean enabled, int relay,
                           String state, int moved, MediaType type, int fromFace, int toFace,
                           EdgeRole role, int priority, ThresholdRule threshold) {
        public EdgeView { allow = List.copyOf(allow); }

        public EdgeView(int id, int from, int to, List<String> allow, boolean enabled, int relay, String state, int moved,
                        MediaType type, int fromFace, int toFace) {
            this(id, from, to, allow, enabled, relay, state, moved, type, fromFace, toFace, EdgeRole.NORMAL, 0, ThresholdRule.NONE);
        }

        public EdgeView(int id, int from, int to, List<String> allow, boolean enabled, int relay, String state, int moved) {
            this(id, from, to, allow, enabled, relay, state, moved, MediaType.ITEM, DagGraph.DEFAULT_FACE, DagGraph.DEFAULT_FACE);
        }
    }

    public record Reply(String lineId, boolean running, List<NodeView> nodes, List<EdgeView> edges,
                        String diagnostic, ExecutionProfile profile, int blockedNode, int blockedEdge)
            implements CustomPacketPayload {
        public static final Type<Reply> ID = new Type<>(LiveLineNetwork.channel("dag_reply"));
        public static final StreamCodec<FriendlyByteBuf, Reply> CODEC = StreamCodec.of(Reply::write,
                buf -> decodeBounded(buf, MAX_GRAPH_PACKET_BYTES, "DAG reply", Reply::read));

        public Reply {
            nodes = List.copyOf(nodes);
            edges = List.copyOf(edges);
        }

        public Reply(String lineId, boolean running, List<NodeView> nodes, List<EdgeView> edges, String diagnostic) {
            this(lineId, running, nodes, edges, diagnostic, ExecutionProfile.DEFAULT);
        }

        public Reply(String lineId, boolean running, List<NodeView> nodes, List<EdgeView> edges, String diagnostic,
                     ExecutionProfile profile) {
            this(lineId, running, nodes, edges, diagnostic, profile, -1, -1);
        }

        @Override public Type<Reply> type() { return ID; }

        private static void write(FriendlyByteBuf buf, Reply reply) {
            reply.validateEnvelope();
            LiveLineNetwork.writeLineId(buf, reply.lineId());
            buf.writeBoolean(reply.running());
            PROFILE_CODEC.encode(buf, reply.profile());
            writeTopology(buf, reply.nodes(), reply.edges(), reply.profile());
            buf.writeUtf(reply.diagnostic(), MAX_KEY).writeVarInt(reply.blockedNode()).writeVarInt(reply.blockedEdge());
        }

        private static Reply read(FriendlyByteBuf buf) {
            var line = LiveLineNetwork.readLineId(buf);
            boolean running = readFlag(buf, "DAG running");
            var profile = PROFILE_CODEC.decode(buf);
            var topology = readTopology(buf, profile);
            var reply = new Reply(line, running, topology.nodes(), topology.edges(), buf.readUtf(MAX_KEY),
                    profile, buf.readVarInt(), buf.readVarInt());
            reply.validateEnvelope();
            return reply;
        }

        private void validateEnvelope() {
            if (lineId == null ? running || !nodes.isEmpty() || !edges.isEmpty()
                    : !LiveLineNetwork.validLineId(lineId)) throw new IllegalArgumentException("Invalid DAG line id");
            if (!validKey(diagnostic)) throw new IllegalArgumentException("Invalid DAG diagnostic");
            validateLocation(nodes, edges, blockedNode, blockedEdge);
        }

        public DagGraph graph() {
            var logical = logicalTopology(nodes, edges);
            return new DagGraph(logical.nodes(), logical.edges(), logical.ports(), profile);
        }
    }

    static final StreamCodec<FriendlyByteBuf, ExecutionProfile> PROFILE_CODEC = StreamCodec.of(
            (buf, profile) -> {
                if (profile == null) throw new IllegalArgumentException("Missing execution profile");
                int mask = 0;
                for (var media : profile.allowedMedia()) mask |= 1 << media.ordinal();
                buf.writeVarInt(profile.maxNodes()).writeVarInt(profile.maxEdges()).writeVarInt(profile.maxDepth())
                        .writeVarInt(mask).writeBoolean(profile.allowFeedbackEdges()).writeBoolean(profile.allowCrossCanvasHandoff())
                        .writeVarInt(profile.maxEdgeAttempts()).writeVarInt(profile.maxItems()).writeVarInt(profile.maxFluid())
                        .writeVarInt(profile.maxEnergy()).writeVarInt(profile.intervalTicks())
                        .writeVarInt(profile.controllerRadius()).writeVarInt(profile.directRadius());
            }, buf -> {
                int nodes = buf.readVarInt(), edges = buf.readVarInt(), depth = buf.readVarInt(), mask = buf.readVarInt();
                if ((mask & ~((1 << MEDIA.length) - 1)) != 0) throw new DecoderException("Invalid execution profile media");
                var allowed = EnumSet.noneOf(MediaType.class);
                for (var media : MEDIA) if ((mask & (1 << media.ordinal())) != 0) allowed.add(media);
                try {
                    return new ExecutionProfile(nodes, edges, depth, allowed, readFlag(buf, "execution profile feedback"),
                            readFlag(buf, "execution profile handoff"),
                            buf.readVarInt(), buf.readVarInt(), buf.readVarInt(), buf.readVarInt(), buf.readVarInt(),
                            buf.readVarInt(), buf.readVarInt());
                } catch (IllegalArgumentException invalid) {
                    throw new DecoderException("Invalid execution profile", invalid);
                }
            });

    record Topology(List<NodeView> nodes, List<EdgeView> edges) {}

    static void writeTopology(FriendlyByteBuf buf, List<NodeView> nodes, List<EdgeView> edges, ExecutionProfile profile) {
        validateTopology(nodes, edges, profile);
        buf.writeVarInt(nodes.size());
        for (var node : nodes) {
            buf.writeVarInt(node.id()).writeUtf(node.name(), MAX_NAME);
            buf.writeBlockPos(node.pos()).writeUtf(node.block().toString(), MAX_NAME);
            buf.writeEnum(node.input()).writeEnum(node.output());
            buf.writeVarInt(node.ports().size());
            for (var port : node.ports()) buf.writeEnum(port.type()).writeVarInt(port.face());
        }
        buf.writeVarInt(edges.size());
        for (var edge : edges) {
            buf.writeVarInt(edge.id()).writeVarInt(edge.from()).writeVarInt(edge.to()).writeEnum(edge.type())
                    .writeVarInt(edge.fromFace()).writeVarInt(edge.toFace()).writeVarInt(edge.allow().size());
            for (var filter : edge.allow()) buf.writeUtf(filter, DagGraph.maxFilterLength(edge.type()));
            buf.writeBoolean(edge.enabled()).writeVarInt(edge.relay()).writeUtf(edge.state(), MAX_KEY).writeVarInt(edge.moved());
            writePolicy(buf, edge.role(), edge.priority(), edge.threshold());
        }
    }

    static Topology readTopology(FriendlyByteBuf buf, ExecutionProfile profile) {
        int nodeCount = readRange(buf, 0, profile.maxNodes(), "DAG node count");
        var nodes = new ArrayList<NodeView>(nodeCount);
        for (int i = 0; i < nodeCount; i++) {
            int id = readRange(buf, 0, MAX_NODES - 1, "DAG node id");
            var name = buf.readUtf(MAX_NAME);
            var pos = buf.readBlockPos();
            var rawBlock = buf.readUtf(MAX_NAME);
            var block = ResourceLocation.tryParse(rawBlock);
            if (block == null || !rawBlock.equals(block.toString())) throw new DecoderException("Invalid DAG block ID");
            var in = FACES[readFace(buf)];
            var out = FACES[readFace(buf)];
            int portCount = readRange(buf, 0, DagGraph.MAX_PORTS_PER_NODE, "DAG port count");
            var ports = new ArrayList<DagGraph.Port>(portCount);
            for (int p = 0; p < portCount; p++) ports.add(new DagGraph.Port(id, readMedia(buf), readFace(buf)));
            nodes.add(new NodeView(id, name, pos, block, in, out, ports));
        }
        int edgeCount = readRange(buf, 0, profile.maxEdges(), "DAG edge count");
        var edges = new ArrayList<EdgeView>(edgeCount);
        for (int i = 0; i < edgeCount; i++) {
            int id = readRange(buf, 0, MAX_EDGES - 1, "DAG edge id");
            int from = readRange(buf, 0, MAX_NODES - 1, "DAG source id");
            int to = readRange(buf, 0, MAX_NODES - 1, "DAG destination id");
            var type = readMedia(buf);
            int fromFace = readFace(buf), toFace = readFace(buf);
            int count = readRange(buf, 0, type == MediaType.ENERGY ? 0 : DagGraph.MAX_ALLOW, "DAG filter count");
            var allow = new ArrayList<String>(count);
            for (int j = 0; j < count; j++) allow.add(buf.readUtf(DagGraph.maxFilterLength(type)));
            boolean enabled = readFlag(buf, "DAG edge enabled");
            int relay = readRange(buf, -1, MAX_NODES - 1, "DAG relay id");
            var state = buf.readUtf(MAX_KEY);
            int moved = buf.readVarInt();
            var policy = readPolicy(buf);
            edges.add(new EdgeView(id, from, to, allow, enabled, relay, state, moved, type, fromFace, toFace,
                    policy.role(), policy.priority(), policy.threshold()));
        }
        validateTopology(nodes, edges, profile);
        return new Topology(nodes, edges);
    }

    private static void validateTopology(List<NodeView> nodes, List<EdgeView> edges, ExecutionProfile profile) {
        if (profile == null || nodes.size() > profile.maxNodes() || edges.size() > profile.maxEdges()) {
            throw new IllegalArgumentException("DAG exceeds profile limits");
        }
        var positions = new HashSet<BlockPos>();
        for (var node : nodes) {
            if (!validName(node.name()) || node.pos() == null || !positions.add(node.pos()) || node.block() == null
                    || node.block().getNamespace().isEmpty() || node.block().getPath().isEmpty()
                    || node.block().toString().length() > MAX_NAME || node.input() == null || node.output() == null
                    || node.ports().size() > DagGraph.MAX_PORTS_PER_NODE
                    || node.ports().stream().anyMatch(port -> port.node() != node.id())) {
                throw new IllegalArgumentException("Invalid DAG node view");
            }
        }
        for (var edge : edges) {
            if (edge.moved() < 0 || !validKey(edge.state())
                    || !DagGraph.explicitFace(edge.fromFace()) || !DagGraph.explicitFace(edge.toFace())
                    || !validPolicy(edge.role(), edge.priority(), edge.threshold())) {
                throw new IllegalArgumentException("Invalid DAG edge view");
            }
        }
        var logical = logicalTopology(nodes, edges);
        DagGraph.validateTopology(logical.nodes(), logical.edges(), logical.ports(), profile);
    }

    private record LogicalTopology(List<Integer> nodes, List<DagGraph.Edge> edges, List<DagGraph.Port> ports) {}

    private static LogicalTopology logicalTopology(List<NodeView> nodes, List<EdgeView> edges) {
        return new LogicalTopology(nodes.stream().map(NodeView::id).toList(),
                edges.stream().map(e -> new DagGraph.Edge(e.id(), e.from(), e.to(), e.allow(), e.enabled(), e.relay(),
                        e.type(), e.fromFace(), e.toFace(), e.role(), e.priority(), e.threshold())).toList(),
                nodes.stream().flatMap(node -> node.ports().stream()).toList());
    }

    static void validateLocation(List<NodeView> nodes, List<EdgeView> edges, int node, int edge) {
        if (node != -1 && nodes.stream().noneMatch(view -> view.id() == node)) {
            throw new IllegalArgumentException("Invalid diagnostic node");
        }
        if (edge != -1 && edges.stream().noneMatch(view -> view.id() == edge
                && (node == -1 || view.from() == node || view.to() == node || view.relay() == node))) {
            throw new IllegalArgumentException("Invalid diagnostic edge or endpoint");
        }
    }

    private static MediaType readMedia(FriendlyByteBuf buf) {
        return MEDIA[readRange(buf, 0, MEDIA.length - 1, "DAG media type")];
    }

    private static int readFace(FriendlyByteBuf buf) { return readRange(buf, 0, DagGraph.FACE_COUNT - 1, "DAG port face"); }

    private record EdgePolicy(EdgeRole role, int priority, ThresholdRule threshold) {}

    private static void writePolicy(FriendlyByteBuf buf, EdgeRole role, int priority, ThresholdRule threshold) {
        buf.writeByte(role.ordinal()).writeByte(priority).writeByte(threshold.mode().ordinal())
                .writeByte(threshold.unit().ordinal()).writeInt(threshold.value());
    }

    private static EdgePolicy readPolicy(FriendlyByteBuf buf) {
        int role = buf.readUnsignedByte(), priority = buf.readUnsignedByte();
        int mode = buf.readUnsignedByte(), unit = buf.readUnsignedByte(), value = buf.readInt();
        if (role >= ROLES.length || priority > DagGraph.MAX_PRIORITY || mode >= MODES.length || unit >= UNITS.length) {
            throw new DecoderException("Invalid DAG edge policy");
        }
        var threshold = new ThresholdRule(MODES[mode], UNITS[unit], value);
        return new EdgePolicy(ROLES[role], priority, threshold);
    }

    private static boolean validPolicy(EdgeRole role, int priority, ThresholdRule threshold) {
        return role != null && priority >= 0 && priority <= DagGraph.MAX_PRIORITY && threshold != null;
    }

    static boolean readFlag(FriendlyByteBuf buf, String field) {
        int value = buf.readUnsignedByte();
        if (value > 1) throw new DecoderException("Invalid " + field);
        return value == 1;
    }

    static <T> T decodeBounded(FriendlyByteBuf buf, int max, String label, Function<FriendlyByteBuf, T> read) {
        if (buf.readableBytes() > max) throw new DecoderException(label + " exceeds size limit");
        try {
            var value = read.apply(buf);
            if (buf.isReadable()) throw new DecoderException("Trailing bytes in " + label);
            return value;
        } catch (DecoderException malformed) {
            throw malformed;
        } catch (RuntimeException malformed) {
            throw new DecoderException("Invalid " + label, malformed);
        }
    }

    private static boolean validKey(String key) {
        return key != null && key.length() <= MAX_KEY && KEY.matcher(key).matches();
    }

    private static boolean validName(String name) {
        return name != null && !name.isBlank() && name.length() <= MAX_NAME
                && name.codePoints().noneMatch(cp -> Character.isISOControl(cp) || cp == '\u00a7'
                        || Character.getType(cp) == Character.FORMAT || Character.getType(cp) == Character.SURROGATE
                        || Character.getType(cp) == Character.LINE_SEPARATOR
                        || Character.getType(cp) == Character.PARAGRAPH_SEPARATOR);
    }

    private static boolean index(int value, int count) { return value >= 0 && value < count; }
    private static boolean unused(int value) { return value == -1 || value == 0; }

    static int readRange(FriendlyByteBuf buf, int min, int max, String field) {
        int value = buf.readVarInt();
        if (value < min || value > max) throw new DecoderException("Invalid " + field);
        return value;
    }

    public static Reply takeReply() {
        var reply = latest;
        latest = null;
        return reply;
    }

    static void register(PayloadRegistrar registrar) {
        registrar.playToServer(Request.ID, Request.CODEC, (request, context) -> {
            if (context.player() instanceof ServerPlayer player && NetworkRegistry.hasChannel(player.connection, Reply.ID.id())) {
                var reply = LiveLineService.handleGraph(player, request);
                PacketDistributor.sendToPlayer(player, reply);
                if (request.op() != Op.READ && "ok".equals(reply.diagnostic())) {
                    var owned = LiveLineData.get(player.serverLevel()).findLines(player.getUUID());
                    LiveLineService.sendSnapshot(player, owned);
                }
            }
        });
        registrar.playToClient(Reply.ID, Reply.CODEC, (reply, context) -> latest = reply);
    }
}
