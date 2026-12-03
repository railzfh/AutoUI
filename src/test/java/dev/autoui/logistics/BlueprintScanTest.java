package dev.autoui.logistics;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Placement;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Port;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Slot;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.NodeSpec;
import dev.autoui.logistics.BlueprintScanNetwork.ConfirmRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Reply;
import dev.autoui.logistics.BlueprintScanNetwork.ScanRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Status;
import dev.autoui.logistics.dag.DagGraph;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class BlueprintScanTest {
    private static final UUID REQUEST = new UUID(1, 2), TOKEN = new UUID(3, 4);

    @Test
    void packetsRoundTripGraphInAndServerCoordinatesOut() {
        var blueprint = new WorkflowBlueprint(2, "Test", List.of(
                new NodeSpec(1, ResourceLocation.parse("minecraft:chest"), Direction.UP, Direction.DOWN)), List.of(), List.of());
        var request = ScanRequest.forBlueprint(REQUEST, "line-3", blueprint);
        assertEquals(blueprint, WorkflowBlueprint.decode(request.blueprintJson()).blueprint());
        roundTrip(ScanRequest.CODEC, request);
        roundTrip(ConfirmRequest.CODEC, new ConfirmRequest(REQUEST, "line-3", TOKEN));
        roundTrip(Reply.CODEC, new Reply(REQUEST, Status.INCOMPLETE, null, true, List.of(
                new Slot(1, false,
                        new Placement(new BlockPos(-123, 77, 3), ResourceLocation.parse("minecraft:furnace"),
                                Map.of(Port.ITEM_INPUT, Direction.UP, Port.ITEM_OUTPUT, Direction.DOWN,
                                        Port.FLUID_INPUT, Direction.WEST)), null),
                new Slot(4, false, null, MissingReason.COMPATIBLE_DEVICES_EXHAUSTED),
                new Slot(6, true, null, MissingReason.NO_COMPATIBLE_DEVICE))));
        roundTrip(Reply.CODEC, new Reply(REQUEST, Status.READY, TOKEN, false, List.of()));
        roundTrip(Reply.CODEC, new Reply(REQUEST, Status.APPLIED, null, false, List.of()));
        roundTrip(Reply.CODEC, new Reply(REQUEST, Status.LEGACY_VERSION, null, false, List.of()));
    }

    @Test
    void previewPacketsRoundTripOneWayItemFacesWithSharedMedia() {
        var chest = ResourceLocation.parse("minecraft:chest");
        roundTrip(Reply.CODEC, new Reply(REQUEST, Status.READY, TOKEN, false, List.of(
                new Slot(0, false, new Placement(new BlockPos(0, 77, 0), chest,
                        Map.of(Port.ITEM_OUTPUT, Direction.NORTH, Port.ENERGY_INPUT, Direction.WEST)), null),
                new Slot(1, false, new Placement(new BlockPos(1, 77, 0), chest,
                        Map.of(Port.ITEM_INPUT, Direction.EAST)), null),
                new Slot(2, true, new Placement(new BlockPos(2, 77, 0), WorkflowBlueprint.RELAY_BLOCK, Map.of()), null))));
    }

    @Test
    void previewPacketsRejectItemFacesOnNonItemSlotsAndNoItemFaceOnItemSlots() {
        var chest = ResourceLocation.parse("minecraft:chest");
        var itemFace = Map.of(Port.ITEM_INPUT, Direction.NORTH);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            for (var slot : List.of(
                    new Slot(0, false, new Placement(BlockPos.ZERO, chest, Map.of(Port.ENERGY_INPUT, Direction.NORTH)), null),
                    new Slot(WorkflowBlueprint.MAX_NODES, false, new Placement(BlockPos.ZERO, chest, itemFace), null),
                    new Slot(0, true, new Placement(BlockPos.ZERO, WorkflowBlueprint.RELAY_BLOCK, itemFace), null))) {
                buf.clear();
                Reply.CODEC.encode(buf, new Reply(REQUEST, Status.READY, TOKEN, false, List.of(slot)));
                assertThrows(DecoderException.class, () -> Reply.CODEC.decode(buf));
            }
        } finally {
            buf.release();
        }
    }

    @Test
    void malformedPacketEnvelopeFailsBeforeWorldAccess() {
        assertFalse(new ScanRequest(REQUEST, "line-1\n", "{}").valid());
        assertFalse(new ScanRequest(REQUEST, "line-1", "x".repeat(WorkflowBlueprint.MAX_JSON_LENGTH + 1)).valid());
        assertFalse(new ScanRequest(REQUEST, "line-1", "").valid());
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buf.writeUUID(REQUEST).writeUtf("line-1").writeVarInt(WorkflowBlueprint.MAX_JSON_LENGTH * 3 + 1);
            assertThrows(DecoderException.class, () -> ScanRequest.CODEC.decode(buf));
        } finally {
            buf.release();
        }
    }

    @Test
    void fullBoundedGraphFitsTheBlueprintPayloadCodec() {
        var nodes = IntStream.range(0, DagGraph.MAX_NODES).mapToObj(i ->
                new NodeSpec(i, ResourceLocation.parse("test:" + "a".repeat(251)), Direction.UP, Direction.DOWN)).toList();
        var edges = new ArrayList<DagGraph.Edge>();
        var filters = IntStream.range(0, DagGraph.MAX_ALLOW)
                .mapToObj(i -> "test:" + "a".repeat(121) + "%02d".formatted(i)).toList();
        for (int i = 0; i < DagGraph.MAX_EDGES; i++) {
            edges.add(new DagGraph.Edge(i, i / 8, 8 + i % 8, filters, true, DagGraph.NO_RELAY));
        }
        var blueprint = new WorkflowBlueprint(2, "Full graph", nodes, edges, List.of());
        var request = ScanRequest.forBlueprint(REQUEST, "line-9223372036854775807", blueprint);
        assertTrue(request.blueprintJson().length() > 32_767, "covers the full graph beyond vanilla's unknown-payload cap");
        assertTrue(request.valid());
        roundTrip(ScanRequest.CODEC, request);
    }

    @Test
    void previewLifetimeIncludesAWindowForReviewButExpiresAtItsBoundary() {
        assertFalse(BlueprintScanService.expired(100, 2499));
        assertTrue(BlueprintScanService.expired(100, 2500));
        assertFalse(BlueprintScanService.expired(Integer.MAX_VALUE - 10, Integer.MIN_VALUE + 20));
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
}
