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

import java.util.ArrayList;
import java.util.List;

final class UiPainter {
    private static final Style BODY = Style.EMPTY.withFont(ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "ui"));
    private static final Style EMPHASIS = Style.EMPTY.withFont(ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "ui_bold"));
    private final GuiGraphics graphics;
    private final Font font;

    UiPainter(GuiGraphics graphics, Font font) {
        this.graphics = graphics;
        this.font = font;
    }

    void rect(int x, int y, int width, int height, int color) {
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

    void frame(int x, int y, int width, int height, int radius, int border, int background) {
        round(x, y, width, height, radius, border);
        round(x + 1, y + 1, width - 2, height - 2, radius - 1, background);
    }

    void text(Component value, int x, int y, int color, boolean bold) {
        graphics.drawString(font, value.copy().withStyle(bold ? EMPHASIS : BODY), x, y, color, false);
    }

    void textLine(Component value, int x, int y, int maxWidth, int color, boolean bold) {
        var lines = font.split(value.copy().withStyle(bold ? EMPHASIS : BODY), maxWidth);
        if (!lines.isEmpty()) graphics.drawString(font, lines.getFirst(), x, y, color, false);
    }

    int width(Component value, boolean bold) {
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

    void path(List<Point> points, double width, int color, boolean dashed) {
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

    static List<Point> curve(Point a, Point b, double scale) {
        var points = new ArrayList<Point>(49);
        double reach = Math.min(92 * scale, Math.max(20 * scale, Math.abs(a.x() - b.x()) * 0.5));
        if (b.x() > a.x() || Math.abs(a.y() - b.y()) < 48 * scale) {
            for (int i = 0; i <= 32; i++) {
                double t = i / 32.0, u = 1 - t;
                points.add(new Point(a.x() * u * u * u + 3 * (a.x() + reach) * u * u * t
                        + 3 * (b.x() - reach) * u * t * t + b.x() * t * t * t,
                        a.y() * (u * u * u + 3 * u * u * t) + b.y() * (3 * u * t * t + t * t * t)));
            }
        } else {
            double bend = 24 * scale;
            double y = b.y() + (a.y() - b.y()) * .49;
            Point[] knots = { a, new Point(a.x() + bend, a.y()), new Point(a.x() + bend, y),
                    new Point(b.x() - bend, y), new Point(b.x() - bend, b.y()), b };
            points.add(a);
            for (int i = 1; i < knots.length - 1; i++) {
                Point corner = knots[i];
                Point before = toward(corner, knots[i - 1], 10 * scale);
                Point after = toward(corner, knots[i + 1], 10 * scale);
                subdivide(points, before);
                for (int j = 1; j <= 5; j++) {
                    double t = j / 5.0, u = 1 - t;
                    points.add(new Point(u * u * before.x() + 2 * t * u * corner.x() + t * t * after.x(),
                            u * u * before.y() + 2 * t * u * corner.y() + t * t * after.y()));
                }
            }
            subdivide(points, b);
        }
        return points;
    }

    private static Point toward(Point a, Point b, double distance) {
        double length = Math.hypot(b.x() - a.x(), b.y() - a.y());
        double t = length == 0 ? 0 : Math.min(.49, distance / length);
        return new Point(a.x() + (b.x() - a.x()) * t, a.y() + (b.y() - a.y()) * t);
    }

    private static void subdivide(List<Point> points, Point end) {
        var start = points.getLast();
        int count = Math.max(1, (int) Math.ceil(Math.hypot(end.x() - start.x(), end.y() - start.y()) / 4));
        for (int i = 1; i <= count; i++) {
            double t = i / (double) count;
            points.add(new Point(start.x() + (end.x() - start.x()) * t, start.y() + (end.y() - start.y()) * t));
        }
    }
}
