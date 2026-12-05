package dev.autoui.logistics;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Need;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Placement;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Slot;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.MemberSpec;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.NodeSpec;
import dev.autoui.logistics.BlueprintScanNetwork.ConfirmRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Progress;
import dev.autoui.logistics.BlueprintScanNetwork.Reply;
import dev.autoui.logistics.BlueprintScanNetwork.ScanPage;
import dev.autoui.logistics.BlueprintScanNetwork.ScanRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Status;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.registry.RelativeFace;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static dev.autoui.logistics.LiveLineProtocolTest.HOST;
import static dev.autoui.logistics.dag.MediaType.*;
import static net.minecraft.core.Direction.*;
import static org.junit.jupiter.api.Assertions.*;

class BlueprintScanTest {
    private static final UUID REQUEST = new UUID(1, 2), TOKEN = new UUID(3, 4);
    private static final ResourceLocation CHEST = ResourceLocation.parse("minecraft:chest");

    @Test
    void packetsRoundTripGraphInAndServerCoordinatesOut() {
        assertEquals("autoui:blueprint_scan_v29", BlueprintScanNetwork.ScanPage.ID.id().toString());
        assertEquals("autoui:blueprint_confirm_v29", ConfirmRequest.ID.id().toString());
        assertEquals("autoui:view_page_v29", PagedWire.Page.ID.id().toString());
        var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Test", List.of(
                new NodeSpec(1, CHEST, List.of(new DagGraph.Port(1, ITEM, 1)))), List.of());
        var request = ScanRequest.forBlueprint(HOST, REQUEST, "line-3", blueprint);
        assertEquals(blueprint, WorkflowBlueprint.decode(request.blueprintJson()).blueprint());
        roundTripUpload(request);
        roundTrip(ConfirmRequest.CODEC, new ConfirmRequest(HOST, REQUEST, "line-3", TOKEN));
        roundTrip(Reply.CODEC, new Reply(REQUEST, Status.INCOMPLETE, null, true, List.of(
                new Slot(1, false, new Placement(new BlockPos(-123, 77, 3), CHEST,
                        List.of(new Need(ITEM, UP, true, false), new Need(ITEM, DOWN, false, true))), null),
                new Slot(4, false, null, MissingReason.COMPATIBLE_DEVICES_EXHAUSTED),
                new Slot(6, true, null, MissingReason.NO_COMPATIBLE_DEVICE))));
        roundTrip(Reply.CODEC, new Reply(REQUEST, Status.READY, TOKEN, false, List.of()));
        roundTrip(Reply.CODEC, new Reply(REQUEST, Status.APPLIED, null, false, List.of()));
        roundTrip(Reply.CODEC, new Reply(REQUEST, Status.LEGACY_VERSION, null, false, List.of()));
    }

    @Test
    void scanConfirmationAndPreviewRejectTrailingBytes() {
        rejectsTrailing(ScanPage.CODEC, new ScanPage(HOST, REQUEST, "line-3", 2, 0, new byte[]{'{', '}'}));
        rejectsTrailing(ConfirmRequest.CODEC, new ConfirmRequest(HOST, REQUEST, "line-3", TOKEN));
        rejectsTrailing(Reply.CODEC, new Reply(REQUEST, Status.APPLIED, null, false, List.of()));
    }

    @Test
    void progressIsBoundToTheSameHostAndCorrelatedTicket() {
        var progress = new Progress(HOST, REQUEST);
        roundTrip(Progress.CODEC, progress);
        rejectsTrailing(Progress.CODEC, progress);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            Progress.CODEC.encode(buf, progress);
            assertTrue(buf.readableBytes() <= HostToken.MAX_WIRE_BYTES + 16);
        } finally {
            buf.release();
        }
    }

    @Test
    void previewRoundTripKeepsAllFacesIncludingASecondOfTheSameMediaAndEnergyOnlyNode() {
        var ports = List.of(new Need(ITEM, NORTH, false, true), new Need(FLUID, WEST, false, true),
                new Need(FLUID, UP, false, true), new Need(ENERGY, EAST, true, true, true), new Need(ITEM, SOUTH, false, false));
        roundTrip(Reply.CODEC, new Reply(REQUEST, Status.READY, TOKEN, false, List.of(
                new Slot(0, false, new Placement(new BlockPos(0, 77, 0), CHEST, ports), null),
                new Slot(1, false, new Placement(new BlockPos(1, 77, 0), CHEST,
                        List.of(new Need(ENERGY, EAST, true, false))), null),
                new Slot(2, true, new Placement(new BlockPos(2, 77, 0), WorkflowBlueprint.RELAY_BLOCK, List.of()), null))));
    }

    @Test
    void previewCarriesEveryPhysicalMemberAtTheProtocolLimit() {
        var ports = new ArrayList<Need>();
        for (var media : MediaType.values()) {
            for (var side : Direction.values()) ports.add(new Need(media, side, true, true));
        }
        var slots = new ArrayList<Slot>();
        var maxBlockId = ResourceLocation.parse("test:" + "a".repeat(251));
        for (int node = 0; node < 32; node++) {
            for (int member = 0; member < 16; member++) {
                var pos = new BlockPos(-120, 68 + member, 251 + node);
                slots.add(new Slot(node, member, false, new Placement(pos, maxBlockId, ports), null));
            }
        }
        roundTrip(Reply.CODEC, new Reply(REQUEST, Status.READY, TOKEN, false, slots));
    }

    @Test
    void previewWireCoordinatesIncludeBothWorldHeightLimitsWithoutRegistryBootstrap() {
        var ports = List.of(new Need(ITEM, UP, true, false));
        var bottom = new Placement(new BlockPos(-30_000_000, -2032, 0), CHEST, ports);
        var top = new Placement(new BlockPos(29_999_999, 2031, 0), CHEST, ports);
        roundTrip(Reply.CODEC, new Reply(REQUEST, Status.READY, TOKEN, false, List.of(
                new Slot(0, false, bottom, null), new Slot(1, false, top, null))));
    }

    @Test
    void previewCannotClaimInvalidRepeatedOrMismatchedMemberBindings() {
        var ports = List.of(new Need(ITEM, NORTH, false, true));
        var primary = new Slot(0, false, new Placement(BlockPos.ZERO, CHEST, ports), null);
        var member = new Slot(0, 7, false, new Placement(BlockPos.ZERO.east(), CHEST, ports), null);
        roundTrip(Reply.CODEC, new Reply(REQUEST, Status.READY, TOKEN, false, List.of(primary,
                new Slot(0, 63, false, member.placement(), null))));
        for (var slots : List.of(
                List.of(member),
                List.of(primary, member, new Slot(0, 7, false, new Placement(BlockPos.ZERO.west(), CHEST, ports), null)),
                List.of(primary, new Slot(0, 64, false, member.placement(), null)),
                List.of(primary, new Slot(2, false, primary.placement(), null)),
                List.of(primary, new Slot(0, 7, false,
                        new Placement(new BlockPos(30_000_000, 0, 0), CHEST, ports), null)),
                List.of(primary, new Slot(0, 7, false,
                        new Placement(new BlockPos(0, 2032, 0), CHEST, ports), null)),
                List.of(primary, new Slot(0, 7, false, new Placement(BlockPos.ZERO.east(),
                        ResourceLocation.parse("minecraft:barrel"), ports), null)),
                List.of(primary, new Slot(0, 7, false,
                        new Placement(BlockPos.ZERO.east(), CHEST, List.of(new Need(ITEM, SOUTH, false, true))), null)))) {
            assertThrows(IllegalArgumentException.class, () -> new Reply(REQUEST, Status.READY, TOKEN, false, slots));
        }
    }

    @Test
    void rejectsDuplicatePortFacesAndPortsOnRelays() {
        var port = new Need(ENERGY, NORTH, true, false);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            for (var slot : List.of(
                    new Slot(0, false, null, MissingReason.NO_COMPATIBLE_DEVICE),
                    new Slot(0, false, new Placement(BlockPos.ZERO, CHEST, List.of(port, port)), null),
                    new Slot(-1, false, new Placement(BlockPos.ZERO, CHEST, List.of(port)), null),
                    new Slot(0, true, new Placement(BlockPos.ZERO, WorkflowBlueprint.RELAY_BLOCK, List.of(port)), null),
                    new Slot(0, false, new Placement(BlockPos.ZERO, WorkflowBlueprint.RELAY_BLOCK, List.of()), null))) {
                buf.clear();
                assertThrows(IllegalArgumentException.class, () ->
                        Reply.CODEC.encode(buf, new Reply(REQUEST, Status.READY, TOKEN, false, List.of(slot))));
                assertEquals(0, buf.writerIndex(), "reject inconsistent preview before writing the envelope");
            }
        } finally {
            buf.release();
        }
    }

    @Test
    void previewRoundTripsAnArrayWhoseMembersHaveDifferentPhysicalFaces() {
        var primary = new Placement(BlockPos.ZERO, CHEST, List.of(new Need(ITEM, EAST, false, true)), NORTH);
        var member = new Placement(BlockPos.ZERO.east(), CHEST, List.of(new Need(ITEM, NORTH, false, true)), WEST);
        var unconfigured = new Placement(BlockPos.ZERO.west(), CHEST, List.of(), SOUTH);
        roundTrip(Reply.CODEC, new Reply(REQUEST, Status.READY, TOKEN, false, List.of(
                new Slot(0, false, primary, null), new Slot(0, 4, false, member, null),
                new Slot(1, false, unconfigured, null))));
    }

    @Test
    void aPreviewCannotClaimBufferCapacityOnAnOutputOnlyFace() {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            var placement = new Placement(BlockPos.ZERO, CHEST, List.of(new Need(FLUID, UP, false, true)));
            var reply = new Reply(REQUEST, Status.READY, TOKEN, false, List.of(new Slot(0, false, placement, null)));
            Reply.CODEC.encode(buf, reply);
            buf.setByte(buf.writerIndex() - 1, 6);
            assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
        } finally {
            buf.release();
        }
    }

    @Test
    void malformedPacketEnvelopeFailsBeforeWorldAccess() {
        assertFalse(new ScanRequest(HOST, REQUEST, "line-1\n", "{}").valid());
        assertFalse(new ScanRequest(HOST, REQUEST, "line-1", "\u0800".repeat(BlueprintUploads.MAX_BYTES / 3 + 1)).valid());
        assertFalse(new ScanRequest(HOST, REQUEST, "line-1", "").valid());
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            HostToken.CODEC.encode(buf, HOST);
            buf.writeUUID(REQUEST).writeUtf("line-1").writeVarInt(BlueprintUploads.MAX_BYTES + 1).writeVarInt(0);
            assertThrows(DecoderException.class, () -> ScanPage.CODEC.decode(buf));
            buf.clear();
            HostToken.CODEC.encode(buf, HOST);
            buf.writeUUID(REQUEST).writeUtf("line-1");
            assertThrows(DecoderException.class, () -> ConfirmRequest.CODEC.decode(buf), "confirmation must supply its token");
            buf.clear();
            buf.writeUUID(REQUEST).writeUtf("line-1").writeUUID(TOKEN);
            assertThrows(DecoderException.class, () -> ConfirmRequest.CODEC.decode(buf), "confirmation must supply its host session");
        } finally {
            buf.release();
        }
    }

    @Test
    void fullBoundedGraphFitsTheBlueprintPayloadCodec() {
        var nodes = new ArrayList<NodeSpec>();
        var members = IntStream.range(1, 16).mapToObj(id -> new MemberSpec(id, new BlockPos(id, 0, 0))).toList();
        for (int i = 0; i < 32; i++) {
            var ports = new ArrayList<DagGraph.Port>();
            for (var type : MediaType.values()) {
                for (var side : RelativeFace.values()) ports.add(new DagGraph.Port(i, type, side.code()));
            }
            nodes.add(new NodeSpec(i, ResourceLocation.parse("test:" + "a".repeat(251)), ports, false,
                    ParallelDispatchMode.PRIORITY_FILL, members));
        }
        var edges = new ArrayList<DagGraph.Edge>();
        var filters = IntStream.range(0, DagGraph.MAX_ALLOW)
                .mapToObj(i -> "test:" + "a".repeat(123) + "#" + "%064x".formatted(i)).toList();
        for (int i = 0; i < 48; i++) {
            edges.add(new DagGraph.Edge(i, i % 8, 8 + i / 8, filters, true, DagGraph.NO_RELAY, FLUID, 2, 2,
                    EdgeRole.OVERFLOW, 3,
                    new ThresholdRule(ThresholdRule.Mode.SOURCE_ABOVE, ThresholdRule.Unit.ABSOLUTE, Integer.MAX_VALUE)));
        }
        var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Full graph", nodes, edges);
        var request = ScanRequest.forBlueprint(HOST, REQUEST, "line-9223372036854775807", blueprint);
        assertTrue(request.blueprintJson().length() > 32_767, "covers the full graph beyond vanilla's unknown-payload cap");
        assertTrue(request.valid());
        roundTripUpload(request);
        assertEquals(blueprint, WorkflowBlueprint.decode(request.blueprintJson()).blueprint());
    }

    @Test
    void previewLifetimeIncludesAWindowForReviewButExpiresAtItsBoundary() {
        assertFalse(BlueprintScanService.expired(100, 2499));
        assertTrue(BlueprintScanService.expired(100, 2500));
        assertFalse(BlueprintScanService.expired(Integer.MAX_VALUE - 10, Integer.MIN_VALUE + 20));
    }

    @Test
    void fragmentedUploadNeverConsumesBytesFromAnotherHostOrReopenedSession() {
        byte[] bytes = new byte[BlueprintUploads.FRAGMENT_BYTES + 1];
        var sender = new BlueprintUploads.Outgoing(HOST, REQUEST, "line-1", bytes);
        var first = sender.next();
        var incoming = new BlueprintUploads.Incoming(first, 0, () -> true);
        assertTrue(incoming.accept(first, 0));
        var suffix = sender.next();
        for (var other : List.of(new HostToken(TOKEN, HOST.sessionId(), HOST.dimension()),
                new HostToken(HOST.hostId(), TOKEN, HOST.dimension()))) {
            assertFalse(incoming.accept(new ScanPage(other, REQUEST, "line-1", bytes.length, 1, new byte[]{1}), 1));
            assertFalse(incoming.done());
        }
        assertTrue(incoming.accept(suffix, 2));
        assertTrue(incoming.done());
        assertArrayEquals(bytes, incoming.bytes);
    }

    private static void roundTripUpload(ScanRequest request) {
        var outgoing = new BlueprintUploads.Outgoing(request.host(), request.requestId(), request.expectedLine(),
                request.blueprintJson().getBytes(StandardCharsets.UTF_8));
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            ScanPage.CODEC.encode(buf, outgoing.next());
            var first = ScanPage.CODEC.decode(buf);
            assertEquals(request.host(), first.host());
            var upload = new BlueprintUploads.Incoming(first, 0, () -> true);
            assertTrue(upload.accept(first, 0));
            int tick = 1;
            while (!outgoing.done()) {
                buf.clear();
                ScanPage.CODEC.encode(buf, outgoing.next());
                assertTrue(upload.accept(ScanPage.CODEC.decode(buf), tick++));
            }
            assertEquals(request.blueprintJson(), assertDoesNotThrow(upload::json));
        } finally {
            buf.release();
        }
    }

    private static <T> void roundTrip(StreamCodec<FriendlyByteBuf, T> codec, T payload) {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            codec.encode(buf, payload);
            assertEquals(payload, codec.decode(buf));
            assertEquals(0, buf.readableBytes());
        } finally {
            buf.release();
        }
    }

    private static <T> void rejectsTrailing(StreamCodec<FriendlyByteBuf, T> codec, T payload) {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            codec.encode(buf, payload);
            buf.writeByte(0);
            assertThrows(DecoderException.class, () -> codec.decode(buf));
        } finally {
            buf.release();
        }
    }
}
