package dev.autoui.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.autoui.AutoUi;
import dev.autoui.canvas.Viewport.Point;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.ResourceLocation;

import java.util.List;

public final class UiPainter {
    private static final Style BODY = Style.EMPTY.withFont(ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "ui"));
    private static final Style EMPHASIS = Style.EMPTY.withFont(ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "ui_bold"));
    private final GuiGraphics graphics;
    private final Font font;

    public UiPainter(GuiGraphics graphics, Font font) {
        this.graphics = graphics;
        this.font = font;
    }

    public void rect(int x, int y, int width, int height, int color) {
        if (width > 0 && height > 0) graphics.fill(x, y, x + width, y + height, color);
    }

    void round(int x, int y, int width, int height, int radius, int color) {
        if (width <= 0 || height <= 0) return;
        radius = Math.min(radius, Math.min(width, height) / 2);
        rect(x, y + radius, width, height - 2 * radius, color);
        for (int row = 0; row < radius; row++) {
            double edge = radius - row - 0.5;
            int inset = (int) Math.floor(radius - Math.sqrt(radius * radius - edge * edge));
            rect(x + inset, y + row, width - 2 * inset, 1, color);
            rect(x + inset, y + height - 1 - row, width - 2 * inset, 1, color);
        }
    }

    public void frame(int x, int y, int width, int height, int radius, int border, int background) {
        round(x, y, width, height, radius, border);
        round(x + 1, y + 1, width - 2, height - 2, radius - 1, background);
    }

    void text(Component value, int x, int y, int color, boolean bold) {
        graphics.drawString(font, value.copy().withStyle(bold ? EMPHASIS : BODY), x, y, color, false);
    }

    public void textLine(Component value, int x, int y, int maxWidth, int color, boolean bold) {
        if (maxWidth <= 0) return;
        var style = bold ? EMPHASIS : BODY;
        var styled = value.copy().withStyle(style);
        if (font.width(styled) <= maxWidth) {
            graphics.drawString(font, styled, x, y, color, false);
            return;
        }
        var ellipsis = Component.literal("...").withStyle(style);
        int room = Math.max(0, maxWidth - font.width(ellipsis));
        var clipped = net.minecraft.network.chat.FormattedText.composite(font.substrByWidth(styled, room), ellipsis);
        graphics.drawString(font, net.minecraft.locale.Language.getInstance().getVisualOrder(clipped), x, y, color, false);
    }

    public int width(Component value, boolean bold) {
        return font.width(value.copy().withStyle(bold ? EMPHASIS : BODY));
    }

    int paragraph(Component value, int x, int y, int maxWidth, int color) {
        for (var line : font.split(value.copy().withStyle(BODY), maxWidth)) {
            graphics.drawString(font, line, x, y, color, false);
            y += 15;
        }
        return y;
    }

    void dot(int x, int y, int radius, int color) {
        round(x - radius, y - radius, 2 * radius + 1, 2 * radius + 1, radius, color);
    }

    public void pulse(Point position, int glow, int core) {
        var poses = graphics.pose();
        poses.pushPose();
        poses.translate(position.x(), position.y(), 0);
        dot(0, 0, 4, glow);
        dot(0, 0, 2, core);
        poses.popPose();
    }

    public void path(List<Point> points, double width, int color, boolean dashed) {
        if (points.size() < 2) return;
        var vertices = graphics.bufferSource().getBuffer(RenderType.gui());
        double distance = 0;
        for (int i = 1; i < points.size(); i++) {
            var a = points.get(i - 1);
            var b = points.get(i);
            double length = Math.hypot(b.x() - a.x(), b.y() - a.y());
            if (!dashed || (distance + length / 2) % 12 < 7) segment(vertices, a, b, width, color);
            distance += length;
        }
    }

    private void segment(VertexConsumer vertices, Point a, Point b, double width, int color) {
        double dx = b.x() - a.x(), dy = b.y() - a.y();
        double length = Math.hypot(dx, dy);
        if (length < 0.001) return;
        var matrix = graphics.pose().last().pose();
        float x = (float) (-dy / length * width / 2), y = (float) (dx / length * width / 2);
        vertices.addVertex(matrix, (float) a.x() + x, (float) a.y() + y, 0).setColor(color);
        vertices.addVertex(matrix, (float) b.x() + x, (float) b.y() + y, 0).setColor(color);
        vertices.addVertex(matrix, (float) b.x() - x, (float) b.y() - y, 0).setColor(color);
        vertices.addVertex(matrix, (float) a.x() - x, (float) a.y() - y, 0).setColor(color);
    }

}
