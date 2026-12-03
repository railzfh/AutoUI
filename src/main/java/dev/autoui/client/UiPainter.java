package dev.autoui.client;

import dev.autoui.AutoUi;
import dev.autoui.canvas.Viewport.Point;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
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
        if (!UiShaders.round(graphics, x, y, width, height, radius, color)) {
            UiShapes.rasterRound(this::rect, x, y, width, height, radius, color);
        }
    }

    public void frame(int x, int y, int width, int height, int radius, int border, int background) {
        frame(x, y, width, height, radius, border, background, 0, 0, 0);
    }

    void frame(int x, int y, int width, int height, int radius, int border, int background,
               int fallbackOffsetX, int fallbackOffsetY, int fallbackShadow) {
        if (width <= 0 || height <= 0) return;
        if (!UiShaders.frame(graphics, x, y, width, height, radius, border, background)) {
            if ((fallbackShadow >>> 24) != 0) {
                UiShapes.rasterRound(this::rect, x + fallbackOffsetX, y + fallbackOffsetY,
                        width, height, radius, fallbackShadow);
            }
            UiShapes.rasterRound(this::rect, x, y, width, height, radius, border);
            UiShapes.rasterRound(this::rect, x + 1, y + 1, width - 2, height - 2, Math.max(0, radius) - 1, background);
        }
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
        return width(font, value, bold);
    }

    static int width(Font font, Component value, boolean bold) {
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
        if (radius < 0) return;
        if (!UiShaders.dot(graphics, x, y, radius, color)) {
            UiShapes.rasterRound(this::rect, x - radius, y - radius, 2 * radius + 1, 2 * radius + 1, radius, color);
        }
    }

    public void pulse(Point position, int glow, int core) {
        if (UiShaders.pulse(graphics, position.x(), position.y(), glow, core)) return;
        var poses = graphics.pose();
        poses.pushPose();
        try {
            poses.translate(position.x(), position.y(), 0);
            UiShapes.rasterRound(this::rect, -4, -4, 9, 9, 4, glow);
            UiShapes.rasterRound(this::rect, -2, -2, 5, 5, 2, core);
        } finally {
            poses.popPose();
        }
    }

    public void path(List<Point> points, double width, int color, boolean dashed) {
        RibbonPainter.path(graphics, points, width, color, dashed);
    }
}
