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
import dev.autoui.logistics.PagedWire.Control;
import dev.autoui.logistics.PagedWire.GraphState;
import dev.autoui.logistics.PagedWire.Kind;
import dev.autoui.logistics.PagedWire.Page;
import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.DagGraphCodec;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Result;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Step;
import dev.autoui.logistics.profiling.LineTimingSnapshot;
import dev.autoui.logistics.registry.RegistrarNetwork;
import dev.autoui.logistics.registry.RegistrarPorts;
import dev.autoui.logistics.registry.RegistrarRegistry;
import dev.autoui.logistics.registry.RegistrarSnapshot;
import dev.autoui.logistics.telemetry.LineTelemetry.RateSnapshot;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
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
import java.util.concurrent.atomic.AtomicInteger;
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
        var page = batch.page(READ, 1, LiveLineProtocolTest.HOST, LINE, REV, REQUEST, 0);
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
    void maintenancePausesBeforeAuthorizationAndResumesTheNextUnsentPage() {
        var outbox = new PagedNetwork.Outbox<String>();
        var writable = new AtomicBoolean();
        var authorized = new AtomicBoolean(true);
        var checked = new AtomicInteger();
        var sent = new ArrayList<Integer>();
        var aborted = new ArrayList<PagedNetwork.Failure>();
        assertTrue(outbox.offer("owner", READ, LINE, REV, transfer(3, 18_000), 1, () -> {
            checked.incrementAndGet();
            return authorized.get();
        }, writable::get, sent::add, aborted::add));
        writable.set(true);

        outbox.pump(1, (owner, host, line, units, work) -> false);
        assertEquals(1, checked.get(), "do not probe the blocked backlog before charging");
        assertTrue(sent.isEmpty());

        var credit = new AtomicInteger(1);
        PagedNetwork.Outbox.Maintenance<String> budget = (owner, host, line, units, work) -> {
            assertEquals("owner", owner);
            assertEquals(LINE, line);
            assertTrue(units > 0);
            if (credit.getAndDecrement() <= 0) return false;
            work.run();
            return true;
        };
        outbox.pump(2, budget);
        assertEquals(List.of(0), sent);
        credit.set(1);
        outbox.pump(3, budget);
        assertEquals(List.of(0, 1), sent);

        authorized.set(false);
        credit.set(1);
        outbox.pump(4, budget);
        assertEquals(List.of(0, 1), sent);
        assertEquals(List.of(PagedNetwork.Failure.STALE), aborted);
    }

    @Test
    void guardedPagesWaitForBudgetAndWritabilityAndDropTheRevokedSuffix() {
        var outbox = new PagedNetwork.Outbox<String>();
        var writable = new AtomicBoolean(true);
        var deferred = new AtomicBoolean(true);
        var checked = new ArrayList<Integer>();
        var sent = new ArrayList<Integer>();
        var aborted = new ArrayList<PagedNetwork.Failure>();
        assertTrue(outbox.offer("owner", REGISTRAR, LINE, REV, transfer(3, 18_000), 1, () -> true, writable::get,
                index -> {
                    checked.add(index);
                    if (index == 2) return PagedNetwork.PageGate.REVOKED;
                    if (index == 1 && deferred.get()) return PagedNetwork.PageGate.DEFER;
                    return PagedNetwork.PageGate.SEND;
                }, sent::add, aborted::add));
        outbox.pump(1, (owner, host, line, units, work) -> false);
        writable.set(false);
        outbox.pump(2);
        assertTrue(checked.isEmpty());
        assertTrue(sent.isEmpty());

        writable.set(true);
        outbox.pump(3);
        assertEquals(List.of(0, 1), checked);
        assertEquals(List.of(0), sent);
        assertTrue(aborted.isEmpty());

        deferred.set(false);
        outbox.pump(4);
        assertEquals(List.of(0, 1, 1, 2), checked);
        assertEquals(List.of(0, 1), sent);
        assertEquals(List.of(PagedNetwork.Failure.REVOKED), aborted);
        assertFalse(outbox.current("owner", REGISTRAR, LINE, REV));
    }

    @Test
    void aPageCheckThatRevokesAuthorityCannotPublishTheCheckedPage() {
        var outbox = new PagedNetwork.Outbox<String>();
        var authorized = new AtomicBoolean(true);
        var sent = new ArrayList<Integer>();
        var aborted = new ArrayList<PagedNetwork.Failure>();
        assertTrue(outbox.offer("owner", REGISTRAR, LINE, REV, transfer(2, 18_000), 1, authorized::get, () -> true,
                index -> {
                    if (index == 1) authorized.set(false);
                    return PagedNetwork.PageGate.SEND;
                }, sent::add, aborted::add));
        outbox.pump(1);
        assertEquals(List.of(0), sent);
        assertEquals(List.of(PagedNetwork.Failure.REVOKED), aborted);
    }

    @Test
    void healthyThreeHundredPageBatchesFinishWithTwentyPlayersUnderTheServerCap() {
        var outbox = new PagedNetwork.Outbox<Integer>();
        var batch = transfer(38_400, 32);
        assertEquals(300, batch.size());
        var inboxes = IntStream.range(0, 20).mapToObj(i -> new PagedWire.Inbox()).toList();
        int[] tick = {1};
        int[] perTick = {0};
        int[] received = new int[20];
        var complete = new ArrayList<Integer>();
        for (int i = 0; i < 20; i++) {
            int player = i;
            long sequence = outbox.nextSequence();
            assertTrue(outbox.offer(player, READ, LINE, REV, batch, tick[0], () -> true, () -> true, index -> {
                perTick[0]++;
                received[player]++;
                var pages = inboxes.get(player).accept(batch.page(READ, sequence, LiveLineProtocolTest.HOST, LINE, REV, REQUEST, index), tick[0]);
                if (pages != null) {
                    assertEquals(300, pages.size());
                    complete.add(player);
                }
            }));
        }
        for (; tick[0] < 400 && complete.size() < 20; tick[0]++) {
            if (tick[0] != 1) perTick[0] = 0;
            outbox.pump(tick[0]);
            assertTrue(perTick[0] <= 16);
            inboxes.forEach(inbox -> inbox.expire(tick[0]));
        }
        assertEquals(20, complete.size(), java.util.Arrays.toString(received));
        assertTrue(tick[0] > 320);
    }

    @Test
    void theSecondSixPointFourMegabyteTransferGetsATinyReplyEvenWithTheBulkBudgetSpent() {
        var outbox = new PagedNetwork.Outbox<String>();
        var batch = transfer(300, 21_320);
        assertEquals(6_444_000, batch.cost());
        var pages = new ArrayList<Integer>();
        assertTrue(outbox.offer("owner", LIVE, LINE, REV, batch, 1, () -> true, () -> true, pages::add));
        outbox.pump(1);
        assertEquals(List.of(0, 1), pages);
        assertFalse(outbox.offer("owner", READ, LINE, REV, batch, 1, () -> true, () -> true, index -> fail("over quota")));
        var replies = new AtomicInteger();
        assertTrue(outbox.offerControl("owner", READ, REQUEST, 2, 1, () -> true, () -> true, replies::incrementAndGet));
        assertEquals(1, replies.get(), "bulk traffic must not delay a compact retry");
        for (int tick = 2; tick <= 160; tick++) outbox.pump(tick);
        assertEquals(300, pages.size());
        assertTrue(outbox.offer("owner", READ, LINE, REV, batch, 161, () -> true, () -> true, index -> {}));
    }

    @Test
    void unwritableControlReceiptsAreBoundedAndExpireWithoutBeingSentLater() {
        var outbox = new PagedNetwork.Outbox<String>();
        var written = new ArrayList<Integer>();
        var writable = new AtomicBoolean();
        for (int index = 0; index < 8; index++) {
            int receipt = index;
            assertTrue(outbox.offerControl("owner", EDIT, new UUID(0, index), index + 1, 1, () -> true,
                    writable::get, () -> written.add(receipt)));
        }
        assertFalse(outbox.offerControl("owner", EDIT, REQUEST, 9, 1, () -> true, writable::get, () -> fail()));
        assertTrue(outbox.offerControl("owner", LIVE, null, 10, 1, () -> true, writable::get, () -> fail()));
        outbox.pump(49);
        writable.set(true);
        outbox.pump(50);
        assertTrue(written.isEmpty());
        assertTrue(outbox.offerControl("owner", EDIT, REQUEST, 11, 50, () -> true, writable::get, () -> written.add(9)));
        assertEquals(List.of(9), written);
    }

    @Test
    void anAppliedEditCanBeAcknowledgedWithoutDisclosingAnOlderViewOrItsTokens() {
        var before = new Reply(LINE, true, List.of(node(1)), List.of(), "ok", ExecutionProfile.DEFAULT,
                -1, -1, -1, Map.of(), REV);
        var result = new Result(REQUEST, before, new Step(new UUID(0, 8), new UUID(0, 9)), null);
        var redacted = PagedNetwork.redacted(result);
        assertTrue(redacted.applied());
        assertEquals(REQUEST, redacted.id());
        assertEquals("edit_applied_refresh", redacted.view().diagnostic());
        assertNull(redacted.view().lineId());
        assertNull(redacted.view().revision());
        assertNull(redacted.step());
        assertTrue(redacted.view().nodes().isEmpty());
        assertFalse(PagedNetwork.redacted(new Result(REQUEST, new Reply(LINE, true, List.of(), List.of(),
                "edit_conflict", ExecutionProfile.DEFAULT, -1, -1, -1, REV), null, null)).applied());
    }

    @Test
    void aRepresentableV13GraphKeepsItsControlStateWhenItExceedsTheV29BulkBudget() {
        var ids = IntStream.range(0, 100).boxed().toList();
        var logicalPorts = ids.stream().map(id -> new Port(id, ITEM, 0, Port.INPUT | Port.OUTPUT)).toList();
        var filters = IntStream.range(0, 16).mapToObj(id -> "minecraft:" + "a".repeat(114) + (10 + id)).toList();
        var logicalEdges = new ArrayList<DagGraph.Edge>();
        for (int from : ids) for (int to = from + 1; to < ids.size() && logicalEdges.size() < 4020; to++) {
            logicalEdges.add(new DagGraph.Edge(logicalEdges.size(), from, to, filters, true, -1, ITEM, 0, 0));
        }
        var graph = new DagGraph(ids, logicalEdges, logicalPorts, Map.of(), Map.of(), ExecutionProfile.DEFAULT);
        var saved = DagGraphCodec.encode(graph);
        assertEquals(8_350_661, saved.length);
        assertEquals(13, saved[0]);
        assertEquals(graph, DagGraphCodec.decode(saved));
        var nodes = ids.stream().map(id -> new NodeView(id, "Barrel", new BlockPos(id, 64, 0), BARREL,
                Direction.DOWN, Direction.DOWN, List.of(logicalPorts.get(id)))).toList();
        var edges = logicalEdges.stream().map(e -> new EdgeView(e.id(), e.from(), e.to(), e.allow(), true,
                -1, "held", 0, ITEM, 0, 0)).toList();
        var live = new Snapshot(new LineSelection(LINE, "Main", 0, 2, false), true, false, BlockingReason.EDGE_FAULT,
                0, 0, nodes, edges, 17, RateSnapshot.EMPTY,
                List.of(new LineOverview(LINE, "Main", true, true, 0, LineTimingSnapshot.EMPTY),
                        new LineOverview("line-2", "Backup", false, false, 0, LineTimingSnapshot.EMPTY)),
                ExecutionProfile.DEFAULT, BlockPos.ZERO, true, true, false, REV);
        assertThrows(IllegalArgumentException.class, () -> DagGraphPages.live(live));
        var delivery = DagGraphPages.prepareLive(live);
        assertNull(delivery.bulk());
        var snap = DagGraphPages.decodeControl(control(DagGraphPages.live(delivery.control()), LIVE, GraphState.LIMIT),
                RegistryAccess.EMPTY).live();
        assertFalse(snap.hasTopology());
        assertEquals(GraphState.LIMIT, snap.graphState());
        assertTrue(snap.canStop());
        assertEquals(17, snap.pending());
        assertEquals(live.selection(), snap.selection());
        assertEquals(live.overview(), snap.overview());
        assertEquals(REV, snap.graphRevision());
        assertEquals(BlockingReason.EDGE_FAULT, snap.blockingReason());
        assertThrows(IllegalArgumentException.class, () ->
                dev.autoui.canvas.blueprint.WorkflowBlueprint.fromSnapshot("Not an empty canvas", snap));

        var view = new Reply(LINE, true, nodes, edges, "ok", ExecutionProfile.DEFAULT, -1, -1, -1, Map.of(), REV);
        var step = new Step(new UUID(0, 8), new UUID(0, 9));
        var result = new Result(REQUEST, view, step, null);
        var compact = DagGraphPages.compactReceipt(result, GraphState.PENDING);
        var received = DagGraphPages.decodeControl(control(DagGraphPages.reply(compact.view(), compact), EDIT, GraphState.PENDING),
                RegistryAccess.EMPTY).receipt();
        assertEquals(REQUEST, received.id());
        assertEquals("ok", received.view().diagnostic());
        assertEquals(REV, received.view().revision());
        assertEquals(step, received.step());
        assertFalse(received.view().hasTopology());
    }

    private static Control control(Batch batch, Kind kind, GraphState state) {
        var packed = new Control(batch.page(kind, 2, LiveLineProtocolTest.HOST, LINE, REV, kind == LIVE ? null : REQUEST, 0), state);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            Control.CODEC.encode(buf, packed);
            assertTrue(buf.readableBytes() <= PagedWire.MAX_CONTROL_BYTES);
            return Control.CODEC.decode(buf);
        } finally {
            buf.release();
        }
    }

    private static Batch transfer(int entries, int bytesPerEntry) {
        try (var builder = new PagedWire.Builder()) {
            for (int i = 0; i < entries; i++) builder.add(buf -> buf.writeZero(bytesPerEntry));
            return builder.finish();
        }
    }

    @Test
    void blueprintUploadsReassembleExactUtf8BytesAcrossBoundariesAndRejectInvalidGeometry() throws Exception {
        var json = "\"" + "\u0800".repeat(350_000) + "\"";
        var outgoing = new BlueprintUploads.Outgoing(LiveLineProtocolTest.HOST, REQUEST, LINE, json.getBytes(StandardCharsets.UTF_8));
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
                HostToken.CODEC.encode(bad, LiveLineProtocolTest.HOST);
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
        var wandHost = new HostToken(REQUEST, REQUEST, ResourceLocation.parse(WORLD));
        var authority = new RegistrarSnapshot.Authority(wandHost.hostId(), BlockPos.ZERO, true, 16, null);
        for (int i = 1; i <= 1121; i++) {
            var row = new RegistrarRegistry.Device(new UUID(0, i), LINE, new BlockPos(i, 64, 1), Direction.NORTH,
                    BARREL, i == 1121, Map.of());
            registry.put(row.withPorts(LINE, RegistrarPorts.EMPTY.with(4, 2)));
        }
        var hidden = new UUID(0, 1120).toString();
        var state = RegistrarSnapshot.write(registry, Map.of(LINE, "Main"), LINE, ResourceLocation.parse(WORLD),
                device -> !device.id().toString().equals(hidden), device -> List.of(new RegistrarRegistry.Ref(LINE, 5, 13, -1)),
                authority);
        var response = new RegistrarNetwork.Response(true, REQUEST, state);
        Batch batch;
        try (var writer = RegistrarNetwork.PageWriter.start(true, REQUEST, null, registry, Map.of(LINE, "Main"),
                LINE, ResourceLocation.parse(WORLD), device -> List.of(new RegistrarRegistry.Ref(LINE, 5, 13, -1)), authority)) {
            for (var row : registry.devices()) {
                if (!row.id().toString().equals(hidden)) writer.device(row, List.of(new RegistrarRegistry.Ref(LINE, 5, 13, -1)));
            }
            batch = writer.finish();
        }
        assertTrue(batch.size() > 1);
        try {
            RegistrarNetwork.receive(roundTrip(batch, Kind.WAND, LINE, REV, null, wandHost), RegistryAccess.EMPTY);
            assertEquals(response, RegistrarNetwork.received(RegistrarNetwork.Source.WAND));
            var devices = RegistrarNetwork.received(RegistrarNetwork.Source.WAND).state().getList("devices", Tag.TAG_COMPOUND);
            assertEquals(1120, devices.size());
            assertTrue(devices.stream().noneMatch(row -> ((CompoundTag) row).getString("id").equals(hidden)));
            assertEquals(new UUID(0, 513).toString(), devices.getCompound(512).getString("id"));
            var last = devices.getCompound(1119);
            assertEquals(new UUID(0, 1121).toString(), last.getString("id"));
            assertEquals("LOST", last.getString("status"));
            assertEquals(2, last.getByteArray("ports")[4]);
            assertEquals(13, last.getList("refs", Tag.TAG_COMPOUND).getCompound(0).getInt("member"));
            assertTrue(RegistrarNetwork.takeOpen());
            assertFalse(RegistrarNetwork.takeOpen());
            var intent = UUID.randomUUID();
            // Only the replacement batch completes: it carries the original open intent without repeating it later.
            var replacement = RegistrarNetwork.pages(new RegistrarNetwork.Response(false, REQUEST, state, intent));
            var pages = roundTrip(replacement, Kind.WAND, LINE, REV, null, wandHost);
            RegistrarNetwork.receive(pages, RegistryAccess.EMPTY);
            assertTrue(RegistrarNetwork.takeOpen());
            RegistrarNetwork.receive(pages, RegistryAccess.EMPTY);
            assertFalse(RegistrarNetwork.takeOpen());
            var malformed = new ArrayList<>(pages);
            var end = malformed.getLast();
            malformed.set(malformed.size() - 1, new Page(end.kind(), end.sequence(), end.host(), end.line(),
                    end.revision(), end.request(), end.index(), end.total(), end.entries(), new byte[end.entries()]));
            assertThrows(DecoderException.class, () -> RegistrarNetwork.receive(malformed, RegistryAccess.EMPTY));
            assertThrows(DecoderException.class, () -> RegistrarNetwork.receive(pages.subList(0, pages.size() - 1), RegistryAccess.EMPTY));
            assertEquals(intent, RegistrarNetwork.received(RegistrarNetwork.Source.WAND).openIntent(),
                    "a rejected late row must not clear or replace the prior view");
        } finally {
            RegistrarNetwork.clear();
        }
    }

    @Test
    void registrarRedactionPreservesAnUnconsumedOpenIntentButDoesNotReopenAConsumedOne() {
        var wandHost = new HostToken(UUID.randomUUID(), REQUEST, ResourceLocation.parse(WORLD));
        var library = new RegistrarRegistry().library(wandHost.hostId());
        var state = RegistrarSnapshot.write(library, Map.of(LINE, "Main"), LINE, ResourceLocation.parse(WORLD),
                row -> true, row -> List.of(), new RegistrarSnapshot.Authority(wandHost.hostId(), BlockPos.ZERO, true, 16, null));
        var intent = UUID.randomUUID();
        var allowed = roundTrip(RegistrarNetwork.pages(new RegistrarNetwork.Response(false, REQUEST, state, intent)),
                Kind.WAND, LINE, REV, null, wandHost);
        var redacted = roundTrip(RegistrarNetwork.pages(new RegistrarNetwork.Response(false,
                RegistrarNetwork.NO_VIEW, RegistrarSnapshot.empty())), Kind.WAND, null, null, null, wandHost);
        try {
            RegistrarNetwork.receive(allowed, RegistryAccess.EMPTY);
            RegistrarNetwork.receive(redacted, RegistryAccess.EMPTY);
            assertFalse(RegistrarNetwork.takeOpen());
            RegistrarNetwork.receive(allowed, RegistryAccess.EMPTY);
            assertTrue(RegistrarNetwork.takeOpen());

            RegistrarNetwork.receive(redacted, RegistryAccess.EMPTY);
            RegistrarNetwork.receive(allowed, RegistryAccess.EMPTY);
            assertFalse(RegistrarNetwork.takeOpen(), "refreshing the same open intent must not reopen the UI");
        } finally {
            RegistrarNetwork.clear();
        }
    }

    @Test
    void wandPagesCannotReplaceTheConsoleOrPublishMismatchedHostMetadata() {
        var console = LiveLineProtocolTest.HOST;
        var wand = new HostToken(UUID.randomUUID(), REQUEST, console.dimension());
        var library = new RegistrarRegistry().library(wand.hostId());
        var state = RegistrarSnapshot.write(library, Map.of(LINE, "Read Only Factory"), LINE, wand.dimension(),
                row -> true, row -> List.of(), new RegistrarSnapshot.Authority(wand.hostId(), BlockPos.ZERO, false, 16, null));
        var batch = RegistrarNetwork.pages(new RegistrarNetwork.Response(false, REQUEST, state));
        try {
            assertThrows(DecoderException.class, () -> RegistrarNetwork.receive(roundTrip(batch, REGISTRAR, LINE, REV, null, console),
                    RegistryAccess.EMPTY));
            assertThrows(DecoderException.class, () -> RegistrarNetwork.receive(roundTrip(batch, Kind.WAND, LINE, REV, null, console),
                    RegistryAccess.EMPTY));
            RegistrarNetwork.receive(roundTrip(batch, Kind.WAND, LINE, REV, null, wand), RegistryAccess.EMPTY);
            var retiredOtherHost = RegistrarNetwork.pages(new RegistrarNetwork.Response(false, RegistrarNetwork.NO_VIEW, RegistrarSnapshot.empty()));
            RegistrarNetwork.receive(roundTrip(retiredOtherHost, Kind.WAND, null, null, null, console), RegistryAccess.EMPTY);
            assertEquals(REQUEST, RegistrarNetwork.received(RegistrarNetwork.Source.WAND).view());
            assertNull(RegistrarNetwork.received(RegistrarNetwork.Source.CONSOLE));
        } finally {
            RegistrarNetwork.clear();
        }
    }

    private static DagGraphPages.Decoded graph(Batch batch, Kind kind) {
        assertTrue(batch.size() > 1);
        return DagGraphPages.decode(roundTrip(batch, kind, LINE, REV, kind == LIVE ? null : REQUEST), RegistryAccess.EMPTY);
    }

    private static List<Page> roundTrip(Batch batch, Kind kind, String line, UUID rev, UUID request) {
        return roundTrip(batch, kind, line, rev, request, LiveLineProtocolTest.HOST);
    }

    private static List<Page> roundTrip(Batch batch, Kind kind, String line, UUID rev, UUID request, HostToken host) {
        var inbox = new PagedWire.Inbox();
        List<Page> result = null;
        for (int i = batch.size() - 1; i >= 0; i--) {
            result = inbox.accept(wire(batch.page(kind, 1, host, line, rev, request, i)), batch.size() - i);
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
