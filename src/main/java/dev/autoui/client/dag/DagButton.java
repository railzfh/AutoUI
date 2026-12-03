package dev.autoui.client.dag;

import dev.autoui.client.UiPainter;
import dev.autoui.client.UiTheme;
import dev.autoui.client.dag.DagLayout.Rect;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

import static dev.autoui.client.UiTheme.Color.*;
import static dev.autoui.client.dag.DagText.mediaColor;

abstract class DagButton extends Button {
    private final net.minecraft.client.gui.Font font;
    boolean crosshair, selected;
    DagCanvasTools.Symbol symbol;
    int padding = 3;
    DagLayer layerTab;

    DagButton(Rect box, Component label, Runnable press, net.minecraft.client.gui.Font font) {
        super(box.x(), box.y(), box.width(), box.height(), label, button -> press.run(), DEFAULT_NARRATION);
        this.font = font;
    }

    abstract int c(UiTheme.Color role);
    abstract boolean chosen();

    @Override protected void renderWidget(GuiGraphics g, int mouseX, int mouseY, float delta) {
        var p = new UiPainter(g, font);
        int w = getWidth(), h = getHeight(), x = getX(), y = getY();
        boolean chosen = chosen();
        var tone = layerTab == null || layerTab == DagLayer.ALL ? ACCENT : mediaColor(layerTab.type());
        int color = c(chosen ? tone : active ? TEXT : MUTED);
        p.frame(x, y, w, h, 4, c(chosen ? tone : active && isHoveredOrFocused() ? NUMBER : LINE),
                c(chosen || active && isHoveredOrFocused() ? HOVER : active ? SURFACE : PANEL));
        if (symbol != null) {
            DagCanvasIcons.draw(p, symbol, x + w / 2, y + h / 2, color);
        } else if (crosshair) {
            int center = x + w / 2, mid = y + h / 2;
            p.frame(center - 4, mid - 4, 9, 9, 2, color, c(SURFACE));
            p.rect(center - 6, mid, 4, 1, color);
            p.rect(center + 3, mid, 4, 1, color);
            p.rect(center, mid - 6, 1, 4, color);
            p.rect(center, mid + 3, 1, 4, color);
        } else {
            var text = getMessage();
            int inset = Math.max(padding, (w - p.width(text, true)) / 2);
            p.textLine(text, x + inset, y + (h - font.lineHeight) / 2 + 1, w - inset - padding, color, true);
        }
    }
}
