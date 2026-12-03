package dev.autoui.logistics;

import dev.autoui.logistics.dag.DagGraph;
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
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

public final class DagNetwork {
    public static final int MAX_NODES = DagGraph.MAX_NODES, MAX_EDGES = DagGraph.MAX_EDGES;
    private static final int MAX_FILTERS = DagGraph.MAX_ALLOW, MAX_ITEM = DagGraph.MAX_ITEM_ID_LENGTH;
    private static final int MAX_NAME = 256, MAX_KEY = 32;
    private static final Pattern ITEM_ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9/._-]+");
    private static final Pattern KEY = Pattern.compile("[a-z][a-z0-9_]*");
    private static Reply latest;

    private DagNetwork() {}

    public enum Op {
        READ, ADD_NODE, REMOVE_NODE, ADD_EDGE, REMOVE_EDGE, SET_HELD, CLEAR_FILTER,
        BIND_RELAY, CLEAR_RELAY, TOGGLE_EDGE, TOGGLE_LINE, QUICK_CONNECT
    }

    public record Request(String expectedLine, Op op, int a, int b) implements CustomPacketPayload {
        public static final Type<Request> ID = new Type<>(LiveLineNetwork.channel("dag_request"));
        public static final StreamCodec<FriendlyByteBuf, Request> CODEC = StreamCodec.of(
                (buf, request) -> {
                    if (!request.valid()) throw new IllegalArgumentException("Invalid DAG request");
                    buf.writeUtf(request.expectedLine(), LiveLineNetwork.MAX_LINE_ID_LENGTH)
                            .writeEnum(request.op()).writeVarInt(request.a()).writeVarInt(request.b());
                }, buf -> {
                    var line = buf.readUtf(LiveLineNetwork.MAX_LINE_ID_LENGTH);
                    var op = Op.values()[readRange(buf, 0, Op.values().length - 1, "DAG operation")];
                    var request = new Request(line, op, buf.readVarInt(), buf.readVarInt());
                    if (!request.valid()) throw new DecoderException("Invalid DAG request");
                    return request;
                });

        public boolean valid() {
            if (!LiveLineNetwork.validLineId(expectedLine) || op == null) return false;
            return switch (op) {
                case READ, ADD_NODE, TOGGLE_LINE, QUICK_CONNECT -> unused(a) && unused(b);
                case REMOVE_NODE -> index(a, MAX_NODES) && unused(b);
                case ADD_EDGE -> index(a, MAX_NODES) && index(b, MAX_NODES);
                case BIND_RELAY -> index(a, MAX_EDGES) && index(b, MAX_NODES);
                case REMOVE_EDGE, SET_HELD, CLEAR_FILTER, CLEAR_RELAY, TOGGLE_EDGE -> index(a, MAX_EDGES) && unused(b);
            };
        }

        @Override public Type<Request> type() { return ID; }
    }

    public record NodeView(int id, String name, BlockPos pos, ResourceLocation block, Direction input, Direction output) {}

    public record EdgeView(int id, int from, int to, List<String> allow, boolean enabled, int relay,
                           String state, int moved) {
        public EdgeView { allow = List.copyOf(allow); }
    }

    public record Reply(String lineId, boolean running, List<NodeView> nodes, List<EdgeView> edges,
                        String diagnostic) implements CustomPacketPayload {
        public static final Type<Reply> ID = new Type<>(LiveLineNetwork.channel("dag_reply"));
        public static final StreamCodec<FriendlyByteBuf, Reply> CODEC = StreamCodec.of(Reply::write, Reply::read);

        public Reply {
            nodes = List.copyOf(nodes);
            edges = List.copyOf(edges);
        }

        @Override public Type<Reply> type() { return ID; }

        private static void write(FriendlyByteBuf buf, Reply reply) {
            reply.validateEnvelope();
            LiveLineNetwork.writeLineId(buf, reply.lineId());
            buf.writeBoolean(reply.running());
            writeTopology(buf, reply.nodes(), reply.edges());
            buf.writeUtf(reply.diagnostic(), MAX_KEY);
        }

        private static Reply read(FriendlyByteBuf buf) {
            var line = LiveLineNetwork.readLineId(buf);
            boolean running = buf.readBoolean();
            var topology = readTopology(buf);
            var reply = new Reply(line, running, topology.nodes(), topology.edges(), buf.readUtf(MAX_KEY));
            try {
                reply.validateEnvelope();
            } catch (IllegalArgumentException e) {
                throw new DecoderException("Invalid DAG reply", e);
            }
            return reply;
        }

        private void validateEnvelope() {
            if (lineId == null ? running || !nodes.isEmpty() || !edges.isEmpty()
                    : !LiveLineNetwork.validLineId(lineId)) throw new IllegalArgumentException("Invalid DAG line id");
            if (!validKey(diagnostic)) throw new IllegalArgumentException("Invalid DAG diagnostic");
        }

        public DagGraph graph() {
            return logicalGraph(nodes, edges);
        }
    }

    record Topology(List<NodeView> nodes, List<EdgeView> edges) {}

    static void writeTopology(FriendlyByteBuf buf, List<NodeView> nodes, List<EdgeView> edges) {
        validateTopology(nodes, edges);
        buf.writeVarInt(nodes.size());
        for (var node : nodes) {
            buf.writeVarInt(node.id()).writeUtf(node.name(), MAX_NAME);
            buf.writeBlockPos(node.pos()).writeUtf(node.block().toString(), MAX_NAME);
            buf.writeEnum(node.input()).writeEnum(node.output());
        }
        buf.writeVarInt(edges.size());
        for (var edge : edges) {
            buf.writeVarInt(edge.id()).writeVarInt(edge.from()).writeVarInt(edge.to()).writeVarInt(edge.allow().size());
            for (var item : edge.allow()) buf.writeUtf(item, MAX_ITEM);
            buf.writeBoolean(edge.enabled()).writeVarInt(edge.relay()).writeUtf(edge.state(), MAX_KEY).writeVarInt(edge.moved());
        }
    }

    static Topology readTopology(FriendlyByteBuf buf) {
        int nodeCount = readRange(buf, 0, MAX_NODES, "DAG node count");
        var nodes = new ArrayList<NodeView>(nodeCount);
        for (int i = 0; i < nodeCount; i++) {
            int id = readRange(buf, 0, MAX_NODES - 1, "DAG node id");
            var name = buf.readUtf(MAX_NAME);
            var pos = buf.readBlockPos();
            var block = ResourceLocation.tryParse(buf.readUtf(MAX_NAME));
            var faces = Direction.values();
            nodes.add(new NodeView(id, name, pos, block, faces[readRange(buf, 0, faces.length - 1, "DAG input face")],
                    faces[readRange(buf, 0, faces.length - 1, "DAG output face")]));
        }
        int edgeCount = readRange(buf, 0, MAX_EDGES, "DAG edge count");
        var edges = new ArrayList<EdgeView>(edgeCount);
        for (int i = 0; i < edgeCount; i++) {
            int id = readRange(buf, 0, MAX_EDGES - 1, "DAG edge id");
            int from = readRange(buf, 0, MAX_NODES - 1, "DAG source id");
            int to = readRange(buf, 0, MAX_NODES - 1, "DAG destination id");
            int count = readRange(buf, 0, MAX_FILTERS, "DAG filter count");
            var allow = new ArrayList<String>(count);
            for (int j = 0; j < count; j++) allow.add(buf.readUtf(MAX_ITEM));
            edges.add(new EdgeView(id, from, to, allow, buf.readBoolean(),
                    readRange(buf, -1, MAX_NODES - 1, "DAG relay id"), buf.readUtf(MAX_KEY), buf.readVarInt()));
        }
        try {
            validateTopology(nodes, edges);
        } catch (IllegalArgumentException invalid) {
            throw new DecoderException("Invalid DAG topology", invalid);
        }
        return new Topology(nodes, edges);
    }

    private static void validateTopology(List<NodeView> nodes, List<EdgeView> edges) {
        if (nodes.size() > MAX_NODES || edges.size() > MAX_EDGES) throw new IllegalArgumentException("DAG exceeds limits");
        var positions = new HashSet<BlockPos>();
        for (var node : nodes) {
            if (!validName(node.name()) || node.pos() == null || !positions.add(node.pos()) || node.block() == null
                    || node.block().getPath().isEmpty() || node.block().toString().length() > MAX_NAME
                    || node.input() == null || node.output() == null) {
                throw new IllegalArgumentException("Invalid DAG node view");
            }
        }
        for (var edge : edges) {
            if (edge.moved() < 0 || !validKey(edge.state()) || edge.allow().size() > MAX_FILTERS
                    || edge.allow().stream().anyMatch(item -> item.length() > MAX_ITEM || !ITEM_ID.matcher(item).matches())) {
                throw new IllegalArgumentException("Invalid DAG edge view");
            }
        }
        logicalGraph(nodes, edges);
    }

    private static DagGraph logicalGraph(List<NodeView> nodes, List<EdgeView> edges) {
        return new DagGraph(nodes.stream().map(NodeView::id).toList(), edges.stream()
                .map(e -> new DagGraph.Edge(e.id(), e.from(), e.to(), e.allow(), e.enabled(), e.relay())).toList());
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
