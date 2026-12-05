package dev.autoui.logistics;

import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.JumpRequest;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.PeerView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ParallelDispatchMode;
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
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static dev.autoui.logistics.LiveLineProtocolTest.HOST;
import static dev.autoui.logistics.dag.MediaType.CHEMICAL;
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
    void allDagOperationsRoundTripWithSparseIds() {
        assertEquals("autoui:dag_read_v28", DagNetwork.ReadRequest.ID.id().toString());
        assertEquals("autoui:view_page_v28", PagedWire.Page.ID.id().toString());
        for (var op : Op.values()) {
            var request = switch (op) {
                case ADD_NODE -> new Request("line-42", op, -1, -1, CHEMICAL, -1, -1);
                case READ, TOGGLE_LINE -> new Request("line-42", op, -1, -1);
                case REMOVE_NODE, TOGGLE_HANDOFF, ADD_MEMBER -> new Request("line-42", op, Integer.MAX_VALUE, -1);
                case REMOVE_MEMBER -> new Request("line-42", op, Integer.MAX_VALUE, 15);
                case SET_DISPATCH -> new Request("line-42", op, Integer.MAX_VALUE, ParallelDispatchMode.PRIORITY_FILL.ordinal());
                case ADD_EDGE -> new Request("line-42", op, Integer.MAX_VALUE, 65536, FLUID, 5, 0, EdgeRole.FEEDBACK, 2,
                        new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.PERCENT, 50));
                case BIND_RELAY -> new Request("line-42", op, 65536, Integer.MAX_VALUE);
                case SET_POLICY -> new Request("line-42", op, 65536, -1, ITEM, -1, -1, EdgeRole.OVERFLOW, 3,
                        new ThresholdRule(ThresholdRule.Mode.SOURCE_ABOVE, ThresholdRule.Unit.ABSOLUTE, Integer.MAX_VALUE));
                default -> new Request("line-42", op, 65536, -1);
            };
            withBuffer(buf -> {
                Request.CODEC.encode(buf, request);
                assertEquals(request, Request.CODEC.decode(buf));
                assertEquals(0, buf.readableBytes());
            });
        }
    }

    @Test
    void jumpHasABoundedDedicatedPacketWithTwoDistinctLinesAndNodeIds() {
        assertEquals("autoui:dag_jump_v28", JumpRequest.ID.id().toString());
        var jump = jump("line-9223372036854775807", Integer.MAX_VALUE, "line-9223372036854775806", 65536);
        withBuffer(buf -> {
            JumpRequest.CODEC.encode(buf, jump);
            assertTrue(buf.readableBytes() <= 78 + HostToken.MAX_WIRE_BYTES);
            assertEquals(jump, JumpRequest.CODEC.decode(buf));
            JumpRequest.CODEC.encode(buf, jump);
            buf.writeByte(0);
            assertThrows(DecoderException.class, () -> JumpRequest.CODEC.decode(buf));
        });
        for (var bad : List.of(jump("line-1", 0, "line-1", 1), jump("line-1", -1, "line-2", 0),
                jump("line-1", 0, "line-2", -1), jump("line-1", 0, "line-0", 1))) {
            withBuffer(buf -> {
                assertThrows(IllegalArgumentException.class, () -> JumpRequest.CODEC.encode(buf, bad));
                HostToken.CODEC.encode(buf, HOST);
                buf.writeUUID(bad.requestId()).writeUtf(bad.expectedLine()).writeVarInt(bad.node())
                        .writeUtf(bad.peerLine()).writeVarInt(bad.peerNode());
                assertThrows(DecoderException.class, () -> JumpRequest.CODEC.decode(buf));
            });
        }
    }

    private static JumpRequest jump(String line, int from, String destination, int to) {
        return new JumpRequest(HOST, UUID.randomUUID(), line, from, destination, to);
    }

    @Test
    void lateJumpRepliesCannotCancelOrOverwriteANewAttempt() {
        var first = jump("line-1", 0, "line-2", 1);
        var retry = jump("line-1", 0, "line-2", 1);
        var denied = new Reply(null, false, List.of(), List.of(), "denied");
        var stale = new Reply(null, false, List.of(), List.of(), "stale");
        var inbox = new DagNetwork.JumpInbox();
        inbox.begin(first.requestId());
        inbox.begin(retry.requestId());
        inbox.receive(new DagNetwork.JumpResult(first.requestId(), denied));
        org.junit.jupiter.api.Assertions.assertNull(inbox.take());
        inbox.receive(new DagNetwork.JumpResult(retry.requestId(), stale));
        inbox.receive(new DagNetwork.JumpResult(first.requestId(), denied));
        assertEquals(stale, inbox.take());
        org.junit.jupiter.api.Assertions.assertNull(inbox.take());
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
    void negativeIdsAndUnknownOperationsAreRejectedOnTheWire() {
        for (var bad : List.of(new Request("foreign", Op.READ, -1, -1),
                new Request("line-1", Op.ADD_EDGE, -1, 0, ITEM, 0, 0), new Request("line-1", Op.REMOVE_EDGE, -1, -1),
                new Request("line-1", Op.BIND_RELAY, 23, -1), new Request("line-1", Op.READ, Integer.MAX_VALUE, 0),
                new Request("line-1", Op.ADD_NODE, -1, -1, FLUID, 1, -1),
                new Request("line-1", Op.ADD_EDGE, 1, 2, FLUID, 0, -1),
                new Request("line-1", Op.ADD_EDGE, 1, 2, FLUID, 0, 6),
                new Request("line-1", Op.SET_HELD, 1, -1, ITEM, 0, -1),
                new Request("line-1", Op.TOGGLE_HANDOFF, 1, 0),
                new Request("line-1", Op.ADD_MEMBER, 1, 1),
                new Request("line-1", Op.REMOVE_MEMBER, 1, 0),
                new Request("line-1", Op.REMOVE_MEMBER, 1, 64),
                new Request("line-1", Op.SET_DISPATCH, 1, ParallelDispatchMode.values().length))) {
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
            buf.writeUtf("line-1").writeEnum(Op.ADD_NODE).writeVarInt(-1).writeVarInt(-1).writeVarInt(4)
                    .writeVarInt(-1).writeVarInt(-1).writeZero(8);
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
        withBuffer(buf -> {
            // The v24 three-device request had no endpoint IDs and cannot be reinterpreted as a v25 edit.
            buf.writeUtf("line-1").writeVarInt(11).writeVarInt(-1).writeVarInt(-1)
                    .writeEnum(ITEM).writeVarInt(-1).writeVarInt(-1).writeZero(8);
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
        var nodes = new ArrayList<>(maximumHandoffNodes());
        var edges = new ArrayList<>(maximumEdges());
        var reply = new Reply("line-9223372036854775807", true, nodes, edges, "ok",
                widestHandoffProfile(), -1, -1, 31);
        nodes.clear();
        edges.clear();
        withBuffer(buf -> {
            Reply.CODEC.encode(buf, reply);
            assertTrue(buf.readableBytes() > 192 * 1024 && buf.readableBytes() <= 256 * 1024);
            var decoded = Reply.CODEC.decode(buf);
            assertEquals(32, decoded.nodes().size());
            assertEquals(24, decoded.nodes().getLast().ports().size());
            assertEquals(16, decoded.nodes().getLast().members().size());
            assertEquals(8, decoded.nodes().getLast().peers().size());
            assertEquals(15, decoded.graph().policy(31).members().size());
            assertEquals(31, decoded.focusedNode());
            assertEquals(48, decoded.edges().size());
            assertEquals(16, decoded.edges().getLast().allow().size());
            assertEquals(reply, decoded);
            assertEquals(0, buf.readableBytes());
        });
    }

    @Test
    void rejectsDuplicateBindingsPrivateSelfPeersAndForgedPeerState() {
        var base = node(0, "Buffer");
        var origin = new MemberView(0, base.pos(), "available");
        var other = new MemberView(1, base.pos().east(), "available");
        var peer = new PeerView("line-2", "Other", 0, "DOWNSTREAM", "RUNNING", "NONE");
        reject(new Reply("line-1", false, List.of(handoff(base, List.of(other), List.of(peer))), List.of(), "ok"));
        reject(new Reply("line-1", false, List.of(handoff(base, List.of(origin, other, other), List.of(peer))), List.of(), "ok"));
        reject(new Reply("line-1", false, List.of(handoff(base, List.of(origin, other), List.of(peer)), node(1, "Other")),
                List.of(), "ok"));
        reject(new Reply("line-1", false, List.of(handoff(base, List.of(origin), List.of(peer, peer))), List.of(), "ok"));
        for (var forged : List.of(new PeerView("line-1", "Self", 0, "UPSTREAM", "PAUSED", "NONE"),
                new PeerView("line-2", "Other", 0, "UPSTREAM", "PAUSED", "MISSING"),
                new PeerView("line-2", "Other", 0, "UPSTREAM", "BLOCKED", "NONE"))) {
            reject(new Reply("line-1", false, List.of(handoff(base, List.of(origin), List.of(forged))), List.of(), "ok"));
        }
        reject(new Reply("line-1", false, List.of(base), List.of(), "ok", ExecutionProfile.DEFAULT, -1, -1, 1));
        reject(new Reply("line-1", false, List.of(handoff(base, List.of(origin), List.of(peer))), List.of(), "ok",
                widestProfileInterval()));
    }

    @Test
    void baseProfileReceivesRetainedWideArraysWithoutAliasingTheHighMemberBits() {
        var base = node(0, "Array");
        var members = IntStream.range(0, 64)
                .mapToObj(id -> new MemberView(id, base.pos().offset(id, 0, 0), "available")).toList();
        var wide = new Reply("line-1", false, List.of(handoff(base, members, List.of())), List.of(), "ok");
        withBuffer(buf -> {
            Reply.CODEC.encode(buf, wide);
            var decoded = Reply.CODEC.decode(buf);
            assertEquals(16, decoded.profile().maxParallelMembersPerNode());
            assertEquals(63, decoded.nodes().getFirst().members().getLast().id());
            assertEquals(63, decoded.graph().policy(0).members().size());
            assertEquals(wide, decoded);
        });
        var duplicate = new ArrayList<>(members);
        duplicate.set(32, new MemberView(63, base.pos().offset(32, 0, 0), "available"));
        reject(new Reply("line-1", false, List.of(handoff(base, duplicate, List.of())), List.of(), "ok"));
    }

    @Test
    void refusesAMemberPositionThatWouldWrapOnTheWire() {
        var base = node(0, "Buffer");
        var wrapped = new MemberView(1, new BlockPos(1 << 25, 5, 0), "healthy");
        var members = List.of(new MemberView(0, base.pos(), "healthy"), wrapped);
        var reply = new Reply("line-1", false, List.of(handoff(base, members, List.of())), List.of(), "ok");
        withBuffer(buf -> assertThrows(IllegalArgumentException.class, () -> Reply.CODEC.encode(buf, reply)));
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
            header(buf).writeVarInt(1);
            writeNodeHeader(buf, node(0, "source"));
            buf.writeVarInt(0).writeBoolean(false).writeVarInt(0).writeVarInt(65);
            var failure = assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
            assertTrue(failure.getMessage().contains("member count"));
        });
        withBuffer(buf -> {
            header(buf).writeVarInt(1);
            var node = node(0, "source");
            writeNodeHeader(buf, node);
            buf.writeVarInt(0).writeBoolean(true).writeVarInt(0).writeVarInt(1);
            writeMember(buf, new MemberView(0, node.pos(), "available"));
            buf.writeVarInt(9);
            var failure = assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
            assertTrue(failure.getMessage().contains("peer count"));
        });
        withBuffer(buf -> {
            buf.writeZero(256 * 1024 + 1);
            assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
        });
    }

    @Test
    void corruptTopologyIsRejectedAtBothCodecBoundaries() {
        var nodes = IntStream.range(0, 9).mapToObj(i -> node(i, "minecraft:barrel")).toList();
        var tooDeep = IntStream.range(0, 8).mapToObj(i -> edge(i, i, i + 1, List.of())).toList();
        reject(new Reply("line-1", false, nodes, tooDeep, "ok", widestHandoffProfile()));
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

    static List<NodeView> maximumHandoffNodes() {
        var peers = IntStream.range(0, 8).mapToObj(id -> new PeerView("line-" + (Long.MAX_VALUE - 9 - id),
                "\u0800".repeat(32), id, "BIDIRECTIONAL", "BLOCKED", "INACCESSIBLE")).toList();
        return maximumNodes().stream().map(node -> {
            var members = IntStream.range(0, 16).mapToObj(id -> new MemberView(id, node.pos().above(id), "m".repeat(32),
                    new UUID(0, 1L + 16L * node.id() + id), Direction.WEST, true)).toList();
            return handoff(node, members, peers);
        }).toList();
    }

    private static NodeView handoff(NodeView node, List<MemberView> members, List<PeerView> peers) {
        return new NodeView(node.id(), node.name(), node.pos(), node.block(), node.input(), node.output(), node.ports(),
                true, ParallelDispatchMode.PRIORITY_FILL, members, peers);
    }

    static List<EdgeView> maximumEdges() {
        var filters = IntStream.range(0, 16)
                .mapToObj(i -> "m:" + "x".repeat(126) + "#" + "%064x".formatted(i)).toList();
        return IntStream.range(0, 48).mapToObj(id -> new EdgeView(id, id / 8, 24 + id % 8, filters,
                id % 2 == 0, -1, "x".repeat(32), Integer.MAX_VALUE, FLUID, 0, 5, EdgeRole.OVERFLOW, 3,
                new ThresholdRule(ThresholdRule.Mode.SOURCE_ABOVE, ThresholdRule.Unit.ABSOLUTE, Integer.MAX_VALUE))).toList();
    }

    static ExecutionProfile widestProfileInterval() {
        return new ExecutionProfile(32, 48, 8, Set.of(ITEM, FLUID, ENERGY, CHEMICAL),
                false, false, 8, 8, 1000, 4096, Integer.MAX_VALUE, 64, 128);
    }

    static ExecutionProfile widestHandoffProfile() {
        return new ExecutionProfile(32, 48, 8, Set.of(ITEM, FLUID, ENERGY, CHEMICAL),
                false, true, 8, 8, 1000, 4096, Integer.MAX_VALUE, 64, 128, 16, 8);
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
                buf.writeBoolean(node.handoff()).writeEnum(node.mode()).writeVarInt(node.members().size());
                for (var member : node.members()) writeMember(buf, member);
                buf.writeVarInt(node.peers().size());
                for (var peer : node.peers()) {
                    buf.writeUtf(peer.lineId()).writeUtf(peer.name()).writeVarInt(peer.nodeId())
                            .writeEnum(DagNetwork.PeerDirection.valueOf(peer.direction()))
                            .writeEnum(DagNetwork.PeerState.valueOf(peer.state()))
                            .writeEnum(LiveLineNetwork.BlockingReason.valueOf(peer.reason()));
                }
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
            buf.writeUtf(reply.diagnostic()).writeVarInt(reply.blockedNode()).writeVarInt(reply.blockedEdge()).writeVarInt(reply.focusedNode());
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
        buf.writeUtf("line-1").writeVarInt(11).writeVarInt(17).writeVarInt(b)
                .writeEnum(FLUID).writeVarInt(-1).writeVarInt(-1);
        buf.writeByte(role).writeByte(priority).writeByte(mode).writeByte(unit).writeInt(value);
    }

    private static void writeNodeHeader(FriendlyByteBuf buf, NodeView node) {
        buf.writeVarInt(node.id()).writeUtf(node.name());
        buf.writeBlockPos(node.pos()).writeUtf(node.block().toString()).writeEnum(node.input()).writeEnum(node.output());
    }

    private static void writeMember(FriendlyByteBuf buf, MemberView member) {
        buf.writeVarInt(member.id()).writeBlockPos(member.pos()).writeUtf(member.status());
        buf.writeEnum(member.frontFace()).writeBoolean(member.deviceId() != null);
        if (member.deviceId() != null) buf.writeUUID(member.deviceId()).writeBoolean(member.shared());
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
