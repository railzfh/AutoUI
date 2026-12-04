package dev.autoui.logistics;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Placement;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Slot;
import dev.autoui.logistics.BlueprintScanNetwork.ScanPage;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.LineOverview;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.PagedWire.Batch;
import dev.autoui.logistics.PagedWire.Kind;
import dev.autoui.logistics.PagedWire.Page;
import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Result;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Step;
import dev.autoui.logistics.profiling.LineTimingSnapshot;
import dev.autoui.logistics.registry.RegistrarNetwork;
import dev.autoui.logistics.registry.RegistrarRegistry;
import dev.autoui.logistics.registry.RegistrarSnapshot;
import dev.autoui.logistics.telemetry.LineTelemetry.RateSnapshot;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static dev.autoui.logistics.EdgeDiagnostic.State.*;
import static dev.autoui.logistics.PagedWire.Kind.*;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static org.junit.jupiter.api.Assertions.*;

class V27TransportTest {
    private static final String LINE = "line-1", WORLD = "minecraft:overworld";
    private static final UUID REV = new UUID(1, 2), REQUEST = new UUID(3, 4);
    private static final ResourceLocation BARREL = ResourceLocation.withDefaultNamespace("barrel");

    @Test
    void allProductionGraphViewsRoundTripExactlyFiveHundredNodesThousandEdgesAndThirtyNineLayers() {
        var nodes = IntStream.range(0, 500).mapToObj(V27TransportTest::node).toList();
        var edges = new ArrayList<EdgeView>();
        for (int i = 0; i < 38; i++) addEdge(edges, i, i + 1);
        for (int i = 39; i < 500 && edges.size() < 1000; i++) {
            int layer = i % 39;
            if (layer == 38) continue;
            for (int to = layer + 1; to < 500 && edges.size() < 1000; to += 39) addEdge(edges, i, to);
        }
        var xray = new HashMap<Integer, EdgeDiagnostic>();
        edges.forEach(edge -> xray.put(edge.id(), new EdgeDiagnostic(FLOWING, 17, null)));
        var root = edges.get(1);
        var cause = new EdgeDiagnostic.Cause(FAULTED, root.id(), root.to(), null, 15);
        xray.put(edges.getFirst().id(), new EdgeDiagnostic(BACKPRESSURED, 0, cause));
        xray.put(root.id(), new EdgeDiagnostic(FAULTED, 0, cause));
        var read = new Reply(LINE, true, nodes, edges, "ok", ExecutionProfile.DEFAULT, -1, -1, -1, xray, REV);
        var edit = new Result(REQUEST, read, new Step(new UUID(5, 6), new UUID(7, 8)), null);
        var jump = new Reply(LINE, true, nodes, edges, "ok", ExecutionProfile.DEFAULT, -1, -1, Integer.MAX_VALUE, xray, REV);
        var live = new Snapshot(new LineSelection(LINE, "Main", 0, 1, false), true, true, BlockingReason.NONE,
                -1, -1, nodes, edges, 0, RateSnapshot.EMPTY,
                List.of(new LineOverview(LINE, "Main", true, false, 0, LineTimingSnapshot.EMPTY)),
                ExecutionProfile.DEFAULT, BlockPos.ZERO, true, false, false, REV);
        var view = graph(DagGraphPages.reply(read, null), READ).reply();
        assertEquals(read, view);
        assertEquals(500, view.nodes().size());
        assertEquals(1000, view.edges().size());
        assertEquals(39, view.graph().depth());
        assertEquals(edit, graph(DagGraphPages.reply(read, edit), EDIT).receipt());
        assertEquals(jump, graph(DagGraphPages.reply(jump, null), JUMP).reply());
        assertEquals(live, graph(DagGraphPages.live(live), LIVE).live());
    }

    @Test
    void singlePageReceiptPreservesTheCompileBudgetDiagnostic() {
        var denied = DagLineView.emptyReply("compile_budget");
        var receipt = new Result(REQUEST, denied, null, null);
        var batch = DagGraphPages.reply(denied, receipt);
        assertEquals(1, batch.size());
        assertEquals(receipt, DagGraphPages.decode(roundTrip(batch, EDIT, null, null, REQUEST), RegistryAccess.EMPTY).receipt());
    }

    @Test
    void malformedGraphGeometryAndDuplicateNodesAreNeverPublished() {
        var example = new Reply(LINE, false, List.of(node(1)), List.of(), "ok",
                ExecutionProfile.DEFAULT, -1, -1, -1, Map.of(), REV);
        var batch = DagGraphPages.reply(example, null);
        assertEquals(1, batch.size());
        var page = batch.page(READ, 1, WORLD, LINE, REV, REQUEST, 0);
        page.body()[page.body().length - 4] = 0x7f; // First byte of the last node's unsigned-short X coordinate.
        var assembled = new PagedWire.Inbox().accept(wire(page), 0);
        assertThrows(IllegalArgumentException.class, () -> DagGraphPages.decode(assembled, RegistryAccess.EMPTY));

        var repeated = new Reply(LINE, false, List.of(node(1), node(1)), List.of(), "ok",
                ExecutionProfile.DEFAULT, -1, -1, -1, Map.of(), REV);
        var duplicate = DagGraphPages.reply(repeated, null);
        assertThrows(IllegalArgumentException.class, () ->
                DagGraphPages.decode(roundTrip(duplicate, READ, LINE, REV, REQUEST), RegistryAccess.EMPTY));
    }

    @Test
    void outboxSendsSmallViewsImmediatelyAndMetersAndRechecksLargeViews() {
        var outbox = new PagedNetwork.Outbox<String>();
        var allowed = new AtomicBoolean(true);
        var writable = new AtomicBoolean(true);
        var small = DagGraphPages.reply(DagLineView.emptyReply("denied"), null);
        Batch large;
        try (var pages = new PagedWire.Builder()) {
            for (int i = 0; i < 5; i++) pages.add(buf -> buf.writeZero(18_000));
            large = pages.finish();
        }
        var sent = new ArrayList<String>();
        assertTrue(outbox.offer("owner", LIVE, null, null, small, 1, allowed::get, writable::get, i -> sent.add("small" + i)));
        assertEquals(List.of("small0"), sent);
        assertTrue(outbox.offer("owner", READ, LINE, REV, large, 1, allowed::get, writable::get, i -> sent.add("large" + i)));
        outbox.pump(1);
        assertEquals(List.of("small0", "large0"), sent);
        writable.set(false);
        outbox.pump(2);
        assertEquals(2, sent.size(), "do not drain a batch into a backlogged connection");
        writable.set(true);
        outbox.pump(3);
        assertEquals(List.of("small0", "large0", "large1", "large2"), sent);
        allowed.set(false);
        outbox.pump(4);
        assertEquals(4, sent.size());
        assertFalse(outbox.current("owner", READ, LINE, REV));
    }

    @Test
    void blueprintUploadsReassembleExactUtf8BytesAcrossBoundariesAndRejectInvalidGeometry() throws Exception {
        var json = "\"" + "\u0800".repeat(350_000) + "\"";
        var outgoing = new BlueprintUploads.Outgoing(REQUEST, LINE, json.getBytes(StandardCharsets.UTF_8));
        var first = uploadWire(outgoing.next());
        var incoming = new BlueprintUploads.Incoming(first, 0, () -> true);
        assertTrue(incoming.accept(first, 0));
        assertFalse(incoming.accept(first, 1));
        assertThrows(IllegalStateException.class, incoming::json);
        int tick = 1;
        while (!outgoing.done()) assertTrue(incoming.accept(uploadWire(outgoing.next()), tick++));
        assertEquals(json, incoming.json());

        var bad = new FriendlyByteBuf(Unpooled.buffer());
        try {
            for (int claimed : List.of(Integer.MAX_VALUE, BlueprintUploads.MAX_BYTES + 1, 24_000)) {
                bad.clear();
                bad.writeUUID(REQUEST).writeUtf(LINE).writeVarInt(claimed).writeVarInt(0).writeByte(1);
                assertThrows(DecoderException.class, () -> ScanPage.CODEC.decode(bad));
                assertEquals(1, bad.readableBytes(), "body rejected before fragment allocation/read");
            }
        } finally {
            bad.release();
        }
    }

    @Test
    void blueprintPreviewPagesPreserveLargeSparseSlotIdsAndPreparedToken() {
        var slots = IntStream.range(0, 1024).mapToObj(i -> new Slot(Integer.MAX_VALUE - i, false,
                new Placement(new BlockPos(i, 64, 0), BARREL, List.of()), null)).toList();
        var reply = new BlueprintScanNetwork.Reply(REQUEST, BlueprintScanNetwork.Status.READY, REV, false, slots);
        var batch = BlueprintScanNetwork.pages(reply);
        assertTrue(batch.size() > 1);
        var pages = roundTrip(batch, BLUEPRINT, LINE, REV, REQUEST);
        assertEquals(reply, BlueprintScanNetwork.decodePages(pages, RegistryAccess.EMPTY));
    }

    @Test
    void registrarPagesCarryOnlyCompleteRowsAndKeepTheCurrentViewToken() {
        var registry = new RegistrarRegistry().library(REQUEST);
        for (int i = 0; i < 300; i++) {
            registry.put(new RegistrarRegistry.Device(new UUID(0, i + 1), LINE, new BlockPos(i, 64, 1), Direction.NORTH,
                    BARREL, false, Map.of()));
        }
        var state = RegistrarSnapshot.write(registry, Map.of(LINE, "Main"), LINE, ResourceLocation.parse(WORLD),
                device -> true, device -> List.of(new RegistrarRegistry.Ref(LINE, 5, 0, -1)));
        var response = new RegistrarNetwork.Response(true, REQUEST, state);
        var batch = RegistrarNetwork.pages(response);
        assertTrue(batch.size() > 1);
        try {
            RegistrarNetwork.receive(roundTrip(batch, REGISTRAR, LINE, REV, null), RegistryAccess.EMPTY);
            assertEquals(response, RegistrarNetwork.received());
            assertTrue(RegistrarNetwork.takeOpen());
            assertFalse(RegistrarNetwork.takeOpen());
            var intent = UUID.randomUUID();
            // Only the replacement batch completes: it carries the original open intent without repeating it later.
            var replacement = RegistrarNetwork.pages(new RegistrarNetwork.Response(false, REQUEST, state, intent));
            var pages = roundTrip(replacement, REGISTRAR, LINE, REV, null);
            RegistrarNetwork.receive(pages, RegistryAccess.EMPTY);
            assertTrue(RegistrarNetwork.takeOpen());
            RegistrarNetwork.receive(pages, RegistryAccess.EMPTY);
            assertFalse(RegistrarNetwork.takeOpen());
        } finally {
            RegistrarNetwork.clear();
        }
    }

    private static DagGraphPages.Decoded graph(Batch batch, Kind kind) {
        assertTrue(batch.size() > 1);
        return DagGraphPages.decode(roundTrip(batch, kind, LINE, REV, kind == LIVE ? null : REQUEST), RegistryAccess.EMPTY);
    }

    private static List<Page> roundTrip(Batch batch, Kind kind, String line, UUID rev, UUID request) {
        var inbox = new PagedWire.Inbox();
        List<Page> result = null;
        for (int i = batch.size() - 1; i >= 0; i--) {
            result = inbox.accept(wire(batch.page(kind, 1, WORLD, line, rev, request, i)), batch.size() - i);
            if (i != 0) assertNull(result);
        }
        assertNotNull(result);
        return result;
    }

    private static Page wire(Page value) {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            Page.CODEC.encode(buf, value);
            assertTrue(buf.readableBytes() <= PagedWire.MAX_PAGE_BYTES);
            return Page.CODEC.decode(buf);
        } finally {
            buf.release();
        }
    }

    private static ScanPage uploadWire(ScanPage value) {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            ScanPage.CODEC.encode(buf, value);
            assertTrue(buf.readableBytes() <= BlueprintUploads.PAGE_BYTES);
            return ScanPage.CODEC.decode(buf);
        } finally {
            buf.release();
        }
    }

    private static NodeView node(int index) {
        int id = nodeId(index);
        var pos = new BlockPos(index, 64, 0);
        var primary = new MemberView(0, pos, "healthy");
        var members = index == 2 ? List.of(primary, new MemberView(15, pos.above(), "fault")) : List.of(primary);
        return new NodeView(id, "Barrel " + index, pos, BARREL, Direction.DOWN, Direction.DOWN,
                List.of(new Port(id, ITEM, 0)), false, ParallelDispatchMode.ROUND_ROBIN,
                members, List.of(), new CanvasPosition(index, 100 + index));
    }

    private static void addEdge(List<EdgeView> edges, int from, int to) {
        int id = edges.isEmpty() ? Integer.MAX_VALUE : 900_000_000 + edges.size() * 1009;
        edges.add(new EdgeView(id, nodeId(from), nodeId(to), List.of(), true, -1, "waiting", 17, ITEM, 0, 0));
    }

    private static int nodeId(int index) { return index == 0 ? Integer.MAX_VALUE : 500_000_000 + index * 211; }
}
