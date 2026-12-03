package dev.autoui.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.autoui.canvas.Viewport.Point;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderType;
import org.joml.Matrix4f;

import java.util.List;

final class RibbonPainter implements SmoothRibbon.QuadSink {
    private final GuiGraphics graphics;
    private final Matrix4f pose;
    private final int color;
    private final boolean mirrored;
    private VertexConsumer vertices;

    private RibbonPainter(GuiGraphics graphics, Matrix4f pose, int color) {
        this.graphics = graphics;
        this.pose = pose;
        this.color = color;
        this.mirrored = determinant(pose) < 0;
    }

    static void path(GuiGraphics graphics, List<Point> points, double width, int color, boolean dashed) {
        if (color >>> 24 == 0 || points.size() < 2) return;
        var pose = graphics.pose().last().pose();
        double pixel = localPixel(pose, Minecraft.getInstance().getWindow().getGuiScale());
        SmoothRibbon.tessellate(points, width, pixel, dashed, new RibbonPainter(graphics, pose, color));
    }

    static double localPixel(Matrix4f pose, double guiScale) {
        // The DAG translates and the demo uniformly scales the GUI pose.
        return 1 / (guiScale * Math.sqrt(Math.abs(determinant(pose))));
    }

    private static double determinant(Matrix4f pose) {
        return (double) pose.m00() * pose.m11() - (double) pose.m10() * pose.m01();
    }

    static int coverageColor(int color, double coverage) {
        int alpha = (int) Math.round((color >>> 24) * coverage);
        return (color & 0x00ffffff) | (alpha << 24);
    }

    @Override
    public void quad(SmoothRibbon.Vertex a, SmoothRibbon.Vertex b, SmoothRibbon.Vertex c, SmoothRibbon.Vertex d) {
        // Use the caller's batch and scissor; don't flush or change render state here.
        if (vertices == null) vertices = graphics.bufferSource().getBuffer(RenderType.gui());
        vertex(a);
        vertex(mirrored ? d : b);
        vertex(c);
        vertex(mirrored ? b : d);
    }

    private void vertex(SmoothRibbon.Vertex vertex) {
        vertices.addVertex(pose, (float) vertex.x(), (float) vertex.y(), 0)
                .setColor(coverageColor(color, vertex.coverage()));
    }
}
