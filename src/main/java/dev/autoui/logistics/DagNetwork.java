package dev.autoui.logistics;

import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.PagedWire.GraphState;
import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.dag.EdgeFilterCodec;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.dag.ThresholdRule;
import io.netty.buffer.ByteBufInputStream;
import io.netty.buffer.ByteBufOutputStream;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;

public final class DagNetwork {
    // The aggregate codec is retained for local view fixtures, not registered for transport.
    static final int MAX_GRAPH_PACKET_BYTES = 256 * 1024;
    private static final int POLICY_BYTES = 4 + Integer.BYTES;
    private static final int MAX_REQUEST_BYTES = 1 + LiveLineNetwork.MAX_LINE_ID_LENGTH + 2 + 4 * 5 + POLICY_BYTES;
    private static final int UUID_BYTES = 2 * Long.BYTES;
    private static final int MAX_JUMP_BYTES = HostToken.MAX_WIRE_BYTES + UUID_BYTES
            + 2 * (LiveLineNetwork.MAX_LINE_ID_LENGTH + 2 + 5);
    private static final int MAX_NAME = 256, MAX_KEY = 32;
    private static final MediaType[] MEDIA = MediaType.values();
    private static final Direction[] FACES = Direction.values();
    private static final EdgeRole[] ROLES = EdgeRole.values();
    private static final ThresholdRule.Mode[] MODES = ThresholdRule.Mode.values();
    private static final ThresholdRule.Unit[] UNITS = ThresholdRule.Unit.values();
    private static final ParallelDispatchMode[] DISPATCH = ParallelDispatchMode.values();
    private static final PeerDirection[] PEER_DIRECTIONS = PeerDirection.values();
    private static final PeerState[] PEER_STATES = PeerState.values();
    private static final BlockingReason[] BLOCKING_REASONS = BlockingReason.values();
    private static final Pattern KEY = Pattern.compile("[a-z][a-z0-9_]*");
    private static Reply latest;
    private static ReadRequest waitingRead;
    private static String jumpTarget;
    private static final JumpInbox JUMPS = new JumpInbox();

    private DagNetwork() {}

    public enum Op {
        READ, ADD_NODE, REMOVE_NODE, ADD_EDGE, REMOVE_EDGE, SET_HELD, CLEAR_FILTER,
        BIND_RELAY, CLEAR_RELAY, TOGGLE_EDGE, TOGGLE_LINE, SET_POLICY,
        TOGGLE_HANDOFF, ADD_MEMBER, REMOVE_MEMBER, SET_DISPATCH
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
                    int a = readCanonicalVarInt(input), b = readCanonicalVarInt(input);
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
                case READ, ADD_NODE, TOGGLE_LINE -> unspecifiedFaces && unused(a) && unused(b);
                case REMOVE_NODE -> unspecifiedFaces && a >= 0 && unused(b);
                case BIND_RELAY -> unspecifiedFaces && a >= 0 && b >= 0;
                case REMOVE_EDGE, SET_HELD, CLEAR_FILTER, CLEAR_RELAY, TOGGLE_EDGE ->
                        unspecifiedFaces && a >= 0 && unused(b);
                case SET_POLICY -> unspecifiedFaces && a >= 0 && b == -1;
                case TOGGLE_HANDOFF, ADD_MEMBER -> unspecifiedFaces && a >= 0 && b == -1;
                case REMOVE_MEMBER -> unspecifiedFaces && a >= 0 && b > 0 && validMemberId(b);
                case SET_DISPATCH -> unspecifiedFaces && a >= 0 && index(b, DISPATCH.length);
                case ADD_EDGE -> a >= 0 && b >= 0
                        && (explicitFaces() || mediaType == MediaType.ITEM && unspecifiedFaces);
            };
        }

        private boolean explicitFaces() { return DagGraph.explicitFace(fromFace) && DagGraph.explicitFace(toFace); }
        private boolean validOnWire() { return valid() && (op != Op.ADD_EDGE || explicitFaces()); }

        @Override public Type<Request> type() { return ID; }
    }

    public record JumpRequest(HostToken host, UUID requestId, String expectedLine, int node, String peerLine,
                              int peerNode) implements CustomPacketPayload {
        public JumpRequest(String expectedLine, int node, String peerLine, int peerNode) {
            this(LiveLineNetwork.hostToken(), UUID.randomUUID(), expectedLine, node, peerLine, peerNode);
        }
        public static final Type<JumpRequest> ID = new Type<>(LiveLineNetwork.channel("dag_jump"));
        public static final StreamCodec<FriendlyByteBuf, JumpRequest> CODEC = StreamCodec.of((buf, jump) -> {
            if (!jump.valid()) throw new IllegalArgumentException("Invalid DAG jump");
            HostToken.CODEC.encode(buf, jump.host());
            buf.writeUUID(jump.requestId()).writeUtf(jump.expectedLine(), LiveLineNetwork.MAX_LINE_ID_LENGTH).writeVarInt(jump.node())
                    .writeUtf(jump.peerLine(), LiveLineNetwork.MAX_LINE_ID_LENGTH).writeVarInt(jump.peerNode());
        }, buf -> decodeBounded(buf, MAX_JUMP_BYTES, "DAG jump", in -> {
            var jump = new JumpRequest(HostToken.CODEC.decode(in), in.readUUID(), in.readUtf(LiveLineNetwork.MAX_LINE_ID_LENGTH),
                    readStableId(in, "jump source"), in.readUtf(LiveLineNetwork.MAX_LINE_ID_LENGTH),
                    readStableId(in, "jump destination"));
            if (!jump.valid()) throw new DecoderException("Invalid DAG jump");
            return jump;
        }));

        boolean valid() {
            return host != null && requestId != null && LiveLineNetwork.validLineId(expectedLine) && LiveLineNetwork.validLineId(peerLine)
                    && !expectedLine.equals(peerLine) && node >= 0 && peerNode >= 0;
        }

        @Override public Type<JumpRequest> type() { return ID; }
    }

    public record ReadRequest(HostToken host, UUID requestId, String line) implements CustomPacketPayload {
        public static final Type<ReadRequest> ID = new Type<>(LiveLineNetwork.channel("dag_read"));
        static final StreamCodec<FriendlyByteBuf, ReadRequest> CODEC = StreamCodec.of(
                (buf, read) -> {
                    HostToken.CODEC.encode(buf, read.host);
                    buf.writeUUID(read.requestId).writeUtf(read.line, LiveLineNetwork.MAX_LINE_ID_LENGTH);
                }, buf -> decodeBounded(buf, HostToken.MAX_WIRE_BYTES + UUID_BYTES + LiveLineNetwork.MAX_LINE_ID_LENGTH + 1,
                        "DAG read", input -> new ReadRequest(HostToken.CODEC.decode(input),
                                input.readUUID(), input.readUtf(LiveLineNetwork.MAX_LINE_ID_LENGTH))));

        public ReadRequest {
            if (requestId == null || !LiveLineNetwork.validLineId(line)) throw new IllegalArgumentException("Invalid DAG read");
        }

        @Override public Type<ReadRequest> type() { return ID; }
    }

    public record JumpResult(UUID requestId, Reply reply) {}

    static final class JumpInbox {
        private UUID expected;
        private Reply result;
        void begin(UUID requestId) { expected = requestId; result = null; }
        void receive(JumpResult message) {
            if (!message.requestId().equals(expected)) return;
            result = message.reply();
            expected = null;
        }
        Reply take() {
            var reply = result;
            result = null;
            return reply;
        }
    }

    public enum PeerDirection { DOWNSTREAM, UPSTREAM, BIDIRECTIONAL }
    public enum PeerState { RUNNING, PAUSED, BLOCKED }

    public record MemberView(int id, BlockPos pos, String status, UUID deviceId, Direction frontFace, boolean shared) {
        public MemberView { if (pos != null) pos = pos.immutable(); }

        public MemberView(int id, BlockPos pos, String status) {
            this(id, pos, status, null, Direction.NORTH, false);
        }

        public boolean lost() { return "lost".equals(status); }
    }

    public record PeerView(String lineId, String name, int nodeId, String direction, String state, String reason) {}

    public record NodeView(int id, String name, BlockPos pos, ResourceLocation block, Direction input, Direction output,
                           List<DagGraph.Port> ports, boolean handoff, ParallelDispatchMode mode,
                           List<MemberView> members, List<PeerView> peers, CanvasPosition layout) {
        public NodeView {
            ports = List.copyOf(ports);
            members = List.copyOf(members);
            peers = List.copyOf(peers);
            if (pos != null) pos = pos.immutable();
        }

        public NodeView(int id, String name, BlockPos pos, ResourceLocation block, Direction input, Direction output,
                        List<DagGraph.Port> ports, boolean handoff, ParallelDispatchMode mode,
                        List<MemberView> members, List<PeerView> peers) {
            this(id, name, pos, block, input, output, ports, handoff, mode, members, peers, null);
        }

        public NodeView(int id, String name, BlockPos pos, ResourceLocation block, Direction input, Direction output,
                        List<DagGraph.Port> ports) {
            this(id, name, pos, block, input, output, ports, false, ParallelDispatchMode.ROUND_ROBIN,
                    List.of(new MemberView(0, pos, "unknown")), List.of());
        }

        public NodeView(int id, String name, BlockPos pos, ResourceLocation block, Direction input, Direction output) {
            this(id, name, pos, block, input, output, List.of());
        }

        public Direction frontFace() { return members.getFirst().frontFace(); }
        public UUID deviceId() { return members.getFirst().deviceId(); }
        public boolean lost() { return members.getFirst().lost(); }
    }

    public record EdgeView(int id, int from, int to, List<String> allow, boolean enabled, int relay,
                           String state, int moved, MediaType type, int fromFace, int toFace,
                           EdgeRole role, int priority, ThresholdRule threshold, EdgeFilter filter) {
        public EdgeView { allow = List.copyOf(allow); }

        public EdgeView(int id, int from, int to, List<String> allow, boolean enabled, int relay, String state, int moved,
                        MediaType type, int fromFace, int toFace, EdgeRole role, int priority, ThresholdRule threshold) {
            this(id, from, to, allow, enabled, relay, state, moved, type, fromFace, toFace, role, priority, threshold, EdgeFilter.NONE);
        }

        public EdgeView(int id, int from, int to, List<String> allow, boolean enabled, int relay, String state, int moved,
                        MediaType type, int fromFace, int toFace) {
            this(id, from, to, allow, enabled, relay, state, moved, type, fromFace, toFace, EdgeRole.NORMAL, 0, ThresholdRule.NONE);
        }

        public EdgeView(int id, int from, int to, List<String> allow, boolean enabled, int relay, String state, int moved) {
            this(id, from, to, allow, enabled, relay, state, moved, MediaType.ITEM, DagGraph.DEFAULT_FACE, DagGraph.DEFAULT_FACE);
        }

        public DagGraph.Edge logicalEdge() {
            return new DagGraph.Edge(id, from, to, allow, enabled, relay, type, fromFace, toFace, role, priority, threshold, filter);
        }
    }

    public record Reply(String lineId, boolean running, List<NodeView> nodes, List<EdgeView> edges,
                        String diagnostic, ExecutionProfile profile, int blockedNode, int blockedEdge, int focusedNode,
                        Map<Integer, EdgeDiagnostic> xray, UUID revision, GraphState graphState) {
        public static final StreamCodec<FriendlyByteBuf, Reply> CODEC = StreamCodec.of(Reply::write,
                buf -> decodeBounded(buf, MAX_GRAPH_PACKET_BYTES, "DAG reply", Reply::read));

        public Reply {
            nodes = List.copyOf(nodes);
            edges = List.copyOf(edges);
            xray = Map.copyOf(xray);
        }

        public Reply(String lineId, boolean running, List<NodeView> nodes, List<EdgeView> edges, String diagnostic,
                     ExecutionProfile profile, int blockedNode, int blockedEdge, int focusedNode,
                     Map<Integer, EdgeDiagnostic> xray, UUID revision) {
            this(lineId, running, nodes, edges, diagnostic, profile, blockedNode, blockedEdge, focusedNode, xray, revision,
                    GraphState.COMPLETE);
        }

        public Reply(String lineId, boolean running, List<NodeView> nodes, List<EdgeView> edges, String diagnostic,
                     ExecutionProfile profile, int blockedNode, int blockedEdge, int focusedNode, Map<Integer, EdgeDiagnostic> xray) {
            this(lineId, running, nodes, edges, diagnostic, profile, blockedNode, blockedEdge, focusedNode, xray, null);
        }

        public Reply(String lineId, boolean running, List<NodeView> nodes, List<EdgeView> edges, String diagnostic,
                     ExecutionProfile profile, int blockedNode, int blockedEdge, int focusedNode, UUID revision) {
            this(lineId, running, nodes, edges, diagnostic, profile, blockedNode, blockedEdge, focusedNode, Map.of(), revision);
        }

        public Reply(String lineId, boolean running, List<NodeView> nodes, List<EdgeView> edges, String diagnostic) {
            this(lineId, running, nodes, edges, diagnostic, ExecutionProfile.DEFAULT);
        }

        public Reply(String lineId, boolean running, List<NodeView> nodes, List<EdgeView> edges, String diagnostic,
                     ExecutionProfile profile) {
            this(lineId, running, nodes, edges, diagnostic, profile, -1, -1);
        }

        public Reply(String lineId, boolean running, List<NodeView> nodes, List<EdgeView> edges, String diagnostic,
                     ExecutionProfile profile, int blockedNode, int blockedEdge) {
            this(lineId, running, nodes, edges, diagnostic, profile, blockedNode, blockedEdge, -1);
        }

        public Reply(String lineId, boolean running, List<NodeView> nodes, List<EdgeView> edges, String diagnostic,
                     ExecutionProfile profile, int blockedNode, int blockedEdge, int focusedNode) {
            this(lineId, running, nodes, edges, diagnostic, profile, blockedNode, blockedEdge, focusedNode, Map.of(), null);
        }

        private static void write(FriendlyByteBuf buf, Reply reply) {
            reply.validateEnvelope();
            if (!reply.hasTopology()) throw new IllegalArgumentException("Compact reply requires its own envelope");
            LiveLineNetwork.writeLineId(buf, reply.lineId());
            buf.writeBoolean(reply.running());
            PROFILE_CODEC.encode(buf, reply.profile());
            writeTopology(buf, reply.nodes(), reply.edges(), reply.profile());
            buf.writeUtf(reply.diagnostic(), MAX_KEY).writeVarInt(reply.blockedNode()).writeVarInt(reply.blockedEdge())
                    .writeVarInt(reply.focusedNode()).writeBoolean(reply.revision() != null);
            if (reply.revision() != null) buf.writeUUID(reply.revision());
            DagXrayCodec.write(buf, reply.xray());
        }

        private static Reply read(FriendlyByteBuf buf) {
            var line = LiveLineNetwork.readLineId(buf);
            boolean running = readFlag(buf, "DAG running");
            var profile = PROFILE_CODEC.decode(buf);
            var topology = readTopology(buf, profile);
            var diagnostic = buf.readUtf(MAX_KEY);
            int blockedNode = buf.readVarInt(), blockedEdge = buf.readVarInt(), focusedNode = buf.readVarInt();
            UUID revision = readFlag(buf, "DAG revision") ? buf.readUUID() : null;
            var reply = new Reply(line, running, topology.nodes(), topology.edges(), diagnostic, profile,
                    blockedNode, blockedEdge, focusedNode, DagXrayCodec.read(buf, topology.edges().size()), revision);
            reply.validateEnvelope();
            return reply;
        }

        void validateEnvelope() {
            if (lineId == null ? running || !nodes.isEmpty() || !edges.isEmpty() || revision != null
                    : !LiveLineNetwork.validLineId(lineId)) throw new IllegalArgumentException("Invalid DAG line id");
            if (!validKey(diagnostic)) throw new IllegalArgumentException("Invalid DAG diagnostic");
            if (graphState == null || !hasTopology() && (lineId == null || revision == null
                    || !nodes.isEmpty() || !edges.isEmpty() || !xray.isEmpty())) {
                throw new IllegalArgumentException("Invalid compact graph reply");
            }
            validateLocation(nodes, edges, blockedNode, blockedEdge);
            if (focusedNode != -1 && (!"ok".equals(diagnostic) || nodes.stream().noneMatch(node -> node.id() == focusedNode))) {
                throw new IllegalArgumentException("Invalid DAG focused node");
            }
            validatePeerLines(nodes, lineId);
            DagXrayCodec.validate(this);
        }

        public boolean hasTopology() { return graphState == GraphState.COMPLETE; }

        Reply withoutTopology(GraphState state) {
            if (lineId == null) return this;
            return new Reply(lineId, running, List.of(), List.of(), diagnostic, profile, -1, -1, -1, Map.of(), revision, state);
        }

        public DagGraph graph() {
            if (!hasTopology()) throw new IllegalStateException("Graph topology is not available");
            var logical = logicalTopology(nodes, edges);
            var layout = new HashMap<Integer, CanvasPosition>();
            for (var node : nodes) if (node.layout() != null) layout.put(node.id(), node.layout());
            return new DagGraph(logical.nodes(), logical.edges(), logical.ports(), logical.policies(), layout, profile);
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
                        .writeVarInt(profile.controllerRadius()).writeVarInt(profile.directRadius())
                        .writeVarInt(profile.maxParallelMembersPerNode()).writeVarInt(profile.maxHandoffPeersPerBuffer())
                        .writeVarInt(profile.chemicalBudgetPerTurn()).writeVarInt(profile.maxBackoffMultiplier());
            }, buf -> {
                int nodes = buf.readVarInt(), edges = buf.readVarInt(), depth = buf.readVarInt(), mask = buf.readVarInt();
                if ((mask & ~((1 << MEDIA.length) - 1)) != 0) throw new DecoderException("Invalid execution profile media");
                var allowed = EnumSet.noneOf(MediaType.class);
                for (var media : MEDIA) if ((mask & (1 << media.ordinal())) != 0) allowed.add(media);
                try {
                    return new ExecutionProfile(nodes, edges, depth, allowed, readFlag(buf, "execution profile feedback"),
                            readFlag(buf, "execution profile handoff"),
                            buf.readVarInt(), buf.readVarInt(), buf.readVarInt(), buf.readVarInt(), buf.readVarInt(),
                            buf.readVarInt(), buf.readVarInt(), buf.readVarInt(), buf.readVarInt(),
                            buf.readVarInt(), buf.readVarInt());
                } catch (IllegalArgumentException invalid) {
                    throw new DecoderException("Invalid execution profile", invalid);
                }
            });

    record Topology(List<NodeView> nodes, List<EdgeView> edges) {}

    static void writeTopology(FriendlyByteBuf buf, List<NodeView> nodes, List<EdgeView> edges, ExecutionProfile profile) {
        validateTopology(nodes, edges, profile);
        buf.writeVarInt(nodes.size());
        for (var node : nodes) writeNode(buf, node);
        buf.writeVarInt(edges.size());
        for (var edge : edges) writeEdge(buf, edge);
    }

    static void writeNode(FriendlyByteBuf buf, NodeView node) {
        if (node.pos() == null || !DagLineStore.validPosition(node.pos())) throw new IllegalArgumentException("Invalid DAG node position");
        buf.writeVarInt(node.id()).writeUtf(node.name(), MAX_NAME);
        buf.writeBlockPos(node.pos()).writeUtf(node.block().toString(), MAX_NAME);
        buf.writeEnum(node.input()).writeEnum(node.output());
        buf.writeVarInt(node.ports().size());
        for (var port : node.ports()) buf.writeEnum(port.type()).writeVarInt(port.face()).writeByte(port.mode());
        buf.writeBoolean(node.handoff()).writeEnum(node.mode()).writeVarInt(node.members().size());
        for (var member : node.members()) {
            if (member.pos() == null || !DagLineStore.validPosition(member.pos())) throw new IllegalArgumentException("Invalid DAG member position");
            buf.writeVarInt(member.id()).writeBlockPos(member.pos()).writeUtf(member.status(), MAX_KEY);
            buf.writeEnum(member.frontFace()).writeBoolean(member.deviceId() != null);
            if (member.deviceId() != null) buf.writeUUID(member.deviceId()).writeBoolean(member.shared());
        }
        buf.writeVarInt(node.peers().size());
        for (var peer : node.peers()) {
            buf.writeUtf(peer.lineId(), LiveLineNetwork.MAX_LINE_ID_LENGTH)
                    .writeUtf(peer.name(), LineSelection.MAX_NAME_LENGTH).writeVarInt(peer.nodeId())
                    .writeEnum(PeerDirection.valueOf(peer.direction())).writeEnum(PeerState.valueOf(peer.state()))
                    .writeEnum(BlockingReason.valueOf(peer.reason()));
        }
        buf.writeBoolean(node.layout() != null);
        if (node.layout() != null) buf.writeShort(node.layout().x()).writeShort(node.layout().y());
    }

    static void writeEdge(FriendlyByteBuf buf, EdgeView edge) {
        buf.writeVarInt(edge.id()).writeVarInt(edge.from()).writeVarInt(edge.to()).writeEnum(edge.type())
                .writeVarInt(edge.fromFace()).writeVarInt(edge.toFace());
        if (edge.filter().isEmpty()) {
            buf.writeVarInt(edge.allow().size());
            for (var filter : edge.allow()) buf.writeUtf(filter, DagGraph.maxFilterLength(edge.type()));
        } else {
            buf.writeVarInt(EdgeFilterCodec.MARKER);
            try {
                EdgeFilterCodec.write(new ByteBufOutputStream(buf), edge.filter());
            } catch (IOException impossible) {
                throw new UncheckedIOException(impossible);
            }
        }
        buf.writeBoolean(edge.enabled()).writeVarInt(edge.relay()).writeUtf(edge.state(), MAX_KEY).writeVarInt(edge.moved());
        writePolicy(buf, edge.role(), edge.priority(), edge.threshold());
    }

    static Topology readTopology(FriendlyByteBuf buf, ExecutionProfile profile) {
        int nodeCount = readRange(buf, 0, Math.min(profile.maxNodes(), buf.readableBytes()), "DAG node count");
        var nodes = new ArrayList<NodeView>(nodeCount);
        for (int i = 0; i < nodeCount; i++) nodes.add(readNode(buf, profile));
        int edgeCount = readRange(buf, 0, Math.min(profile.maxEdges(), buf.readableBytes()), "DAG edge count");
        var edges = new ArrayList<EdgeView>(edgeCount);
        for (int i = 0; i < edgeCount; i++) edges.add(readEdge(buf));
        validateTopology(nodes, edges, profile);
        return new Topology(nodes, edges);
    }

    static NodeView readNode(FriendlyByteBuf buf, ExecutionProfile profile) {
        int id = readStableId(buf, "DAG node id");
        var name = buf.readUtf(MAX_NAME);
        var pos = buf.readBlockPos();
        var rawBlock = buf.readUtf(MAX_NAME);
        var block = ResourceLocation.tryParse(rawBlock);
        if (block == null || !rawBlock.equals(block.toString())) throw new DecoderException("Invalid DAG block ID");
        var in = FACES[readFace(buf)];
        var out = FACES[readFace(buf)];
        int portCount = readRange(buf, 0, DagGraph.MAX_PORTS_PER_NODE, "DAG port count");
        var ports = new ArrayList<DagGraph.Port>(portCount);
        for (int p = 0; p < portCount; p++) {
            ports.add(new DagGraph.Port(id, readMedia(buf), readFace(buf), buf.readUnsignedByte()));
        }
        boolean handoff = readFlag(buf, "DAG handoff");
        var mode = DISPATCH[readRange(buf, 0, DISPATCH.length - 1, "DAG dispatch mode")];
        int memberCount = readRange(buf, 1, ExecutionProfile.MAX_PARALLEL_MEMBERS_PER_NODE, "DAG member count");
        var members = new ArrayList<MemberView>(memberCount);
        for (int m = 0; m < memberCount; m++) {
            int member = readRange(buf, 0, NodePolicy.MAX_MEMBER_ID, "DAG member id");
            var location = buf.readBlockPos();
            var status = buf.readUtf(MAX_KEY);
            var front = FACES[readRange(buf, 0, FACES.length - 1, "DAG member front")];
            var device = readFlag(buf, "DAG registry binding") ? buf.readUUID() : null;
            members.add(new MemberView(member, location, status, device, front, device != null && readFlag(buf, "DAG shared binding")));
        }
        int peerCount = readRange(buf, 0, handoff && profile.allowCrossCanvasHandoff()
                ? profile.maxHandoffPeersPerBuffer() : 0, "DAG peer count");
        var peers = new ArrayList<PeerView>(peerCount);
        for (int p = 0; p < peerCount; p++) {
            peers.add(new PeerView(buf.readUtf(LiveLineNetwork.MAX_LINE_ID_LENGTH),
                    buf.readUtf(LineSelection.MAX_NAME_LENGTH), readStableId(buf, "DAG peer node"),
                    PEER_DIRECTIONS[readRange(buf, 0, PEER_DIRECTIONS.length - 1, "DAG peer direction")].name(),
                    PEER_STATES[readRange(buf, 0, PEER_STATES.length - 1, "DAG peer state")].name(),
                    BLOCKING_REASONS[readRange(buf, 0, BLOCKING_REASONS.length - 1, "DAG peer reason")].name()));
        }
        var layout = readFlag(buf, "DAG canvas position") ? new CanvasPosition(buf.readUnsignedShort(), buf.readUnsignedShort()) : null;
        return new NodeView(id, name, pos, block, in, out, ports, handoff, mode, members, peers, layout);
    }

    static EdgeView readEdge(FriendlyByteBuf buf) {
        int id = readStableId(buf, "DAG edge id");
        int from = readStableId(buf, "DAG source id");
        int to = readStableId(buf, "DAG destination id");
        var type = readMedia(buf);
        int fromFace = readFace(buf), toFace = readFace(buf);
        int count = readRange(buf, 0, EdgeFilterCodec.MARKER, "DAG filter count");
        List<String> allow;
        var filter = EdgeFilter.NONE;
        if (count == EdgeFilterCodec.MARKER) {
            try {
                var registries = buf instanceof RegistryFriendlyByteBuf registry ? registry.registryAccess() : RegistryAccess.EMPTY;
                filter = EdgeFilterCodec.read(new ByteBufInputStream(buf), type, registries);
                allow = List.of();
            } catch (IOException malformed) {
                throw new DecoderException("Invalid DAG edge filter", malformed);
            }
        } else {
            if (count > (type == MediaType.ENERGY ? 0 : DagGraph.MAX_ALLOW)) throw new DecoderException("Invalid DAG filter count");
            var legacy = new ArrayList<String>(count);
            for (int j = 0; j < count; j++) legacy.add(buf.readUtf(DagGraph.maxFilterLength(type)));
            allow = legacy;
        }
        boolean enabled = readFlag(buf, "DAG edge enabled");
        int relay = readRange(buf, -1, Integer.MAX_VALUE, "DAG relay id");
        var state = buf.readUtf(MAX_KEY);
        int moved = buf.readVarInt();
        var policy = readPolicy(buf);
        return new EdgeView(id, from, to, allow, enabled, relay, state, moved, type, fromFace, toFace,
                policy.role(), policy.priority(), policy.threshold(), filter);
    }

    static void validateTopology(List<NodeView> nodes, List<EdgeView> edges, ExecutionProfile profile) {
        if (profile == null || nodes.size() > profile.maxNodes() || edges.size() > profile.maxEdges()) {
            throw new IllegalArgumentException("DAG exceeds profile limits");
        }
        var positions = new HashSet<BlockPos>();
        var deviceIds = new HashSet<UUID>();
        for (var node : nodes) {
            if (node.id() < 0 || !validName(node.name()) || node.pos() == null || node.block() == null
                    || node.block().getNamespace().isEmpty() || node.block().getPath().isEmpty()
                    || node.block().toString().length() > MAX_NAME || node.input() == null || node.output() == null
                    || node.ports().size() > DagGraph.MAX_PORTS_PER_NODE
                    || node.ports().stream().anyMatch(port -> port.node() != node.id())) {
                throw new IllegalArgumentException("Invalid DAG node view");
            }
            validateNodeBindings(node, positions, deviceIds, profile);
        }
        for (var edge : edges) {
            if (edge.moved() < 0 || !validKey(edge.state())
                    || !DagGraph.explicitFace(edge.fromFace()) || !DagGraph.explicitFace(edge.toFace())
                    || !validPolicy(edge.role(), edge.priority(), edge.threshold())) {
                throw new IllegalArgumentException("Invalid DAG edge view");
            }
        }
        var logical = logicalTopology(nodes, edges);
        DagGraph.validateTopology(logical.nodes(), logical.edges(), logical.ports(), logical.policies(), profile);
    }

    private static void validateNodeBindings(NodeView node, HashSet<BlockPos> positions, HashSet<UUID> deviceIds,
                                             ExecutionProfile profile) {
        if (node.mode() == null || node.members().isEmpty() || node.members().size() > ExecutionProfile.MAX_PARALLEL_MEMBERS_PER_NODE
                || node.members().getFirst().id() != 0 || !node.pos().equals(node.members().getFirst().pos())
                || node.handoff() && !profile.allowCrossCanvasHandoff() || !node.handoff() && !node.peers().isEmpty()
                || node.peers().size() > profile.maxHandoffPeersPerBuffer()) {
            throw new IllegalArgumentException("Invalid DAG node bindings");
        }
        long ids = 0;
        for (var member : node.members()) {
            var pos = member.pos();
            if (!validMemberId(member.id()) || pos == null || !DagLineStore.validPosition(pos) || (!member.lost() && !positions.add(pos))
                    || (ids & (1L << member.id())) != 0 || !validKey(member.status())
                    || member.frontFace() == null || !member.frontFace().getAxis().isHorizontal()
                    || (member.deviceId() == null ? member.shared() || member.lost() : !deviceIds.add(member.deviceId()))) {
                throw new IllegalArgumentException("Invalid DAG member");
            }
            ids |= 1L << member.id();
        }
        var peers = new HashSet<String>();
        for (var peer : node.peers()) {
            if (!LiveLineNetwork.validLineId(peer.lineId()) || !peers.add(peer.lineId()) || peer.name() == null
                    || LineSelection.validateDraft(peer.name()) != LineSelection.NameValidity.VALID
                    || peer.nodeId() < 0 || peer.direction() == null || peer.state() == null || peer.reason() == null) {
                throw new IllegalArgumentException("Invalid DAG peer");
            }
            PeerDirection.valueOf(peer.direction());
            boolean blocked = PeerState.valueOf(peer.state()) == PeerState.BLOCKED;
            boolean hasReason = BlockingReason.valueOf(peer.reason()) != BlockingReason.NONE;
            if (blocked != hasReason) {
                throw new IllegalArgumentException("Invalid DAG peer state");
            }
        }
    }

    static void validatePeerLines(List<NodeView> nodes, String ownLine) {
        if (ownLine == null) return;
        for (var node : nodes) {
            if (node.peers().stream().anyMatch(peer -> ownLine.equals(peer.lineId()))) {
                throw new IllegalArgumentException("A DAG peer cannot refer to its own line");
            }
        }
    }

    private record LogicalTopology(List<Integer> nodes, List<DagGraph.Edge> edges, List<DagGraph.Port> ports,
                                   Map<Integer, NodePolicy> policies) {}

    private static LogicalTopology logicalTopology(List<NodeView> nodes, List<EdgeView> edges) {
        var policies = new HashMap<Integer, NodePolicy>();
        for (var node : nodes) {
            var policy = new NodePolicy(node.handoff(), node.mode(), node.members().stream()
                    .filter(member -> member.id() != 0).map(MemberView::id).toList());
            if (!policy.equals(NodePolicy.DEFAULT)) policies.put(node.id(), policy);
        }
        return new LogicalTopology(nodes.stream().map(NodeView::id).toList(),
                edges.stream().map(EdgeView::logicalEdge).toList(),
                nodes.stream().flatMap(node -> node.ports().stream()).toList(), policies);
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

    public static boolean readFlag(FriendlyByteBuf buf, String field) {
        int value = buf.readUnsignedByte();
        if (value > 1) throw new DecoderException("Invalid " + field);
        return value == 1;
    }

    public static <T> T decodeBounded(FriendlyByteBuf buf, int max, String label, Function<FriendlyByteBuf, T> read) {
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
    private static boolean validMemberId(int id) { return id >= 0 && id <= NodePolicy.MAX_MEMBER_ID; }
    private static boolean unused(int value) { return value == -1 || value == 0; }

    static int readRange(FriendlyByteBuf buf, int min, int max, String field) {
        int value = readCanonicalVarInt(buf);
        if (value < min || value > max) throw new DecoderException("Invalid " + field);
        return value;
    }

    static int readCanonicalVarInt(FriendlyByteBuf buf) {
        int start = buf.readerIndex();
        int value = buf.readVarInt();
        int size = buf.readerIndex() - start;
        if (size != VarInt.getByteSize(value) || size == 5 && buf.getUnsignedByte(start + 4) > 15) {
            throw new DecoderException("Invalid VarInt encoding");
        }
        return value;
    }

    public static int readStableId(FriendlyByteBuf buf, String field) {
        return readRange(buf, 0, Integer.MAX_VALUE, field);
    }

    public static Reply takeReply() {
        var reply = latest;
        latest = null;
        return reply;
    }

    public static void requestRead(String line) {
        requestRead(LiveLineNetwork.hostToken(), line);
    }

    public static void requestRead(HostToken host, String line) {
        if (host == null || !host.equals(LiveLineNetwork.hostToken())) return;
        clearRead();
        waitingRead = new ReadRequest(host, UUID.randomUUID(), line);
        PacketDistributor.sendToServer(waitingRead);
    }

    public static void clearRead() {
        waitingRead = null;
        latest = null;
        PagedNetwork.cancel(PagedWire.Kind.READ);
    }

    public static boolean readInProgress() { return PagedNetwork.inProgress(PagedWire.Kind.READ); }
    public static boolean jumpInProgress() { return PagedNetwork.inProgress(PagedWire.Kind.JUMP); }

    static boolean expectsRead(UUID id, String line) {
        return waitingRead != null && waitingRead.requestId().equals(id) && (line == null || waitingRead.line().equals(line));
    }

    static void receiveRead(Reply reply) {
        waitingRead = null;
        latest = reply;
    }

    public static void jump(String expectedLine, int node, String peerLine, int peerNode) {
        jump(LiveLineNetwork.hostToken(), expectedLine, node, peerLine, peerNode);
    }

    public static void jump(HostToken host, String expectedLine, int node, String peerLine, int peerNode) {
        if (host == null || !host.equals(LiveLineNetwork.hostToken())) return;
        var jump = new JumpRequest(host, UUID.randomUUID(), expectedLine, node, peerLine, peerNode);
        if (jump.valid()) {
            clearJump();
            JUMPS.begin(jump.requestId());
            jumpTarget = peerLine;
            PacketDistributor.sendToServer(jump);
        }
    }

    public static Reply takeJumpReply() { return JUMPS.take(); }
    public static void clearJump() {
        JUMPS.begin(null);
        jumpTarget = null;
        PagedNetwork.cancel(PagedWire.Kind.JUMP);
    }

    static boolean expectsJump(UUID id, String line) {
        return id.equals(JUMPS.expected) && (line == null || line.equals(jumpTarget));
    }

    static void receiveJump(UUID id, Reply value) { JUMPS.receive(new JumpResult(id, value)); }

    static Reply handleRead(ServerPlayer player, Request request) {
        if (request == null || request.op() != Op.READ || !request.valid()) return DagLineView.emptyReply("invalid");
        if (!LineRequestLimits.admit(player, LineRequestLimits.Lane.DAG_READ)) return DagLineView.emptyReply("throttled");
        return DagLineView.read(player, request.expectedLine());
    }

    static Reply handleJump(ServerPlayer player, JumpRequest request) {
        if (!LineRequestLimits.admit(player, LineRequestLimits.Lane.DAG_JUMP)) return DagLineView.emptyReply("throttled");
        return CanvasEditService.jump(player, request);
    }

    static void register(PayloadRegistrar registrar) {
        DagFilterNetwork.register(registrar);
        registrar.playToServer(ReadRequest.ID, ReadRequest.CODEC, (request, context) -> {
            if (context.player() instanceof ServerPlayer player && LiveLineNetwork.supports(player, PagedWire.Page.ID)) {
                var reply = LineRequestLimits.admit(player, LineRequestLimits.Lane.DAG_READ)
                        ? DagLineView.read(player, request.host(), request.line()) : DagLineView.emptyReply("throttled");
                PagedNetwork.sendReply(player, PagedWire.Kind.READ, request.host(), request.requestId(), reply);
            }
        });
        registrar.playToServer(JumpRequest.ID, JumpRequest.CODEC, (jump, context) -> {
            if (context.player() instanceof ServerPlayer player && LiveLineNetwork.supports(player, PagedWire.Page.ID)) {
                var reply = handleJump(player, jump);
                PagedNetwork.sendReply(player, PagedWire.Kind.JUMP, jump.host(), jump.requestId(), reply);
                if (reply.lineId() != null && "ok".equals(reply.diagnostic())) LiveLineNetwork.syncActive(player);
            }
        });
    }
}
