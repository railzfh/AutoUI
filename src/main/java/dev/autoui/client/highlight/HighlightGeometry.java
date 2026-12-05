package dev.autoui.client.highlight;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;

final class HighlightGeometry {
    private static final long PULSE_PERIOD_MS = 1_400;
    private static final int LOST_RGB = 0xFF4040;
    private static final float DOT_PLANE = 0.516f;
    private static final int DOT_SEGMENTS = 24;
    private static final Direction[] FACES = Direction.values();
    private static final float[] CIRCLE_X = new float[DOT_SEGMENTS];
    private static final float[] CIRCLE_Y = new float[DOT_SEGMENTS];

    static {
        for (int i = 0; i < DOT_SEGMENTS; i++) {
            double angle = i * (2 * Math.PI / DOT_SEGMENTS);
            CIRCLE_X[i] = (float) Math.cos(angle);
            CIRCLE_Y[i] = (float) Math.sin(angle);
        }
    }

    private HighlightGeometry() {}

    @FunctionalInterface
    interface VertexSink {
        void vertex(float x, float y, float z, int argb);
    }

    static void device(VertexSink output, DeviceHighlights.Display display, Vec3 camera, long now) {
        var mark = display.mark();
        var center = Vec3.atCenterOf(mark.pos()).subtract(camera);
        boolean overlay = display.mode() != DeviceHighlights.Mode.DOT;
        if (overlay) {
            boolean pinned = display.mode() == DeviceHighlights.Mode.PIN;
            box(output, center, mark.lost() ? LOST_RGB : mark.rgb(), !mark.lost(), pinned,
                    pinned ? pulse(now - display.pinnedAt()) : 0);
        }
        var front = mark.front();
        if (!mark.lost() && front.getAxis().isHorizontal() && (overlay || facesCamera(center, front, DOT_PLANE))) {
            var plane = Plane.at(center, front, DOT_PLANE);
            disk(output, plane, 0.22f, dotRim(mark.rgb()));
            disk(output, plane, 0.171f, argb(mark.rgb(), 0xFF));
        }
    }

    static void legacy(VertexSink output, HighlightTarget target, Vec3 camera, long now) {
        var center = new Vec3(target.x() + 0.5 - camera.x, target.y() + 0.5 - camera.y, target.z() + 0.5 - camera.z);
        boolean pinned = target.expiresAtMs() > 0;
        box(output, center, target.rgb(), false, pinned, pinned ? pulse(now) : 0);
    }

    static void controller(VertexSink output, BlockPos pos, Vec3 camera) {
        box(output, Vec3.atCenterOf(pos).subtract(camera), 0xFFC057, false, false, 0);
    }

    static void controlRange(VertexSink output, BlockPos pos, Vec3 camera, int radius) {
        var center = Vec3.atCenterOf(pos).subtract(camera);
        float outer = radius + 0.5f;
        float inner = outer - 0.065f;
        int edge = 0xBD59E3D0;
        int grid = 0x2859E3D0;
        for (var face : FACES) {
            var plane = Plane.at(center, face, outer);
            plane.rect(output, -outer, -outer, outer, -inner, edge);
            plane.rect(output, -outer, inner, outer, outer, edge);
            plane.rect(output, -outer, -inner, -inner, inner, edge);
            plane.rect(output, inner, -inner, outer, inner, edge);
            for (float line = -outer + 4; line < outer; line += 4) {
                plane.rect(output, line - 0.02f, -inner, line + 0.02f, inner, grid);
                plane.rect(output, -inner, line - 0.02f, inner, line + 0.02f, grid);
            }
        }
    }

    private static void box(VertexSink output, Vec3 center, int rgb, boolean fill, boolean pinned, double pulse) {
        float edge = pinned ? (float) (0.519 + 0.108 * pulse) : 0.537f;
        float width = (float) Math.min(0.14, 0.031 + center.length() * 0.002 + 0.022 * pulse);
        float inner = edge - width;
        int frameColor = argb(rgb, pinned ? 132 + (int) (121 * pulse) : 228);
        int faceColor = argb(rgb, pinned ? 24 + (int) (29 * pulse) : 35);
        boolean inside = Math.abs(center.x) <= edge && Math.abs(center.y) <= edge && Math.abs(center.z) <= edge;
        for (int pass = 0; pass < 2; pass++) {
            boolean near = pass == 1;
            int color = near ? frameColor : argb(rgb, (frameColor >>> 24) / 2 + 2);
            for (var face : FACES) {
                if ((inside || facesCamera(center, face, edge)) != near) continue;
                var plane = Plane.at(center, face, edge);
                // Back edges establish the volume through walls; only near faces contribute fill.
                if (near && fill) plane.rect(output, -inner, -inner, inner, inner, faceColor);
                plane.rect(output, -edge, -edge, edge, -inner, color);
                plane.rect(output, -edge, inner, edge, edge, color);
                plane.rect(output, -edge, -inner, -inner, inner, color);
                plane.rect(output, inner, -inner, edge, inner, color);
            }
        }
    }

    private static boolean facesCamera(Vec3 center, Direction face, float offset) {
        return -(center.x * face.getStepX() + center.y * face.getStepY() + center.z * face.getStepZ()) > offset;
    }

    private static double pulse(long elapsed) {
        double phase = Math.floorMod(elapsed, PULSE_PERIOD_MS) * (2 * Math.PI / PULSE_PERIOD_MS);
        return 0.5 + 0.5 * Math.cos(phase);
    }

    private static int argb(int rgb, int alpha) {
        return (alpha << 24) | (rgb & 0xFFFFFF);
    }

    private static int dotRim(int rgb) {
        int brightness = 54 * (rgb >> 16 & 0xFF) + 183 * (rgb >> 8 & 0xFF) + 19 * (rgb & 0xFF);
        return brightness < 115 * 256 ? 0xF0F0F4F9 : 0xF01A1D24;
    }

    private static void disk(VertexSink output, Plane plane, float radius, int color) {
        for (int i = 0; i < DOT_SEGMENTS; i++) {
            int next = (i + 1) % DOT_SEGMENTS;
            plane.vertex(output, 0, 0, color);
            plane.vertex(output, radius * CIRCLE_X[i], radius * CIRCLE_Y[i], color);
            plane.vertex(output, radius * CIRCLE_X[next], radius * CIRCLE_Y[next], color);
        }
    }

    private record Plane(float x, float y, float z, Direction.Axis axis) {
        static Plane at(Vec3 center, Direction face, float offset) {
            return new Plane((float) (center.x + face.getStepX() * offset),
                    (float) (center.y + face.getStepY() * offset), (float) (center.z + face.getStepZ() * offset),
                    face.getAxis());
        }

        void vertex(VertexSink output, float u, float v, int color) {
            switch (axis) {
                case X -> output.vertex(x, y + v, z + u, color);
                case Y -> output.vertex(x + u, y, z + v, color);
                case Z -> output.vertex(x + u, y + v, z, color);
            }
        }

        void rect(VertexSink output, float minU, float minV, float maxU, float maxV, int color) {
            vertex(output, minU, minV, color);
            vertex(output, maxU, minV, color);
            vertex(output, maxU, maxV, color);
            vertex(output, minU, minV, color);
            vertex(output, maxU, maxV, color);
            vertex(output, minU, maxV, color);
        }
    }
}
