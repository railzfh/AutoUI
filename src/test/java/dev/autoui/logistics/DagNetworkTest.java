package dev.autoui.logistics;

import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.DagNetwork.Request;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DagNetworkTest {
    @Test
    void allDagOperationsRoundTripOnDistinctV18Channels() {
        assertEquals("autoui:dag_request_v18", Request.ID.id().toString());
        assertEquals("autoui:dag_reply_v18", Reply.ID.id().toString());
        for (var op : Op.values()) {
            var request = switch (op) {
                case READ, ADD_NODE, TOGGLE_LINE, QUICK_CONNECT -> new Request("line-42", op, -1, -1);
                case REMOVE_NODE -> new Request("line-42", op, 15, -1);
                case ADD_EDGE -> new Request("line-42", op, 15, 8);
                case BIND_RELAY -> new Request("line-42", op, 23, 15);
                default -> new Request("line-42", op, 23, -1);
            };
            withBuffer(buf -> {
                Request.CODEC.encode(buf, request);
                assertEquals(request, Request.CODEC.decode(buf));
                assertEquals(0, buf.readableBytes());
            });
        }
    }

    @Test
    void oversizedIdsAndUnknownOperationsAreRejectedOnTheWire() {
        for (var bad : List.of(new Request("foreign", Op.READ, -1, -1),
                new Request("line-1", Op.ADD_EDGE, 16, 0), new Request("line-1", Op.REMOVE_EDGE, 24, -1),
                new Request("line-1", Op.BIND_RELAY, 23, -1), new Request("line-1", Op.READ, Integer.MAX_VALUE, 0),
                new Request("line-1", Op.QUICK_CONNECT, 1, -1))) {
            withBuffer(buf -> {
                assertThrows(IllegalArgumentException.class, () -> Request.CODEC.encode(buf, bad));
                buf.writeUtf(bad.expectedLine()).writeEnum(bad.op()).writeVarInt(bad.a()).writeVarInt(bad.b());
                assertThrows(DecoderException.class, () -> Request.CODEC.decode(buf));
            });
        }
        withBuffer(buf -> {
            buf.writeUtf("line-1").writeVarInt(255).writeVarInt(0).writeVarInt(0);
            assertThrows(DecoderException.class, () -> Request.CODEC.decode(buf));
        });
    }

    @Test
    void maximumReplyRoundTripsEveryEdgeFieldWithoutKeepingMutableLists() {
        var nodes = new ArrayList<>(IntStream.range(0, 16)
                .mapToObj(i -> {
                    var block = i == 15 ? "autoui:stock_relay" : "m:" + "n".repeat(254);
                    return new NodeView(i, block, new BlockPos(i, 80, -i), ResourceLocation.parse(block),
                            Direction.UP, Direction.SOUTH);
                }).toList());
        var edges = new ArrayList<EdgeView>();
        for (int id = 0; id < 24; id++) {
            int edgeId = id;
            var filters = IntStream.range(0, 16)
                    .mapToObj(item -> "m:" + "x".repeat(120) + "%03d%03d".formatted(edgeId, item)).toList();
            int from = id < 5 ? id : (id - 5) / 9;
            int to = id < 5 ? id + 1 : 6 + (id - 5) % 9;
            edges.add(new EdgeView(id, from, to, filters, id % 2 == 0, id % 3 == 0 ? 15 : -1,
                    id % 2 == 0 ? "running" : "blocked", 128 + id));
        }
        var reply = new Reply("line-42", true, nodes, edges, "ok");
        nodes.clear();
        edges.clear();
        withBuffer(buf -> {
            Reply.CODEC.encode(buf, reply);
            assertTrue(buf.readableBytes() < 65_536, "even the maximal allowlists stay bounded");
            var decoded = Reply.CODEC.decode(buf);
            assertEquals(16, decoded.nodes().size());
            assertEquals(24, decoded.edges().size());
            assertEquals(16, decoded.edges().getLast().allow().size());
            assertEquals(reply, decoded);
            assertEquals(0, buf.readableBytes());
        });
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
        for (int count : new int[] {-1, 17, Integer.MAX_VALUE}) {
            withBuffer(buf -> {
                header(buf).writeVarInt(count);
                assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
            });
        }
        withBuffer(buf -> {
            header(buf).writeVarInt(0).writeVarInt(25);
            assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
        });
        withBuffer(buf -> {
            header(buf).writeVarInt(0).writeVarInt(1);
            buf.writeVarInt(0).writeVarInt(0).writeVarInt(1).writeVarInt(17);
            assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
        });
    }

    @Test
    void corruptTopologyIsRejectedAtBothCodecBoundaries() {
        var nodes = IntStream.range(0, 7).mapToObj(i -> node(i, "minecraft:barrel")).toList();
        var tooDeep = IntStream.range(0, 6).mapToObj(i -> edge(i, i, i + 1, List.of())).toList();
        reject(new Reply("line-1", false, nodes, tooDeep, "ok"));
        reject(new Reply("line-1", false, nodes, List.of(edge(0, 0, 1, List.of()), edge(1, 1, 0, List.of())), "ok"));
        reject(new Reply("line-1", false, nodes, List.of(edge(0, 0, 0, List.of())), "ok"));
        reject(new Reply("line-1", false, nodes, List.of(edge(0, 0, 7, List.of())), "ok"));
        reject(new Reply("line-1", false, nodes, List.of(edge(0, 0, 2, List.of()), edge(1, 0, 2, List.of())), "ok"));
        reject(new Reply("line-1", false, nodes, List.of(edge(0, 0, 2, List.of()), edge(0, 1, 2, List.of())), "ok"));
        reject(new Reply("line-1", false, List.of(nodes.getFirst(), nodes.getFirst()), List.of(), "ok"));
        reject(new Reply("line-1", false, nodes, List.of(new EdgeView(0, 0, 1, List.of(), true, 7, "ok", 0)), "ok"));
    }

    @Test
    void rejectsMalformedItemIdsDiagnosticsAndMovementCounts() {
        var nodes = List.of(node(0, "minecraft:chest"), node(1, "minecraft:barrel"));
        for (var edge : List.of(edge(0, 0, 1, List.of("invalid item")),
                edge(0, 0, 1, List.of("m:" + "a".repeat(127))),
                new EdgeView(0, 0, 1, List.of(), false, -1, "raw message", 0),
                new EdgeView(0, 0, 1, List.of(), false, -1, "held", -1))) {
            reject(new Reply("line-1", false, nodes, List.of(edge), "ok"));
        }
        reject(new Reply("line-1", false, nodes, List.of(), "Cycle rejected"));
        reject(new Reply("line-1", false, List.of(node(0, "bad\nname")), List.of(), "ok"));
        reject(new Reply("line-1", false, List.of(node(0, "x".repeat(257))), List.of(), "ok"));
    }

    private static NodeView node(int id, String name) {
        return new NodeView(id, name, new BlockPos(id, 5, 0), ResourceLocation.withDefaultNamespace("barrel"),
                Direction.NORTH, Direction.SOUTH);
    }

    private static EdgeView edge(int id, int from, int to, List<String> filters) {
        return new EdgeView(id, from, to, filters, id % 2 == 0, -1, id % 2 == 0 ? "running" : "blocked", id);
    }

    private static void reject(Reply reply) {
        withBuffer(buf -> assertThrows(IllegalArgumentException.class, () -> Reply.CODEC.encode(buf, reply)));
        withBuffer(buf -> {
            header(buf).writeVarInt(reply.nodes().size());
            for (var node : reply.nodes()) {
                buf.writeVarInt(node.id()).writeUtf(node.name());
                buf.writeBlockPos(node.pos()).writeUtf(node.block().toString()).writeEnum(node.input()).writeEnum(node.output());
            }
            buf.writeVarInt(reply.edges().size());
            for (var edge : reply.edges()) {
                buf.writeVarInt(edge.id()).writeVarInt(edge.from()).writeVarInt(edge.to()).writeVarInt(edge.allow().size());
                for (var item : edge.allow()) buf.writeUtf(item);
                buf.writeBoolean(edge.enabled()).writeVarInt(edge.relay()).writeUtf(edge.state()).writeVarInt(edge.moved());
            }
            buf.writeUtf(reply.diagnostic());
            assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
        });
    }

    private static FriendlyByteBuf header(FriendlyByteBuf buf) {
        buf.writeBoolean(true);
        return (FriendlyByteBuf) buf.writeUtf("line-1").writeBoolean(false);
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
