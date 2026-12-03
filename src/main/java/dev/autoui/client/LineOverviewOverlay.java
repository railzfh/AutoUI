package dev.autoui.client;

import dev.autoui.logistics.LiveLineNetwork.LineOverview;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

import java.util.List;
import java.util.Locale;

import static dev.autoui.client.UiTheme.Color.*;

final class LineOverviewOverlay {
    static final int CAPSULE_X = 34, CAPSULE_WIDTH = 43;
    private static final int WIDTH = 284, HEADING = 23, ROW = 36;
    private final int y;
    private boolean open;

    LineOverviewOverlay(int header) { y = header + 32; }

    boolean isOpen() { return open; }
    void open() { open = true; }
    void close() { open = false; }

    boolean click(int left, double mouseX, double mouseY, int button, List<LineOverview> lines) {
        if (!open) return false;
        int x = left + CAPSULE_X;
        if (!inside(mouseX, mouseY, x, y, WIDTH, height(lines.size()))) close();
        else if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            for (int i = 0; i < lines.size(); i++) {
                if (overRow(x, i, mouseX, mouseY)) {
                    AutoUiClient.selectLine(lines.get(i).id());
                    close();
                    break;
                }
            }
        }
        return true;
    }

    void draw(GuiGraphics g, UiPainter p, UiTheme theme, int left, double mouseX, double mouseY,
              String activeId, List<LineOverview> lines) {
        int x = left + CAPSULE_X;
        int height = height(lines.size());
        g.pose().pushPose();
        g.pose().translate(0, 0, 200);
        try {
            p.round(x + 3, y + 4, WIDTH, height, 7, theme.get(BACKGROUND) & 0xffffff | 190 << 24);
            p.frame(x, y, WIDTH, height, 7, theme.get(LINE), theme.get(PANEL));
            p.textLine(Component.translatable("autoui.live.overview.title"), x + 12, y + 7, WIDTH - 24, theme.get(MUTED), true);
            for (int i = 0; i < lines.size(); i++) {
                var line = lines.get(i);
                int rowY = rowY(i);
                boolean active = line.id().equals(activeId);
                boolean hover = overRow(x, i, mouseX, mouseY);
                p.frame(x + 4, rowY, WIDTH - 8, ROW - 2, 4, theme.get(active ? ACCENT : LINE), theme.get(hover ? HOVER : SURFACE));
                p.dot(x + 15, rowY + 10, 3, theme.get(line.running() ? ACCENT : MUTED));
                var rate = Component.translatable("autoui.live.overview.rate", String.format(Locale.ROOT, "%.1f", line.outputPerMin()));
                int rateX = x + WIDTH - 13 - p.width(rate, false);
                int alertX = rateX - 13;
                if (line.hasFault()) p.text(Component.literal("!"), alertX, rowY + 6, theme.get(ALERT), true);
                p.textLine(Component.literal(line.name()), x + 26, rowY + 6, alertX - x - 32, theme.get(TEXT), true);
                p.text(rate, rateX, rowY + 6, theme.get(line.running() ? TEXT : MUTED), false);
                p.textLine(LineTimingText.summary(line.timing()), x + 26, rowY + 19, WIDTH - 39,
                        theme.get(line.timing().sampled() ? TEXT : MUTED), false);
            }
        } finally {
            g.pose().popPose();
        }
    }

    private int rowY(int row) { return y + HEADING + row * ROW; }
    private int height(int rows) { return HEADING + rows * ROW + 5; }
    private boolean overRow(int x, int row, double mouseX, double mouseY) {
        return inside(mouseX, mouseY, x + 4, rowY(row), WIDTH - 8, ROW - 2);
    }

    private static boolean inside(double x, double y, int left, int top, int width, int height) {
        return x >= left && y >= top && x < left + width && y < top + height;
    }
}
