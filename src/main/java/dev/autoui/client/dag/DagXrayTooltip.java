package dev.autoui.client.dag;

import dev.autoui.client.UiPainter;
import dev.autoui.client.UiTheme;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;

import static dev.autoui.client.UiTheme.Color.*;

/** Cursor-anchored SDF card using the same theme as the canvas. */
final class DagXrayTooltip {
    private DagXrayTooltip() {}

    static void draw(GuiGraphics g, UiPainter p, Font font, UiTheme theme, Component text, int mx, int my,
                     int screenWidth, int screenHeight) {
        int pad = 5, margin = 3, lineHeight = font.lineHeight + 1;
        var lines = font.split(text, Math.clamp(screenWidth - 2 * (pad + margin), 1, 218));
        int count = Math.min(lines.size(), Math.max(1, (screenHeight - 2 * (pad + margin)) / lineHeight));
        int width = 2 * pad + lines.stream().limit(count).mapToInt(font::width).max().orElse(1);
        int height = 2 * pad + count * lineHeight;
        int x = Math.clamp(mx + width + 9 > screenWidth ? mx - width - 7 : mx + 8,
                margin, Math.max(margin, screenWidth - width - margin));
        int y = Math.clamp(my - height - 5 >= margin ? my - height - 5 : my + 9,
                margin, Math.max(margin, screenHeight - height - margin));
        g.pose().pushPose();
        try {
            g.pose().translate(0, 0, 400);
            p.frame(x, y, width, height, 4, theme.get(ACCENT), theme.get(PANEL));
            for (int i = 0; i < count; i++) {
                g.drawString(font, lines.get(i), x + pad, y + pad + i * lineHeight,
                        theme.get(i == 0 ? ACCENT : TEXT), false);
            }
        } finally {
            g.pose().popPose();
        }
    }
}
