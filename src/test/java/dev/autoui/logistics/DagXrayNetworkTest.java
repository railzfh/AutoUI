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
    void rejectsDuplicateEdgeEvidenceRatherThanKeepingTheLastValue() {
        checkBuffer(buf -> {
            var original = reply(Map.of());
            var second = new EdgeView(8, 1, 0, List.of(), true, -1, "waiting", 0, ITEM, 0, 0,
                    dev.autoui.logistics.dag.EdgeRole.FEEDBACK, 0, dev.autoui.logistics.dag.ThresholdRule.NONE);
            Reply.CODEC.encode(buf, new Reply(original.lineId(), true, original.nodes(),
                    List.of(original.edges().getFirst(), second), "ok"));
            buf.writerIndex(buf.writerIndex() - 1);
            buf.writeByte(2);
            buf.writeByte(7).writeByte(1).writeVarLong(9).writeBoolean(false);
            buf.writeByte(7).writeByte(1).writeVarLong(12).writeBoolean(false);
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
                Direction.DOWN, Direction.DOWN, List.of(new Port(id, ITEM, 0)),
                !peers.isEmpty(), ParallelDispatchMode.ROUND_ROBIN, List.of(new MemberView(0, pos, "healthy")), peers);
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
