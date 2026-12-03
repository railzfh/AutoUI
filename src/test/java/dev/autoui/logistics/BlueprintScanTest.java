package dev.autoui.logistics;

import dev.autoui.canvas.CanvasModel.Kind;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Role;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.SlotRequirement;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.WorldDeviceCandidate;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.BlueprintScanNetwork.ConfirmRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Placement;
import dev.autoui.logistics.BlueprintScanNetwork.Reply;
import dev.autoui.logistics.BlueprintScanNetwork.ScanRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Slot;
import dev.autoui.logistics.BlueprintScanNetwork.Status;
import dev.autoui.logistics.BlueprintScanPlanner.Candidate;
import dev.autoui.logistics.BlueprintScanPlanner.Faces;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class BlueprintScanTest {
    private static final UUID REQUEST = new UUID(1, 2), TOKEN = new UUID(3, 4);

    @Test
    void exactHintsReserveDevicesBeforeFallbackWithoutLosingSlotOrder() {
        var slots = BlueprintScanPlanner.match(List.of(
                new SlotRequirement("input", Role.SOURCE, 1, null),
                new SlotRequirement("buffer", Role.TARGET, 1, "minecraft:chest")), List.of(
                itemDevice(1, "minecraft:chest"), itemDevice(2, "minecraft:barrel")));

        assertEquals(List.of("input", "buffer"), slots.stream().map(Slot::id).toList());
        assertEquals(new BlockPos(2, 0, 0), slots.get(0).placement().pos());
        assertEquals(new BlockPos(1, 0, 0), slots.get(1).placement().pos());
    }

    @Test
    void nearerBatteriesWithItemPortsDoNotStarveEnergySlots() {
        var face = new Faces(Direction.NORTH, null);
        var batteries = new ArrayList<Candidate>();
        for (int x = 1; x <= 2; x++) {
            batteries.add(new Candidate(new WorldDeviceCandidate(x, 0, 0, "test:battery", true, false, true, false, x * x),
                    Map.of(Role.SOURCE, face, Role.TARGET, face, Role.ENERGY_SOURCE, face, Role.ENERGY_TARGET, face)));
        }
        batteries.add(itemDevice(3, "minecraft:chest"));
        batteries.add(itemDevice(4, "minecraft:chest"));
        var slots = BlueprintScanPlanner.match(List.of(new SlotRequirement("in", Role.SOURCE, 1, null),
                new SlotRequirement("out", Role.TARGET, 1, null), new SlotRequirement("fe-out", Role.ENERGY_SOURCE, 1, null),
                new SlotRequirement("fe-in", Role.ENERGY_TARGET, 1, null)), batteries);
        assertNull(BlueprintScanPlanner.layoutIssue(slots));
        assertEquals(List.of("minecraft:chest", "minecraft:chest", "test:battery", "test:battery"),
                slots.stream().map(slot -> slot.placement().blockId()).toList());
        assertEquals(4, slots.stream().map(slot -> slot.placement().pos()).distinct().count());
    }

    @Test
    void feDirectionWinsOverDistanceAndExactBlockHints() {
        var slots = BlueprintScanPlanner.match(List.of(
                new SlotRequirement("out", Role.ENERGY_SOURCE, 1, "test:receiver"),
                new SlotRequirement("in", Role.ENERGY_TARGET, 1, null)), List.of(
                energyDevice(1, "test:receiver", Role.ENERGY_TARGET, Direction.WEST),
                energyDevice(3, "test:generator", Role.ENERGY_SOURCE, Direction.EAST)));

        assertEquals(new Placement(new BlockPos(3, 0, 0), "test:generator", Direction.EAST, null),
                slots.getFirst().placement());
        assertEquals(new BlockPos(1, 0, 0), slots.getLast().placement().pos());
    }

    @Test
    void reportsExhaustedDevicesSeparatelyFromMissingCapabilities() {
        var slots = BlueprintScanPlanner.match(List.of(
                new SlotRequirement("first", Role.SOURCE, 1, null),
                new SlotRequirement("second", Role.TARGET, 1, null),
                new SlotRequirement("fluid", Role.FLUID_SOURCE, 1, null)), List.of(itemDevice(1, "minecraft:chest")));

        assertNotNull(slots.getFirst().placement());
        assertEquals(MissingReason.COMPATIBLE_DEVICES_EXHAUSTED, slots.get(1).missing());
        assertEquals(MissingReason.NO_COMPATIBLE_DEVICE, slots.get(2).missing());
    }

    @Test
    void groupsRespectSixtyFourItemsAndOnePortPerMediaRole() {
        var sources = new ArrayList<SlotRequirement>();
        for (int i = 0; i < 64; i++) sources.add(new SlotRequirement("source-" + i, Role.SOURCE, 1, null));
        assertNull(BlueprintScanPlanner.requirementsIssue(sources));
        sources.add(new SlotRequirement("overflow", Role.SOURCE, 1, null));
        assertEquals(Status.GROUP_LIMIT, BlueprintScanPlanner.requirementsIssue(sources));
        assertEquals(Status.GROUP_LIMIT, BlueprintScanPlanner.requirementsIssue(List.of(
                new SlotRequirement("first", Role.FLUID_TARGET, 1, null),
                new SlotRequirement("second", Role.FLUID_TARGET, 1, null))));
    }

    @Test
    void sharedMachineGroupRequiresSameBlockAndSidedConfiguration() {
        var furnace = new Placement(new BlockPos(0, 1, 0), "minecraft:furnace", Direction.UP, Direction.DOWN);
        assertEquals(Status.MACHINE_GROUP, BlueprintScanPlanner.layoutIssue(List.of(
                new Slot("a", Role.MACHINE, furnace, null),
                new Slot("b", Role.MACHINE, new Placement(new BlockPos(1, 1, 0), "minecraft:smoker",
                        Direction.UP, Direction.DOWN), null))));
        assertEquals(Status.MACHINE_GROUP, BlueprintScanPlanner.layoutIssue(List.of(
                new Slot("a", Role.MACHINE, furnace, null),
                new Slot("b", Role.MACHINE, new Placement(new BlockPos(1, 1, 0), "minecraft:furnace",
                        Direction.EAST, Direction.DOWN), null))));
    }

    @Test
    void packetsRoundTripStructuredCoordinatesAndEachMissingReasonWithoutClientBindings() {
        var requirements = List.of(new SlotRequirement("source", Role.SOURCE, 1, "minecraft:chest"));
        roundTrip(ScanRequest.CODEC, new ScanRequest(REQUEST, "line-3", requirements));
        roundTrip(ConfirmRequest.CODEC, new ConfirmRequest(REQUEST, "line-3", TOKEN));
        roundTrip(Reply.CODEC, new Reply(REQUEST, Status.INCOMPLETE, null, true, List.of(
                new Slot("machine", Role.MACHINE,
                        new Placement(new BlockPos(-123, 77, 3), "minecraft:furnace", Direction.UP, Direction.DOWN), null),
                new Slot("water", Role.FLUID_SOURCE, null, MissingReason.COMPATIBLE_DEVICES_EXHAUSTED),
                new Slot("output", Role.TARGET, null, MissingReason.NO_COMPATIBLE_DEVICE))));
        roundTrip(Reply.CODEC, new Reply(REQUEST, Status.APPLIED, null, false, List.of()));
    }

    @Test
    void malformedRequestsFailBeforeWorldAccess() {
        var duplicated = new SlotRequirement("id", Role.SOURCE, 1, null);
        assertFalse(new ScanRequest(REQUEST, "line-1", List.of(duplicated, duplicated)).valid());
        assertFalse(new ScanRequest(REQUEST, "line-1", List.of(new SlotRequirement("id", Role.TARGET, 2, null))).valid());
        assertFalse(new ScanRequest(REQUEST, "line-1\n", List.of(duplicated)).valid());

        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buf.writeUUID(REQUEST).writeUtf("line-1").writeVarInt(129);
            assertThrows(DecoderException.class, () -> ScanRequest.CODEC.decode(buf));
            buf.clear();
            buf.writeUUID(REQUEST).writeUtf("line-1").writeVarInt(1).writeUtf("slot").writeVarInt(-1);
            assertThrows(DecoderException.class, () -> ScanRequest.CODEC.decode(buf));
        } finally {
            buf.release();
        }
    }

    @Test
    void aMaximumSizeRequestFitsWithinTheServerboundPayloadBudget() {
        var slots = new ArrayList<SlotRequirement>();
        for (int i = 0; i < 128; i++) {
            slots.add(new SlotRequirement("n".repeat(29) + (100 + i), Role.SOURCE, 1, "test:" + "a".repeat(187)));
        }
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            ScanRequest.CODEC.encode(buf, new ScanRequest(REQUEST, "line-9223372036854775807", slots));
            assertTrue(buf.readableBytes() <= 32_767);
            assertFalse(new ScanRequest(REQUEST, "line-1",
                    List.of(new SlotRequirement("long", Role.TARGET, 1, "test:" + "a".repeat(251)))).valid());
        } finally {
            buf.release();
        }
    }

    @Test
    void overlyLongOptionalHintDoesNotPreventScanningAClipboardBlueprint() {
        var blueprint = new WorkflowBlueprint(1, "Example", List.of(new WorkflowBlueprint.NodeSpec(
                "source", Kind.SOURCE, 120, 220, Map.of("block_id", "test:" + "a".repeat(251)))), List.of());

        var request = ScanRequest.forBlueprint(REQUEST, "line-1", blueprint);

        assertTrue(request.valid());
        assertEquals(List.of(new SlotRequirement("source", Role.SOURCE, 1, null)), request.slots());
    }

    @Test
    void previewLifetimeIncludesAWindowForReviewButExpiresAtItsBoundary() {
        assertFalse(BlueprintScanService.expired(100, 2499));
        assertTrue(BlueprintScanService.expired(100, 2500));
        assertFalse(BlueprintScanService.expired(Integer.MAX_VALUE - 10, Integer.MIN_VALUE + 20));
    }

    private static Candidate itemDevice(int x, String id) {
        var faces = new Faces(Direction.NORTH, null);
        return new Candidate(new WorldDeviceCandidate(x, 0, 0, id, true, false, false, false, x * x),
                Map.of(Role.SOURCE, faces, Role.TARGET, faces));
    }

    private static Candidate energyDevice(int x, String id, Role role, Direction side) {
        return new Candidate(new WorldDeviceCandidate(x, 0, 0, id, false, false, true, false, x * x),
                Map.of(role, new Faces(side, null)));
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
