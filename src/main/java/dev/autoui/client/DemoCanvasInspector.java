package dev.autoui.client;

import dev.autoui.canvas.CanvasModel.Kind;
import dev.autoui.canvas.CanvasModel.Node;
import dev.autoui.canvas.CanvasModel.Status;
import net.minecraft.network.chat.Component;

import static dev.autoui.client.DemoCanvasScreen.HEADER;
import static dev.autoui.client.DemoCanvasScreen.alpha;
import static dev.autoui.client.DemoCanvasScreen.group;
import static dev.autoui.client.DemoCanvasScreen.id;
import static dev.autoui.client.DemoCanvasScreen.inside;
import static dev.autoui.client.DemoCanvasScreen.tr;
import static dev.autoui.client.UiTheme.Color.*;

final class DemoCanvasInspector {
    private final DemoCanvasScreen screen;

    record Panel(int edge, int screenWidth, int bottom) {
        int x() { return edge + 14; }
        int width() { return screenWidth - edge - 28; }
    }

    DemoCanvasInspector(DemoCanvasScreen screen) { this.screen = screen; }

    void draw(UiPainter p, Panel panel, Node node, double mx, double my) {
        int x = panel.x(), width = panel.width();
        p.rect(panel.edge(), HEADER, panel.screenWidth() - panel.edge(), panel.bottom() - HEADER, c(PANEL));
        p.rect(panel.edge(), HEADER, 1, panel.bottom() - HEADER, c(LINE));
        p.text(tr("inspector.title"), x, HEADER + 15, c(TEXT), true);
        if (node == null) {
            p.paragraph(tr("inspector.empty"), x, HEADER + 41, width, c(MUTED));
            return;
        }
        drawDemo(p, panel, node);
        screen.button(p, x, panel.bottom() - 31, width, 22, tr("inspector.remove"), c(MUTED), mx, my);
    }

    boolean click(Panel panel, Node node, double x, double y) {
        if (node == null || !inside(x, y, panel.x(), panel.bottom() - 31, panel.width(), 22)) return false;
        screen.deleteSelection();
        return true;
    }

    private void drawDemo(UiPainter p, Panel panel, Node node) {
        int x = panel.x(), width = panel.width();
        int state = screen.nodeColor(node), accent = screen.kindColor(node.kind()), cardY = HEADER + 36;
        p.frame(x, cardY, width, 70, 7, c(LINE), c(SURFACE));
        p.round(x + 10, cardY + 12, 28, 28, 6, alpha(accent, 40));
        screen.icon(p, node.kind(), x + 16, cardY + 18, accent);
        p.textLine(screen.nodeName(node), x + 46, cardY + 16, width - 54, c(TEXT), true);
        p.text(tr("group." + group(node.kind())), x + 46, cardY + 33, c(MUTED), false);
        p.dot(x + 15, cardY + 54, 3, state);
        p.text(tr("state." + id(node.status())), x + 24, cardY + 49, state, true);

        int y = cardY + 86;
        p.text(tr("inspector.readings"), x, y, c(MUTED), true);
        if (node.sample() && node.kind() != Kind.RULE) {
            p.text(tr("metric." + id(node.kind())), x, y + 19, c(TEXT), false);
            var value = Component.literal(node.level() + "%");
            p.text(value, x + width - p.width(value, true), y + 19, state, true);
            p.round(x, y + 37, width, 5, 2, c(TRACK));
            p.round(x, y + 37, node.level() * width / 100, 5, 2, state);
        } else p.text(tr(node.sample() ? "demo.rule.reading" : "inspector.no_data"), x, y + 19, c(TEXT), false);

        int diagnostic = y + 53;
        p.frame(x, diagnostic, width, 72, 7, node.status() == Status.BLOCKED ? state : c(LINE), c(CANVAS));
        p.text(tr("inspector.diagnostic"), x + 10, diagnostic + 10, state, true);
        p.paragraph(tr(node.sample() ? "demo." + id(node.kind()) + ".detail" : "inspector.unbound"),
                x + 10, diagnostic + 29, width - 20, c(MUTED));
        y = diagnostic + 88;
        p.text(tr("inspector.ports"), x, y, c(MUTED), true);
        for (var port : node.kind().ports()) {
            y += 19;
            if (y > panel.bottom() - 36) break;
            p.rect(x, y + 14, width, 1, c(LINE));
            p.dot(x + 3, y + 4, 2, screen.typeColor(port.type()));
            p.text(tr("port." + port.id()), x + 13, y, c(TEXT), false);
            var direction = tr(port.output() ? "inspector.output" : "inspector.input");
            p.text(direction, x + width - p.width(direction, false), y, c(MUTED), false);
        }
    }

    private int c(UiTheme.Color color) { return screen.c(color); }
}
