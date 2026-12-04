package dev.autoui.client.highlight;

import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class CanvasLocatorTest {
    private static final String DIMENSION = "minecraft:overworld";
    private static final UUID DEVICE = UUID.fromString("6f423bf9-a83c-45bf-9e4e-6ee32ab98daa");
    private static final BlockPos POSITION = new BlockPos(12, 64, -5);
    private static final Vec3 ORIGIN = new Vec3(0.5, 64.5, 0.5);

    @Test
    void wholeArrayAndSingleMemberUseSavedSlotsRatherThanRowOrPageIndices() {
        var primary = new MemberView(0, BlockPos.ZERO, "healthy");
        var lost = new MemberView(7, POSITION, "lost", DEVICE, Direction.WEST, false);
        var missing = new MemberView(2, null, "missing");
        var unloaded = new MemberView(15, POSITION.above(), "unloaded");
        var node = array(List.of(primary, lost, missing, unloaded));
        assertEquals(List.of(primary, lost, unloaded), CanvasLocator.membersFor(node, -1));
        assertEquals(List.of(lost), CanvasLocator.membersFor(node, 7));
        assertEquals(List.of(primary), CanvasLocator.membersFor(node, 0));
        assertEquals(List.of(), CanvasLocator.membersFor(node, 1));
        assertEquals(List.of(), CanvasLocator.membersFor(node, 2));
    }

    @Test
    void wholeArraySelectionIsNotLimitedToOneInspectorPage() {
        var members = IntStream.range(0, 16).mapToObj(id -> new MemberView(id, new BlockPos(id, 64, 0), "healthy")).toList();
        assertEquals(members, CanvasLocator.membersFor(array(members), -1));
    }

    @Test
    void staleOrWrongDimensionRegistryRowsCannotPinTheConfirmedSlot() {
        var member = new MemberView(7, POSITION, "unloaded", DEVICE, Direction.WEST, false);
        var stalePosition = new WorldDeviceMark(DEVICE.toString(), DIMENSION, POSITION.east(), Direction.SOUTH,
                0x556677, true, true);
        var wrongDimension = new WorldDeviceMark(DEVICE.toString(), "minecraft:the_nether", POSITION, Direction.SOUTH,
                0x112233, true, false);
        assertNull(CanvasLocator.markFor(member, DIMENSION, List.of(stalePosition, wrongDimension)));
    }

    @Test
    void matchingLostRegistryRowPinsTheSavedPositionWithoutEnablingInspection() {
        var member = new MemberView(7, POSITION, "lost", DEVICE, Direction.WEST, false);
        var row = new WorldDeviceMark(DEVICE.toString(), DIMENSION, POSITION, Direction.WEST, 0x112233, true, true);
        assertEquals(new WorldDeviceMark(DEVICE.toString(), DIMENSION, POSITION, Direction.WEST, 0x112233, true, false),
                CanvasLocator.markFor(member, DIMENSION, List.of(row)));
    }

    @Test
    void registryMustConfirmTheFacingAndLostStatusBeforeTheDeviceIsPinned() {
        var member = new MemberView(7, POSITION, "lost", DEVICE, Direction.WEST, true);
        var active = new WorldDeviceMark(DEVICE.toString(), DIMENSION, POSITION, Direction.WEST, 0xFFFFFF, false, false);
        var oldFace = new WorldDeviceMark(DEVICE.toString(), DIMENSION, POSITION, Direction.NORTH, 0xFFFFFF, true, false);
        assertNull(CanvasLocator.markFor(member, DIMENSION, List.of(active, oldFace)));
        assertNull(CanvasLocator.markFor(member, DIMENSION, List.of()));
    }

    @Test
    void onlyLoadedInRangeLocationsRegisterAPin() {
        var pins = new ArrayList<BlockPos>();
        for (var distance : List.of(8.0, 64.0)) {
            for (var loaded : List.of(false, true)) {
                CanvasLocator.locateOrGuide(ORIGIN, ORIGIN, POSITION, distance, loaded, () -> pins.add(POSITION));
            }
        }
        assertEquals(List.of(POSITION), pins);
    }

    @Test
    void unloadedOrOutOfRangeTargetsGetDistanceAndCompassFeedback() {
        assertNull(CanvasLocator.bearing(ORIGIN, ORIGIN, POSITION, 13, true));
        assertEquals(new CanvasLocator.Bearing("northeast", 13), CanvasLocator.bearing(ORIGIN, ORIGIN, POSITION, 12, true));
        assertEquals(new CanvasLocator.Bearing("northeast", 13), CanvasLocator.bearing(ORIGIN, ORIGIN, POSITION, 64, false));
    }

    @Test
    void localAndRemoteFeedbackSeparateCoordinatesFromBearing() {
        var lost = Component.translatable("autoui.registrar.device_lost", Component.literal("Chest"));
        var local = CanvasLocator.feedback(POSITION, lost, CanvasLocator.bearing(ORIGIN, ORIGIN, POSITION, 64, true));
        assertEquals(Component.translatable("autoui.live.located", lost, 12, 64, -5), local.actionBar());
        assertNull(local.chat());

        var remote = CanvasLocator.feedback(POSITION, lost, CanvasLocator.bearing(ORIGIN, ORIGIN, POSITION, 64, false));
        var bearing = Component.translatable("autoui.locate.bearing",
                Component.translatable("autoui.locate.direction.northeast"), 13L);
        assertEquals(bearing, remote.actionBar());
        assertEquals(Component.translatable("autoui.locate.remote", lost, bearing), remote.chat());
    }

    @Test
    void thirdPersonVisibilityUsesTheCameraButTravelDistanceUsesThePlayer() {
        var camera = new Vec3(-6.5, 64.5, 0.5);
        assertEquals(new CanvasLocator.Bearing("northeast", 13), CanvasLocator.bearing(ORIGIN, camera, POSITION, 16, true));
    }

    @Test
    void aTargetDirectlyAboveOrBelowHasAVerticalDirection() {
        assertEquals(new CanvasLocator.Bearing("up", 30),
                CanvasLocator.bearing(ORIGIN, ORIGIN, new BlockPos(0, 94, 0), 16, true));
        assertEquals(new CanvasLocator.Bearing("down", 40),
                CanvasLocator.bearing(ORIGIN, ORIGIN, new BlockPos(0, 24, 0), 16, true));
    }

    @Test
    void anUnpinnedTargetAtThePlayersPositionHasNoFalseCompassDirection() {
        assertEquals(new CanvasLocator.Bearing("here", 0),
                CanvasLocator.bearing(ORIGIN, ORIGIN, new BlockPos(0, 64, 0), 16, false));
    }

    private static NodeView array(List<MemberView> members) {
        return new NodeView(4, "Array", members.getFirst().pos(), ResourceLocation.withDefaultNamespace("barrel"),
                Direction.NORTH, Direction.NORTH, List.of(), false, ParallelDispatchMode.ROUND_ROBIN, members, List.of());
    }
}
