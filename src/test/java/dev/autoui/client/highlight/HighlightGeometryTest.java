package dev.autoui.client.highlight;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;

import static dev.autoui.client.highlight.DeviceHighlights.Mode.DOT;
import static dev.autoui.client.highlight.DeviceHighlights.Mode.INSPECTION;
import static dev.autoui.client.highlight.DeviceHighlights.Mode.PIN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HighlightGeometryTest {
    private static final BlockPos POS = new BlockPos(8, 64, 5);
    private static final Vec3 CENTER = Vec3.atCenterOf(POS);
    private static final Vec3 NORTH_CAMERA = CENTER.add(0, 0, -3);
    private static final int OWNER_RGB = 0x27AF9A;

    @ParameterizedTest
    @EnumSource(value = Direction.class, names = {"NORTH", "SOUTH", "WEST", "EAST"})
    void dotIsACircleCenteredOnTheActualHorizontalFront(Direction front) {
        var camera = CENTER.add(front.getStepX() * 3, 0, front.getStepZ() * 3);
        var vertices = geometry(mark(front, OWNER_RGB, false), DOT, camera, 1_000);
        assertFalse(vertices.isEmpty());
        assertTrue(vertices.stream().allMatch(vertex -> {
            var relative = new Vec3(vertex.x(), vertex.y(), vertex.z()).add(camera).subtract(CENTER);
            double towardsFront = relative.x * front.getStepX() + relative.z * front.getStepZ();
            return towardsFront > 0.5 && towardsFront < 0.54
                    && relative.subtract(front.getStepX() * towardsFront, 0, front.getStepZ() * towardsFront)
                            .length() < 0.26;
        }));
        assertTrue(vertices.stream().anyMatch(vertex -> Math.abs(vertex.y()) > 0.15));
        assertTrue(vertices.stream().anyMatch(vertex -> vertex.argb() == 0xFF27AF9A));
    }

    @Test
    void handOnlyDotDoesNotAppearOnTheBackOfAnActiveDevice() {
        var northFront = mark(Direction.NORTH, 0xFFFFFF, false);
        assertTrue(geometry(northFront, DOT, CENTER.add(0, 0, 3), 1_000).isEmpty());
        assertTrue(geometry(northFront, PIN, CENTER.add(0, 0, 3), 1_000).stream()
                .anyMatch(vertex -> vertex.argb() == 0xFFFFFFFF && vertex.z() < -3.5));
    }

    @Test
    void darkOwnerColorRetainsItsExactCenterWithAContrastingLightRim() {
        var vertices = geometry(mark(Direction.NORTH, 0x17212C, false), DOT, NORTH_CAMERA, 1_000);
        assertTrue(vertices.stream().anyMatch(vertex -> vertex.argb() == 0xFF17212C));
        assertTrue(vertices.stream().anyMatch(vertex -> (vertex.argb() & 0xFFFFFF) >= 0xE0E0E0
                && Math.abs(vertex.y()) >= 0.20));
    }

    @Test
    void lostStatusEmitsOnlyAnOutlineEvenWhenPinnedOrInspected() {
        var lost = mark(Direction.NORTH, 0xFFFFFF, true);
        for (var mode : List.of(INSPECTION, PIN)) {
            var vertices = geometry(lost, mode, NORTH_CAMERA, 1_000);
            assertFalse(vertices.isEmpty());
            assertTrue(vertices.stream().allMatch(vertex -> isRedFrame(vertex.argb())));
            assertTrue(vertices.stream().allMatch(vertex -> Math.abs(vertex.x()) > 0.35 || Math.abs(vertex.y()) > 0.35),
                    "the frame must not fill or dot its center");
        }
    }

    @Test
    void frameIncludesTheFarCornerWhenViewedDiagonallyThroughAWall() {
        var camera = CENTER.add(3, 3, 3);
        var vertices = geometry(mark(Direction.NORTH, OWNER_RGB, true), INSPECTION, camera, 1_000);
        assertTrue(vertices.stream().anyMatch(v -> v.x() < -3.52 && v.y() < -3.52 && v.z() < -3.52),
                "all three back edges meet at the far corner");
    }

    @Test
    void inspectionHasAStableTranslucentFaceAndPinBreathes() {
        var global = mark(Direction.NORTH, 0xFFFFFF, false);
        var steady = geometry(global, INSPECTION, NORTH_CAMERA, 1_000);
        assertFalse(steady.isEmpty());
        assertEquals(steady, geometry(global, INSPECTION, NORTH_CAMERA, 1_700));
        assertTrue(steady.stream().anyMatch(vertex -> (vertex.argb() & 0xFFFFFF) == 0xFFFFFF
                && (vertex.argb() >>> 24) > 0 && (vertex.argb() >>> 24) < 64));

        var peak = geometry(global, PIN, NORTH_CAMERA, 1_000);
        var trough = geometry(global, PIN, NORTH_CAMERA, 1_700);
        assertNotEquals(peak, trough);
        assertTrue(peak.stream().anyMatch(vertex -> Math.abs(vertex.x()) > 0.60));
        assertTrue(trough.stream().allMatch(vertex -> Math.abs(vertex.x()) < 0.56));
    }

    private static boolean isRedFrame(int argb) {
        int rgb = argb & 0xFFFFFF;
        return (rgb >>> 16) >= 0xD0 && (rgb >> 8 & 0xFF) <= 0x60 && (rgb & 0xFF) <= 0x60
                && (argb >>> 24) > 100;
    }

    private static List<Vertex> geometry(WorldDeviceMark mark, DeviceHighlights.Mode mode, Vec3 camera, long now) {
        var vertices = new ArrayList<Vertex>();
        HighlightGeometry.device((x, y, z, argb) -> vertices.add(new Vertex(x, y, z, argb)),
                new DeviceHighlights.Display(mark, mode, 1_000), camera, now);
        return vertices;
    }

    private static WorldDeviceMark mark(Direction front, int rgb, boolean lost) {
        return new WorldDeviceMark("device", "minecraft:overworld", POS, front, rgb, lost, false);
    }

    private record Vertex(float x, float y, float z, int argb) {}
}
