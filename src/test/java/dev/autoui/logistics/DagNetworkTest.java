package dev.autoui.logistics;

import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static dev.autoui.logistics.dag.MediaType.ENERGY;
import static dev.autoui.logistics.dag.MediaType.FLUID;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DagNetworkTest {
    @Test
    void clientboundPacketsRejectTrailingData() {
        withBuffer(buf -> {
            Reply.CODEC.encode(buf, new Reply(null, false, List.of(), List.of(), "denied"));
            buf.writeByte(0);
            assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
        });
        withBuffer(buf -> {
            LiveLineNetwork.Snapshot.CODEC.encode(buf,
                    LiveLineNetwork.Snapshot.empty(LiveLineNetwork.BlockingReason.CONTROLLER_REQUIRED, null));
            buf.writeByte(0);
            assertThrows(DecoderException.class, () -> LiveLineNetwork.Snapshot.CODEC.decode(buf));
        });
    }

    @Test
    void allDagOperationsRoundTripOnDistinctV20Channels() {
        assertEquals("autoui:dag_request_v20", Request.ID.id().toString());
        assertEquals("autoui:dag_reply_v20", Reply.ID.id().toString());
        for (var op : Op.values()) {
            var request = switch (op) {
                case ADD_NODE -> new Request("line-42", op, -1, -1, ENERGY, -1, -1);
                case READ, TOGGLE_LINE, QUICK_CONNECT -> new Request("line-42", op, -1, -1);
                case REMOVE_NODE -> new Request("line-42", op, 31, -1);
                case ADD_EDGE -> new Request("line-42", op, 31, 8, FLUID, 5, 0, EdgeRole.FEEDBACK, 2,
                        new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.PERCENT, 50));
                case BIND_RELAY -> new Request("line-42", op, 47, 31);
                case SET_POLICY -> new Request("line-42", op, 47, -1, ITEM, -1, -1, EdgeRole.OVERFLOW, 3,
                        new ThresholdRule(ThresholdRule.Mode.SOURCE_ABOVE, ThresholdRule.Unit.ABSOLUTE, Integer.MAX_VALUE));
                default -> new Request("line-42", op, 47, -1);
            };
            withBuffer(buf -> {
                Request.CODEC.encode(buf, request);
                assertEquals(request, Request.CODEC.decode(buf));
                assertEquals(0, buf.readableBytes());
            });
        }
    }

    @Test
    void acceptsAnExplicitPolicyEditAndRejectsMalformedPolicies() {
        withBuffer(buf -> {
            writePolicyEdit(buf, -1, 1, 3, 1, 1, 50);
            var request = Request.CODEC.decode(buf);
            assertEquals(Op.SET_POLICY, request.op());
            assertEquals(17, request.a());
            assertEquals(EdgeRole.FEEDBACK, request.role());
            assertEquals(3, request.priority());
            assertEquals(new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.PERCENT, 50),
                    request.threshold());
        });
        for (int[] fields : new int[][] {
                {0, 1, 3, 1, 1, 50}, {-1, 3, 3, 1, 1, 50}, {-1, 1, 4, 1, 1, 50},
                {-1, 1, 3, 3, 1, 50}, {-1, 1, 3, 1, 2, 50}, {-1, 1, 3, 1, 1, 0},
                {-1, 1, 3, 1, 1, 100}, {-1, 1, 3, 0, 1, 0}, {-1, 1, 3, 0, 0, 1}
        }) {
            withBuffer(buf -> {
                writePolicyEdit(buf, fields[0], fields[1], fields[2], fields[3], fields[4], fields[5]);
                assertThrows(DecoderException.class, () -> Request.CODEC.decode(buf));
            });
        }
    }

    @Test
    void operationsThatDoNotEditPoliciesCannotCarryOne() {
        withBuffer(buf -> {
            buf.writeUtf("line-1").writeEnum(Op.ADD_NODE).writeVarInt(-1).writeVarInt(-1)
                    .writeEnum(ITEM).writeVarInt(-1).writeVarInt(-1);
            buf.writeByte(0).writeByte(1).writeByte(0).writeByte(0).writeInt(0);
            assertThrows(DecoderException.class, () -> Request.CODEC.decode(buf));
        });
    }

    @Test
    void oversizedIdsAndUnknownOperationsAreRejectedOnTheWire() {
        for (var bad : List.of(new Request("foreign", Op.READ, -1, -1),
                new Request("line-1", Op.ADD_EDGE, 32, 0, ITEM, 0, 0), new Request("line-1", Op.REMOVE_EDGE, 48, -1),
                new Request("line-1", Op.BIND_RELAY, 23, -1), new Request("line-1", Op.READ, Integer.MAX_VALUE, 0),
                new Request("line-1", Op.QUICK_CONNECT, 1, -1),
                new Request("line-1", Op.ADD_NODE, -1, -1, FLUID, 1, -1),
                new Request("line-1", Op.ADD_EDGE, 1, 2, FLUID, 0, -1),
                new Request("line-1", Op.ADD_EDGE, 1, 2, FLUID, 0, 6),
                new Request("line-1", Op.SET_HELD, 1, -1, ITEM, 0, -1))) {
            withBuffer(buf -> {
                assertThrows(IllegalArgumentException.class, () -> Request.CODEC.encode(buf, bad));
                writeRequest(buf, bad);
                assertThrows(DecoderException.class, () -> Request.CODEC.decode(buf));
            });
        }
        withBuffer(buf -> {
            buf.writeUtf("line-1").writeVarInt(255).writeVarInt(0).writeVarInt(0);
            assertThrows(DecoderException.class, () -> Request.CODEC.decode(buf));
        });
        withBuffer(buf -> {
            buf.writeUtf("line-1").writeEnum(Op.ADD_NODE).writeVarInt(-1).writeVarInt(-1).writeVarInt(3);
            assertThrows(DecoderException.class, () -> Request.CODEC.decode(buf));
        });
    }

    @Test
    void requiresExplicitEdgeFacesOnTheWireAndRejectsTheOldRequestBody() {
        var internal = new Request("line-1", Op.ADD_EDGE, 0, 1);
        assertTrue(internal.valid());
        withBuffer(buf -> {
            assertThrows(IllegalArgumentException.class, () -> Request.CODEC.encode(buf, internal));
            writeRequest(buf, internal);
            assertThrows(DecoderException.class, () -> Request.CODEC.decode(buf));
        });
        withBuffer(buf -> {
            buf.writeUtf("line-1").writeEnum(Op.READ).writeVarInt(-1).writeVarInt(-1)
                    .writeEnum(ITEM).writeVarInt(-1).writeVarInt(-1);
            assertThrows(DecoderException.class, () -> Request.CODEC.decode(buf));
        });
        withBuffer(buf -> {
            Request.CODEC.encode(buf, new Request("line-1", Op.READ, -1, -1));
            buf.writeByte(0);
            assertThrows(DecoderException.class, () -> Request.CODEC.decode(buf));
        });
    }

    @Test
    void reportsAnOverlongOperationVarIntAsADecodeError() {
        withBuffer(buf -> {
            buf.writeUtf("line-1");
            for (int i = 0; i < 6; i++) buf.writeByte(0x80);
            assertThrows(DecoderException.class, () -> Request.CODEC.decode(buf));
        });
    }

    @Test
    void largestServerboundDagRequestFitsIn55Bytes() {
        var request = new Request("line-9223372036854775807", Op.ADD_NODE, -1, -1, FLUID, -1, -1);
        withBuffer(buf -> {
            Request.CODEC.encode(buf, request);
            assertEquals(55, buf.readableBytes());
            assertEquals(request, Request.CODEC.decode(buf));
            buf.clear();
            Request.CODEC.encode(buf, request);
            buf.writeByte(0);
            assertThrows(DecoderException.class, () -> Request.CODEC.decode(buf));
        });
    }

    @Test
    void maximumReplyRoundTripsEveryEdgeFieldWithoutKeepingMutableLists() {
        var nodes = new ArrayList<>(maximumNodes());
        var edges = new ArrayList<>(maximumEdges());
        var reply = new Reply("line-9223372036854775807", true, nodes, edges, "x".repeat(32),
                widestProfileInterval(), -1, -1);
        nodes.clear();
        edges.clear();
        withBuffer(buf -> {
            Reply.CODEC.encode(buf, reply);
            assertEquals(187_116, buf.readableBytes());
            var decoded = Reply.CODEC.decode(buf);
            assertEquals(32, decoded.nodes().size());
            assertEquals(18, decoded.nodes().getLast().ports().size());
            assertEquals(48, decoded.edges().size());
            assertEquals(16, decoded.edges().getLast().allow().size());
            assertEquals(reply, decoded);
            assertEquals(0, buf.readableBytes());
        });
    }

    @Test
    void replyRoundTripsRestrictionsAndLocalizesTheActualFaultingEndpoint() {
        var graph = List.of(node(3, "source"), node(7, "target"), node(9, "another device"));
        var edges = List.of(edge(47, 3, 7, List.of("minecraft:stone")));
        var profile = new ExecutionProfile(3, 1, 2, Set.of(ITEM), false, false, 2, 3, 0, 0, 40, 32, 64);
        var reply = new Reply("line-1", true, graph, edges, "held", profile, 7, 47);
        withBuffer(buf -> {
            Reply.CODEC.encode(buf, reply);
            assertEquals(reply, Reply.CODEC.decode(buf));
        });
        reject(new Reply("line-1", true, graph, edges, "held", profile, 9, 47));
        reject(new Reply("line-1", true, graph, edges, "held", profile, 7, 46));
        reject(new Reply("line-1", true, graph, edges, "held",
                new ExecutionProfile(3, 1, 2, Set.of(FLUID), false, false, 2, 3, 0, 0, 40, 32, 64), 7, 47));
    }

    @Test
    void replyRoundTripsAFeedbackLoopWithANonFaultThresholdState() {
        var nodes = List.of(node(0, "buffer"), node(1, "processor"));
        var back = new EdgeView(1, 1, 0, List.of(), true, -1, "threshold_met", 0, ITEM, 5, 5,
                EdgeRole.FEEDBACK, 3, new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.PERCENT, 50));
        var edges = List.of(edge(0, 0, 1, List.of()), back);
        var reply = new Reply("line-1", true, nodes, edges, "ok");
        withBuffer(buf -> {
            Reply.CODEC.encode(buf, reply);
            var decoded = Reply.CODEC.decode(buf);
            assertEquals(reply, decoded);
            assertEquals(back.threshold(), decoded.graph().edges().getLast().threshold());
        });
        reject(new Reply("line-1", false, nodes, edges, "ok",
                new ExecutionProfile(2, 2, 2, Set.of(ITEM), false, false, 2, 3, 0, 0, 40, 32, 64)));
    }

    @Test
    void inaccessibleReplyDoesNotNeedToDiscloseTheActiveLine() {
        var reply = new Reply(null, false, List.of(), List.of(), "denied");
        withBuffer(buf -> {
            Reply.CODEC.encode(buf, reply);
            assertEquals(reply, Reply.CODEC.decode(buf));
        });
    }

    @Test
    void collectionCountsAreCheckedBeforeAllocatingOrReadingEntries() {
        for (int count : new int[] {-1, 33, Integer.MAX_VALUE}) {
            withBuffer(buf -> {
                header(buf).writeVarInt(count);
                assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
            });
        }
        withBuffer(buf -> {
            header(buf).writeVarInt(0).writeVarInt(49);
            assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
        });
        withBuffer(buf -> {
            header(buf).writeVarInt(0).writeVarInt(1);
            buf.writeVarInt(0).writeVarInt(0).writeVarInt(1).writeEnum(FLUID)
                    .writeVarInt(0).writeVarInt(1).writeVarInt(17);
            assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
        });
        withBuffer(buf -> {
            header(buf).writeVarInt(1);
            writeNodeHeader(buf, node(0, "source"));
            buf.writeVarInt(19);
            assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
        });
        withBuffer(buf -> {
            buf.writeZero(192 * 1024 + 1);
            assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
        });
    }

    @Test
    void corruptTopologyIsRejectedAtBothCodecBoundaries() {
        var nodes = IntStream.range(0, 9).mapToObj(i -> node(i, "minecraft:barrel")).toList();
        var tooDeep = IntStream.range(0, 8).mapToObj(i -> edge(i, i, i + 1, List.of())).toList();
        reject(new Reply("line-1", false, nodes, tooDeep, "ok"));
        reject(new Reply("line-1", false, nodes, List.of(edge(0, 0, 1, List.of()), edge(1, 1, 0, List.of())), "ok"));
        reject(new Reply("line-1", false, nodes, List.of(edge(0, 0, 0, List.of())), "ok"));
        reject(new Reply("line-1", false, nodes, List.of(edge(0, 0, 9, List.of())), "ok"));
        reject(new Reply("line-1", false, nodes, List.of(edge(0, 0, 2, List.of()), edge(1, 0, 2, List.of())), "ok"));
        reject(new Reply("line-1", false, nodes, List.of(edge(0, 0, 2, List.of()), edge(0, 1, 2, List.of())), "ok"));
        reject(new Reply("line-1", false, List.of(nodes.getFirst(), nodes.getFirst()), List.of(), "ok"));
        reject(new Reply("line-1", false, nodes, List.of(new EdgeView(0, 0, 1, List.of(), true, 9, "ok", 0,
                ITEM, 5, 5)), "ok"));
    }

    @Test
    void rejectsMalformedItemIdsDiagnosticsAndMovementCounts() {
        var nodes = List.of(node(0, "minecraft:chest"), node(1, "minecraft:barrel"));
        for (var edge : List.of(edge(0, 0, 1, List.of("invalid item")),
                edge(0, 0, 1, List.of("m:" + "a".repeat(127))),
                edge(0, 0, 1, List.of("minecraft:stone#" + "a".repeat(64))),
                new EdgeView(0, 0, 1, List.of(), false, -1, "raw message", 0, ITEM, 5, 5),
                new EdgeView(0, 0, 1, List.of(), false, -1, "held", -1, ITEM, 5, 5))) {
            reject(new Reply("line-1", false, nodes, List.of(edge), "ok"));
        }
        reject(new Reply("line-1", false, nodes, List.of(), "Cycle rejected"));
        reject(new Reply("line-1", false, List.of(node(0, "bad\nname")), List.of(), "ok"));
        reject(new Reply("line-1", false, List.of(node(0, "x".repeat(257))), List.of(), "ok"));
    }

    @Test
    void cannotForgeAViewPortOrAFilterForAnEnergyEdge() {
        var nodes = List.of(node(0, "source"), node(1, "target"));
        reject(new Reply("line-1", false, nodes, List.of(new EdgeView(0, 0, 1, List.of(), false, -1, "held", 0)), "ok"));
        reject(new Reply("line-1", false, nodes, List.of(new EdgeView(0, 0, 1, List.of(), false, -1, "held", 0,
                ITEM, 4, 5)), "ok"));
        // An owner ID is implicit on the wire and cannot be substituted by a mismatched Java view.
        var forged = new NodeView(0, "source", BlockPos.ZERO, ResourceLocation.withDefaultNamespace("barrel"),
                Direction.NORTH, Direction.SOUTH, List.of(new DagGraph.Port(1, ITEM, 5)));
        withBuffer(buf -> assertThrows(IllegalArgumentException.class, () ->
                Reply.CODEC.encode(buf, new Reply("line-1", false, List.of(forged), List.of(), "ok"))));
        var energyNodes = maximumNodes().subList(0, 2);
        reject(new Reply("line-1", false, energyNodes, List.of(new EdgeView(0, 0, 1, List.of("minecraft:stone"),
                true, -1, "running", 0, ENERGY, 0, 5)), "ok"));
        reject(new Reply("line-1", false, energyNodes, List.of(new EdgeView(0, 0, 1,
                List.of("minecraft:water#" + "A".repeat(64)), true, -1, "running", 0, FLUID, 0, 5)), "ok"));
    }

    static List<NodeView> maximumNodes() {
        return IntStream.range(0, 32).mapToObj(id -> {
            var ports = new ArrayList<DagGraph.Port>();
            for (var type : MediaType.values()) {
                for (int face = 0; face < 6; face++) ports.add(new DagGraph.Port(id, type, face));
            }
            return new NodeView(id, "\u0800".repeat(256), new BlockPos(id, 80, -id),
                    ResourceLocation.parse("m:" + "n".repeat(254)), Direction.UP, Direction.SOUTH, ports);
        }).toList();
    }

    static List<EdgeView> maximumEdges() {
        var filters = IntStream.range(0, 16)
                .mapToObj(i -> "m:" + "x".repeat(126) + "#" + "%064x".formatted(i)).toList();
        return IntStream.range(0, 48).mapToObj(id -> new EdgeView(id, id / 8, 24 + id % 8, filters,
                id % 2 == 0, -1, "x".repeat(32), Integer.MAX_VALUE, FLUID, 0, 5, EdgeRole.OVERFLOW, 3,
                new ThresholdRule(ThresholdRule.Mode.SOURCE_ABOVE, ThresholdRule.Unit.ABSOLUTE, Integer.MAX_VALUE))).toList();
    }

    static ExecutionProfile widestProfileInterval() {
        return new ExecutionProfile(32, 48, 8, Set.of(ITEM, FLUID, ENERGY),
                false, false, 8, 8, 1000, 4096, Integer.MAX_VALUE, 64, 128);
    }

    private static NodeView node(int id, String name) {
        return new NodeView(id, name, new BlockPos(id, 5, 0), ResourceLocation.withDefaultNamespace("barrel"),
                Direction.NORTH, Direction.SOUTH, List.of(new DagGraph.Port(id, ITEM, 5)));
    }

    private static EdgeView edge(int id, int from, int to, List<String> filters) {
        return new EdgeView(id, from, to, filters, id % 2 == 0, -1, id % 2 == 0 ? "running" : "blocked", id, ITEM, 5, 5);
    }

    private static void reject(Reply reply) {
        withBuffer(buf -> assertThrows(IllegalArgumentException.class, () -> Reply.CODEC.encode(buf, reply)));
        withBuffer(buf -> {
            header(buf, reply.profile()).writeVarInt(reply.nodes().size());
            for (var node : reply.nodes()) {
                writeNodeHeader(buf, node);
                buf.writeVarInt(node.ports().size());
                for (var port : node.ports()) buf.writeEnum(port.type()).writeVarInt(port.face());
            }
            buf.writeVarInt(reply.edges().size());
            for (var edge : reply.edges()) {
                buf.writeVarInt(edge.id()).writeVarInt(edge.from()).writeVarInt(edge.to()).writeEnum(edge.type())
                        .writeVarInt(edge.fromFace()).writeVarInt(edge.toFace()).writeVarInt(edge.allow().size());
                for (var item : edge.allow()) buf.writeUtf(item);
                buf.writeBoolean(edge.enabled()).writeVarInt(edge.relay()).writeUtf(edge.state()).writeVarInt(edge.moved());
                buf.writeByte(edge.role().ordinal()).writeByte(edge.priority()).writeByte(edge.threshold().mode().ordinal())
                        .writeByte(edge.threshold().unit().ordinal()).writeInt(edge.threshold().value());
            }
            buf.writeUtf(reply.diagnostic()).writeVarInt(reply.blockedNode()).writeVarInt(reply.blockedEdge());
            assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
        });
    }

    private static FriendlyByteBuf header(FriendlyByteBuf buf) {
        return header(buf, ExecutionProfile.DEFAULT);
    }

    private static FriendlyByteBuf header(FriendlyByteBuf buf, ExecutionProfile profile) {
        buf.writeBoolean(true);
        buf.writeUtf("line-1").writeBoolean(false);
        DagNetwork.PROFILE_CODEC.encode(buf, profile);
        return buf;
    }

    private static void writeRequest(FriendlyByteBuf buf, Request request) {
        buf.writeUtf(request.expectedLine()).writeEnum(request.op()).writeVarInt(request.a()).writeVarInt(request.b())
                .writeEnum(request.mediaType()).writeVarInt(request.fromFace()).writeVarInt(request.toFace());
        buf.writeByte(0).writeByte(0).writeByte(0).writeByte(0).writeInt(0);
    }

    private static void writePolicyEdit(FriendlyByteBuf buf, int b, int role, int priority, int mode, int unit, int value) {
        buf.writeUtf("line-1").writeVarInt(12).writeVarInt(17).writeVarInt(b)
                .writeEnum(FLUID).writeVarInt(-1).writeVarInt(-1);
        buf.writeByte(role).writeByte(priority).writeByte(mode).writeByte(unit).writeInt(value);
    }

    private static void writeNodeHeader(FriendlyByteBuf buf, NodeView node) {
        buf.writeVarInt(node.id()).writeUtf(node.name());
        buf.writeBlockPos(node.pos()).writeUtf(node.block().toString()).writeEnum(node.input()).writeEnum(node.output());
    }

    private static void withBuffer(Consumer<FriendlyByteBuf> action) {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            action.accept(buf);
        } finally {
            buf.release();
        }
    }
}
