package dev.autoui.client;

import dev.autoui.logistics.LiveLineNetwork.LineOverview;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

import static dev.autoui.client.UiTheme.Color.*;

final class LineOverviewOverlay {
    private static final int WIDTH = 284, HEADING = 23, ROW = 36;
    private boolean open;
    private int offset;

    boolean isOpen() { return open; }
    void open() { open = true; offset = 0; }
    void close() { open = false; }

    boolean click(int anchor, int y, int screenWidth, int screenHeight,
                  double mouseX, double mouseY, int button, List<LineOverview> lines, Consumer<String> select) {
        if (!open) return false;
        var panel = layout(anchor, y, screenWidth, screenHeight, lines.size());
        if (!inside(mouseX, mouseY, panel.x(), y, panel.width(), panel.height())) close();
        else if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            int row = panel.rowAt(mouseX, mouseY);
            if (row >= 0) {
                select.accept(lines.get(row).id());
                close();
            }
        }
        return true;
    }

    boolean scroll(int y, int screenHeight, double amount, int lineCount) {
        if (!open) return false;
        offset = Math.clamp(offset - (int) Math.signum(amount), 0, Math.max(0, lineCount - visibleRows(y, screenHeight)));
        return true;
    }

    Layout layout(int anchor, int y, int screenWidth, int screenHeight, int lineCount) {
        int width = Math.min(WIDTH, screenWidth - 16);
        int x = Math.clamp(anchor, 8, screenWidth - width - 8);
        int rows = Math.min(lineCount, visibleRows(y, screenHeight));
        return new Layout(x, y, width, rows, Math.min(offset, lineCount - rows));
    }

    private static int visibleRows(int y, int screenHeight) {
        return Math.max(0, (screenHeight - y - HEADING - 11) / ROW);
    }

    record Layout(int x, int y, int width, int rows, int first) {
        int height() { return HEADING + rows * ROW + 5; }
        int rowY(int row) { return y + HEADING + row * ROW; }
        int rowAt(double px, double py) {
            for (int i = 0; i < rows; i++) {
                if (inside(px, py, x + 4, rowY(i), width - 8, ROW - 2)) return first + i;
            }
            return -1;
        }
    }

    void draw(GuiGraphics g, UiPainter p, UiTheme theme, int anchor, int y, int screenWidth, int screenHeight,
              double mouseX, double mouseY,
              String activeId, List<LineOverview> lines) {
        var panel = layout(anchor, y, screenWidth, screenHeight, lines.size());
        int x = panel.x(), width = panel.width(), height = panel.height();
        int hovered = panel.rowAt(mouseX, mouseY);
        g.pose().pushPose();
        g.pose().translate(0, 0, 200);
        try {
            p.frame(x, y, width, height, 7, theme.get(LINE), theme.get(PANEL),
                    3, 4, theme.get(BACKGROUND) & 0xffffff | 190 << 24);
            p.textLine(Component.translatable("autoui.live.overview.title"), x + 12, y + 7, width - 24, theme.get(MUTED), true);
            for (int i = 0; i < panel.rows(); i++) {
                var line = lines.get(panel.first() + i);
                int rowY = panel.rowY(i);
                boolean active = line.id().equals(activeId);
                boolean hover = panel.first() + i == hovered;
                p.frame(x + 4, rowY, width - 8, ROW - 2, 4, theme.get(active ? ACCENT : LINE), theme.get(hover ? HOVER : SURFACE));
                p.dot(x + 15, rowY + 10, 3, theme.get(line.running() ? ACCENT : MUTED));
                var rate = Component.translatable("autoui.live.overview.rate", String.format(Locale.ROOT, "%.1f", line.outputPerMin()));
                int rateX = x + width - 13 - p.width(rate, false);
                int alertX = rateX - 13;
                if (line.hasFault()) p.text(Component.literal("!"), alertX, rowY + 6, theme.get(ALERT), true);
                p.textLine(Component.literal(line.name()), x + 26, rowY + 6, alertX - x - 32, theme.get(TEXT), true);
                p.text(rate, rateX, rowY + 6, theme.get(line.running() ? TEXT : MUTED), false);
                p.textLine(LineTimingText.summary(line.timing()), x + 26, rowY + 19, width - 39,
                        theme.get(line.timing().sampled() ? TEXT : MUTED), false);
            }
            if (panel.rows() > 0 && panel.rows() < lines.size()) {
                int track = panel.rows() * ROW - 2;
                int thumb = Math.max(6, track * panel.rows() / lines.size());
                int scroll = (track - thumb) * panel.first() / (lines.size() - panel.rows());
                p.rect(x + width - 3, panel.rowY(0) + scroll, 1, thumb, theme.get(MUTED));
            }
        } finally {
            g.pose().popPose();
        }
    }

    private static boolean inside(double x, double y, int left, int top, int width, int height) {
        return x >= left && y >= top && x < left + width && y < top + height;
    }
}
