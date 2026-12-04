package dev.autoui.logistics;

import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.PeerView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.EdgeDiagnostic.Cause;
import dev.autoui.logistics.EdgeDiagnostic.Handoff;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static dev.autoui.logistics.EdgeDiagnostic.State.*;
import static dev.autoui.logistics.dag.MediaType.FLUID;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static org.junit.jupiter.api.Assertions.*;

class DagXrayNetworkTest {
    @Test
    void roundTripsOnlyTheAuthorizedBoundedRootAndKeepsOldConstructors() {
        var input = new HashMap<>(Map.of(7, new EdgeDiagnostic(BACKPRESSURED, 12,
                new Cause(FAULTED, 47, 31, new Handoff(1, "line-2", 8, new BlockPos(-4, 65, 19))))));
        var reply = reply(input);
        input.clear();
        checkBuffer(buf -> {
            Reply.CODEC.encode(buf, reply);
            assertEquals(reply, Reply.CODEC.decode(buf));
            assertFalse(buf.isReadable());
        });
        assertTrue(new Reply(null, false, List.of(), List.of(), "denied").xray().isEmpty());
    }

    @Test
    void roundTripsExactLocalAndPeerMemberIdsButRejectsUnknownLocalBindings() {
        var base = reply(Map.of());
        var primary = base.nodes().getLast();
        var array = new NodeView(primary.id(), primary.name(), primary.pos(), primary.block(), primary.input(),
                primary.output(), primary.ports(), primary.handoff(), primary.mode(),
                List.of(primary.members().getFirst(), new MemberView(15, primary.pos().above(), "fault")), primary.peers());
        for (int member : new int[] {-1, 0, 15, 9}) {
            var evidence = Map.of(7, new EdgeDiagnostic(FAULTED, 0, new Cause(FAULTED, 7, 1, null, member)));
            var reply = new Reply(base.lineId(), true, List.of(base.nodes().getFirst(), array), base.edges(),
                    "ok", base.profile(), -1, -1, -1, evidence);
            checkBuffer(buf -> {
                if (member == 9) assertThrows(IllegalArgumentException.class, () -> Reply.CODEC.encode(buf, reply));
                else {
                    Reply.CODEC.encode(buf, reply);
                    assertEquals(reply, Reply.CODEC.decode(buf));
                }
            });
        }
        var handoff = new Handoff(1, "line-2", 8, new BlockPos(-4, 65, 19));
        var remote = reply(Map.of(7, new EdgeDiagnostic(BACKPRESSURED, 0, new Cause(FAULTED, 47, 31, handoff, 15))));
        checkBuffer(buf -> {
            Reply.CODEC.encode(buf, remote);
            assertEquals(remote, Reply.CODEC.decode(buf));
            buf.clear();
            Reply.CODEC.encode(buf, base);
            buf.writerIndex(buf.writerIndex() - 1);
            DagXrayCodec.write(buf, Map.of(7, new EdgeDiagnostic(FAULTED, 0, new Cause(FAULTED, 7, 1, null, 16))));
            assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
        });
    }

    @Test
    void rejectsTelemetryForMissingEdgesAndUnadvertisedPeers() {
        checkBuffer(buf -> {
            assertThrows(IllegalArgumentException.class,
                    () -> Reply.CODEC.encode(buf, reply(Map.of(8, new EdgeDiagnostic(FLOWING, 2, null)))));
            assertThrows(IllegalArgumentException.class, () -> Reply.CODEC.encode(buf, reply(Map.of(7,
                    new EdgeDiagnostic(BACKPRESSURED, 0, new Cause(FAULTED, 1, 2,
                            new Handoff(1, "line-3", 8, BlockPos.ZERO)))))));
            assertThrows(IllegalArgumentException.class, () -> Reply.CODEC.encode(buf, reply(Map.of(7,
                    new EdgeDiagnostic(STARVED, 0, new Cause(FAULTED, 1, 2,
                            new Handoff(1, "line-2", 8, BlockPos.ZERO)))))));
        });
    }

    @Test
    void rejectsLocalRootsAcrossUnrelatedEdgesTheWrongDirectionOrAnotherMedium() {
        var nodes = List.of(node(0, List.of()), node(1, List.of()), node(2, List.of()), node(3, List.of()),
                node(4, List.of()), node(5, List.of()));
        for (var edges : List.of(List.of(edge(0, 0, 1, ITEM), edge(1, 2, 3, ITEM)),
                List.of(edge(0, 0, 1, ITEM), edge(1, 2, 0, ITEM)),
                List.of(edge(0, 0, 1, ITEM), edge(2, 1, 2, FLUID), edge(1, 2, 3, ITEM)))) {
            int end = edges.getLast().to();
            var diagnostics = Map.of(0, new EdgeDiagnostic(BACKPRESSURED, 0, new Cause(FAULTED, 1, end, null)),
                    1, new EdgeDiagnostic(FAULTED, 0, new Cause(FAULTED, 1, end, null)));
            var base = new Reply("line-1", true, nodes, edges, "ok");
            checkBuffer(buf -> {
                Reply.CODEC.encode(buf, base);
                buf.writerIndex(buf.writerIndex() - 1);
                DagXrayCodec.write(buf, diagnostics);
                assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
            });
        }
    }

    @Test
    void allowsADirectedSameMediumPathToALocalRootInEitherDirection() {
        var nodes = List.of(node(0, List.of()), node(1, List.of()), node(2, List.of()), node(3, List.of()));
        var edges = List.of(edge(0, 0, 1, ITEM), edge(1, 1, 2, ITEM), edge(2, 2, 3, ITEM));
        for (var upstream : List.of(false, true)) {
            int symptom = upstream ? 2 : 0, root = upstream ? 0 : 2, node = upstream ? 0 : 3;
            var cause = new Cause(FAULTED, root, node, null);
            var evidence = Map.of(symptom, new EdgeDiagnostic(upstream ? STARVED : BACKPRESSURED, 0, cause),
                    root, new EdgeDiagnostic(FAULTED, 0, cause));
            var reply = new Reply("line-1", true, nodes, edges, "ok", ExecutionProfile.DEFAULT, -1, -1, -1, evidence);
            checkBuffer(buf -> {
                Reply.CODEC.encode(buf, reply);
                assertEquals(reply, Reply.CODEC.decode(buf));
            });
        }
    }

    @Test
    void anAdvertisedPeerCannotBeReachedThroughAnUnrelatedOrWrongWayGateway() {
        var peer = new PeerView("line-2", "Downstream", 8, "DOWNSTREAM", "BLOCKED", "MISSING");
        var nodes = List.of(node(0, List.of()), node(1, List.of()), node(2, List.of(peer)), node(3, List.of()));
        var evidence = Map.of(0, new EdgeDiagnostic(BACKPRESSURED, 0,
                new Cause(FAULTED, 1, 2, new Handoff(2, "line-2", 8, BlockPos.ZERO))));
        for (var connector : List.of(edge(1, 3, 2, ITEM), edge(1, 2, 1, ITEM), edge(1, 1, 2, FLUID))) {
            var reply = new Reply("line-1", true, nodes, List.of(edge(0, 0, 1, ITEM), connector), "ok",
                    ExecutionProfile.DEFAULT, -1, -1, -1, evidence);
            checkBuffer(buf -> assertThrows(IllegalArgumentException.class, () -> Reply.CODEC.encode(buf, reply)));
        }
        var reachable = new Reply("line-1", true, nodes, List.of(edge(0, 0, 1, ITEM), edge(1, 1, 2, ITEM)), "ok",
                ExecutionProfile.DEFAULT, -1, -1, -1, evidence);
        checkBuffer(buf -> {
            Reply.CODEC.encode(buf, reachable);
            assertEquals(reachable, Reply.CODEC.decode(buf));
        });
    }

    @Test
    void rejectsMalformedSectionBeforeAllocatingOrTrustingItsValues() {
        checkBuffer(buf -> {
            writePrefix(buf);
            buf.writeByte(2); // The graph has just one edge.
            assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
            writePrefix(buf);
            buf.writeByte(1).writeByte(7).writeByte(127).writeVarLong(1).writeBoolean(false);
            assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
            writePrefix(buf);
            buf.writeByte(1).writeByte(7).writeByte(1).writeVarLong(Long.MAX_VALUE).writeBoolean(false);
            assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
        });
    }

    @Test
    void replyRoundTripsAnIdleTierAndRejectsNonexistentTiers() {
        checkBuffer(buf -> {
            for (int tier : new int[] {4, 0, 3, 16, 255}) {
                writePrefix(buf);
                buf.writeVarInt(1).writeVarInt(7).writeByte(2).writeVarLong(1).writeByte(tier)
                        .writeBoolean(true).writeByte(2).writeVarInt(7).writeVarInt(0).writeByte(1).writeBoolean(false);
                if (tier != 4) {
                    assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
                    continue;
                }
                var encoded = buf.copy();
                try {
                    var decoded = Reply.CODEC.decode(buf);
                    assertEquals(STARVED, decoded.xray().get(7).state());
                    assertEquals(4, decoded.xray().get(7).backoffMultiplier());
                    buf.clear();
                    Reply.CODEC.encode(buf, decoded);
                    assertEquals(encoded, buf, "the idle interval is carried alongside the sample");
                } finally {
                    encoded.release();
                }
            }
        });
    }

    @Test
    void backoffAboveTheConfiguredCapIsRejectedOnEncodeAndDecode() {
        var base = reply(Map.of());
        var profile = new ExecutionProfile(32, 48, 8, ExecutionProfile.DEFAULT.allowedMedia(), true, true,
                8, 8, 1000, 4096, 20, 64, 128, 16, 8, 1000, 2);
        var limited = new Reply(base.lineId(), true, base.nodes(), base.edges(), "ok", profile);
        var evidence = Map.of(7, new EdgeDiagnostic(STARVED, 0, new Cause(STARVED, 7, 0, null), 4));
        var invalid = new Reply(base.lineId(), true, base.nodes(), base.edges(), "ok", profile, -1, -1, -1, evidence);
        checkBuffer(buf -> {
            assertThrows(IllegalArgumentException.class, () -> Reply.CODEC.encode(buf, invalid));
            Reply.CODEC.encode(buf, limited);
            buf.writerIndex(buf.writerIndex() - 1);
            DagXrayCodec.write(buf, evidence);
            assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
        });
    }

    @Test
    void rejectsDuplicateEdgeEvidenceRatherThanKeepingTheLastValue() {
        checkBuffer(buf -> {
            var original = reply(Map.of());
            var second = new EdgeView(8, 1, 0, List.of(), true, -1, "waiting", 0, ITEM, 0, 0,
                    dev.autoui.logistics.dag.EdgeRole.FEEDBACK, 0, dev.autoui.logistics.dag.ThresholdRule.NONE);
            Reply.CODEC.encode(buf, new Reply(original.lineId(), true, original.nodes(),
                    List.of(original.edges().getFirst(), second), "ok"));
            buf.writerIndex(buf.writerIndex() - 1);
            buf.writeByte(2);
            buf.writeByte(7).writeByte(1).writeVarLong(9).writeByte(1).writeBoolean(false);
            buf.writeByte(7).writeByte(1).writeVarLong(12).writeByte(1).writeBoolean(false);
            assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
        });
    }

    private static Reply reply(Map<Integer, EdgeDiagnostic> diagnostics) {
        var peer = new PeerView("line-2", "Downstream", 8, "DOWNSTREAM", "BLOCKED", "MISSING");
        return new Reply("line-1", true, List.of(node(0, List.of()), node(1, List.of(peer))),
                List.of(new EdgeView(7, 0, 1, List.of(), true, -1, "blocked", 0, ITEM, 0, 0)),
                "ok", ExecutionProfile.DEFAULT, -1, -1, -1, diagnostics);
    }

    private static NodeView node(int id, List<PeerView> peers) {
        var pos = new BlockPos(id, 64, 0);
        return new NodeView(id, "Barrel", pos, ResourceLocation.withDefaultNamespace("barrel"),
                Direction.DOWN, Direction.DOWN, List.of(new Port(id, ITEM, 0), new Port(id, FLUID, 0)),
                !peers.isEmpty(), ParallelDispatchMode.ROUND_ROBIN, List.of(new MemberView(0, pos, "healthy")), peers);
    }

    private static EdgeView edge(int id, int from, int to, MediaType medium) {
        return new EdgeView(id, from, to, List.of(), true, -1, "blocked", 0, medium, 0, 0);
    }

    private static void writePrefix(FriendlyByteBuf buf) {
        buf.clear();
        Reply.CODEC.encode(buf, reply(Map.of()));
        buf.writerIndex(buf.writerIndex() - 1); // Replace the empty section with a malformed one.
    }

    private static void checkBuffer(Consumer<FriendlyByteBuf> check) {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            check.accept(buf);
        } finally {
            buf.release();
        }
    }
}
