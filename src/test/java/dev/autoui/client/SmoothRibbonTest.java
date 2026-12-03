package dev.autoui.client;

import dev.autoui.canvas.CanvasCable;
import dev.autoui.canvas.Viewport.Point;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SmoothRibbonTest {
    private static final double EPSILON = 1e-6;

    @Test
    void sidewaysCoverageHasOnePhysicalPixelOfFalloffAtDifferentGuiAndPoseScales() {
        var line = List.of(new Point(0, 0), new Point(30, 0));
        for (int guiScale : new int[]{1, 3, 4}) {
            for (float poseScale : new float[]{0.75f, 1f, 1.5f}) {
                var pose = new Matrix4f().translation(50, -12, 5).rotateZ(0.3f).scale(poseScale, poseScale, 1);
                double pixel = RibbonPainter.localPixel(pose, guiScale);
                double physicalScale = guiScale * poseScale;
                assertEquals(1, pixel * physicalScale, EPSILON);

                var mesh = mesh(line, 2, pixel, false);
                assertEquals(1, coverageAt(mesh, 11.37, 0), EPSILON);
                assertEquals(0.75, coverageAt(mesh, 11.37, 1 - 0.25 / physicalScale), EPSILON);
                assertEquals(0.25, coverageAt(mesh, 11.37, 1 + 0.25 / physicalScale), EPSILON);
                assertEquals(0, coverageAt(mesh, 11.37, 1 + 0.51 / physicalScale), EPSILON);
            }
        }
    }

    @Test
    void buttCapsFadeAroundTheRequestedEndpoints() {
        var mesh = mesh(List.of(new Point(0, 0), new Point(30, 0)), 2, 1, false);
        assertEquals(0, coverageAt(mesh, -0.51, 0.17), EPSILON);
        assertEquals(0.25, coverageAt(mesh, -0.25, 0.17), EPSILON);
        assertEquals(0.5, coverageAt(mesh, 0, 0.17), EPSILON);
        assertEquals(1, coverageAt(mesh, 0.6, 0.17), EPSILON);
        assertEquals(0.25, coverageAt(mesh, 30.25, 0.17), EPSILON);
    }

    @Test
    void dashesKeepTheirArcLengthPhaseThroughACornerAndInsideALongSegment() {
        var mesh = mesh(List.of(new Point(0, 0), new Point(4, 0), new Point(4, 20)), 2, 0.5, true);
        assertEquals(1, coverageAt(mesh, 3.83, 0.37), EPSILON);
        assertEquals(0.5, coverageAt(mesh, 4.13, 3), EPSILON);
        assertEquals(0.25, coverageAt(mesh, 4.13, 3.125), EPSILON);
        assertEquals(0, coverageAt(mesh, 4.13, 5), EPSILON);
        assertEquals(0.5, coverageAt(mesh, 4.13, 8), EPSILON);
        assertEquals(1, coverageAt(mesh, 4.13, 10), EPSILON);
        assertEquals(0.5, coverageAt(mesh, 4.13, 15), EPSILON);
        assertEquals(0, coverageAt(mesh, 4.13, 19.9), EPSILON);
    }

    @Test
    void rightAngleHasContinuousSingleCoverageAndVanillaGuiWinding() {
        var mesh = mesh(List.of(new Point(0, 0), new Point(20, 0), new Point(20, 20)), 4, 1, false);
        assertEquals(1, coverageAt(mesh, 19.7, 0.24), EPSILON);
        assertEquals(1, coverageAt(mesh, 20.4, -0.23), EPSILON);
        assertEquals(1, coverageAt(mesh, 20.4, 0.27), EPSILON);
        assertEquals(0.7, coverageAt(mesh, 21.8, -1.7), EPSILON);
        assertGuiWinding(mesh);
    }

    @Test
    void sharpTurnKeepsTheNoseCoveredWithoutAnUnboundedMiter() {
        var mesh = mesh(List.of(new Point(0, 0), new Point(10, 0), new Point(0, 0.4)), 3, 1, false);
        assertEquals(1, coverageAt(mesh, 10.33, 0.13), EPSILON);
        assertEquals(0, coverageAt(mesh, 12.01, 0.13), EPSILON);
        assertGuiWinding(mesh);
    }

    @Test
    void retracedKnotAndTinyAdjacentLegsStayFiniteAndFrontFacing() {
        var reversing = List.of(new Point(0, 0), new Point(10, 0), new Point(0, 0));
        assertGuiWinding(mesh(reversing, 2, 1, false));
        var shortLegs = List.of(new Point(0, 0), new Point(0.05, 0), new Point(0.05, 0.03),
                new Point(0.08, 0.03), new Point(0.08, 2));
        assertGuiWinding(mesh(shortLegs, 2, 1, false));
    }

    @Test
    void clipsConcaveQuadsWithoutLosingATriangleInADashedDemoCable() {
        var curve = CanvasCable.curve(new Point(0, 0), new Point(-40, -36), 0.75);
        assertGuiWinding(mesh(curve, 2.35, 0.5, true));
    }

    @Test
    void aCollinearRetraceDoesNotDoubleTheOpacity() {
        var retrace = List.of(new Point(0, 0), new Point(10, 0), new Point(2, 0));
        var mesh = mesh(retrace, 2, 1, false);
        assertEquals(1, coverageAt(mesh, 4.43, 0.12), EPSILON);
        assertEquals(1, coverageAt(mesh, 8.34, -0.13), EPSILON);
        assertEquals(0, coverageAt(mesh, 10.51, 0.12), EPSILON);
    }

    @Test
    void skipsDuplicateKnotsWithoutAddingCapsOrResettingDashPhase() {
        var a = new Point(0, 0);
        var b = new Point(4, 0);
        var c = new Point(4, 20);
        for (boolean dashed : new boolean[]{false, true}) {
            var clean = mesh(List.of(a, b, c), 2, 1, dashed);
            assertFalse(clean.isEmpty());
            assertEquals(clean, mesh(List.of(a, a, b, b, c, c), 2, 1, dashed));
        }
        assertTrue(mesh(List.of(a, a), 2, 1, false).isEmpty());
        assertTrue(mesh(List.of(a, b), 0, 1, false).isEmpty());
        assertTrue(mesh(List.of(a, b), 2, Double.NaN, false).isEmpty());
    }

    @Test
    void subpixelStrokeOrDashDoesNotProduceAFullCoverageDot() {
        var thin = mesh(List.of(new Point(0, 0), new Point(30, 0)), 0.4, 1, false);
        assertEquals(0.4, coverageAt(thin, 14.31, 0.11), EPSILON);
        assertEquals(0.2, coverageAt(thin, 14.31, 0.5), EPSILON);
        var clipped = mesh(List.of(new Point(0, 0), new Point(12.2, 0)), 2, 1, true);
        assertEquals(0.2, coverageAt(clipped, 12.11, 0.07), EPSILON);
    }

    @Test
    void coverageChangesAlphaOnlyIncludingAtTheTransparentEdge() {
        int color = 0x80ab12ef;
        assertEquals(color, RibbonPainter.coverageColor(color, 1));
        assertEquals(0x40ab12ef, RibbonPainter.coverageColor(color, 0.5));
        assertEquals(0x00ab12ef, RibbonPainter.coverageColor(color, 0));
    }

    private record Quad(SmoothRibbon.Vertex a, SmoothRibbon.Vertex b, SmoothRibbon.Vertex c, SmoothRibbon.Vertex d) {}

    private static List<Quad> mesh(List<Point> points, double width, double pixel, boolean dashed) {
        var quads = new ArrayList<Quad>();
        SmoothRibbon.tessellate(points, width, pixel, dashed, (a, b, c, d) -> quads.add(new Quad(a, b, c, d)));
        return quads;
    }

    private static void assertGuiWinding(List<Quad> mesh) {
        assertFalse(mesh.isEmpty());
        for (var quad : mesh) {
            double first = edge(quad.a(), quad.b(), quad.c().x(), quad.c().y());
            double second = edge(quad.c(), quad.d(), quad.a().x(), quad.a().y());
            assertTrue(first <= EPSILON && second <= EPSILON, () -> "Back-facing or invalid quad: " + quad);
        }
    }

    private static double coverageAt(List<Quad> mesh, double x, double y) {
        double coverage = 0;
        for (var quad : mesh) {
            coverage += Math.max(coverageAt(quad.a(), quad.b(), quad.c(), x, y),
                    coverageAt(quad.c(), quad.d(), quad.a(), x, y));
        }
        return coverage;
    }

    private static double coverageAt(SmoothRibbon.Vertex a, SmoothRibbon.Vertex b, SmoothRibbon.Vertex c,
                                     double x, double y) {
        double area = edge(a, b, c.x(), c.y());
        if (Math.abs(area) < EPSILON) return 0;
        double wa = edge(b, c, x, y) / area;
        double wb = edge(c, a, x, y) / area;
        double wc = 1 - wa - wb;
        return Math.min(wa, Math.min(wb, wc)) < -EPSILON ? 0
                : wa * a.coverage() + wb * b.coverage() + wc * c.coverage();
    }

    private static double edge(SmoothRibbon.Vertex a, SmoothRibbon.Vertex b, double x, double y) {
        return (b.x() - a.x()) * (y - a.y()) - (b.y() - a.y()) * (x - a.x());
    }
}
