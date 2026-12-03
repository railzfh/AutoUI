package dev.autoui.client;

import dev.autoui.canvas.CanvasCable;
import dev.autoui.canvas.CanvasCable.Bounds;
import dev.autoui.canvas.CanvasLayout;
import dev.autoui.canvas.CanvasModel;
import dev.autoui.canvas.CanvasModel.ConnectResult;
import dev.autoui.canvas.CanvasModel.Edge;
import dev.autoui.canvas.CanvasModel.Kind;
import dev.autoui.canvas.CanvasModel.Node;
import dev.autoui.canvas.CanvasModel.Port;
import dev.autoui.canvas.CanvasModel.PortRef;
import dev.autoui.canvas.CanvasModel.Type;
import dev.autoui.canvas.Viewport;
import dev.autoui.canvas.Viewport.Point;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static dev.autoui.client.UiTheme.Color.*;

final class DemoCanvasScreen extends Screen {
    static final int HEADER = 54;
    private static final int TOOLBAR = 35, FOOTER = 27;
    private static final int NODE_W = 168, NODE_H = 125, FIRST_PORT = 61, PORT_GAP = 19;
    private static final int THEME_W = 128;
    private static final List<Kind> DEMO_LIBRARY = List.of(Kind.SOURCE, Kind.MACHINE, Kind.STORAGE, Kind.WATCH, Kind.RULE);
    private final CanvasModel graph = CanvasModel.demo();
    private final Viewport view = new Viewport();
    private final Map<Edge, List<Point>> cablePaths = new HashMap<>();
    private List<UiTheme> themes = List.of();
    private UiTheme theme;
    private double scale = 1;
    private int w, h, left, right, selected = 3;
    private PortRef cableStart;
    private Node dragging;
    private Point dragOffset;
    private boolean panning;
    private int dragButton = -1;
    private Component note;
    private long noteUntil;
    private final DemoCanvasInspector inspector = new DemoCanvasInspector(this);

    DemoCanvasScreen() { super(tr("title")); }

    @Override
    protected void init() {
        int oldWidth = canvasW(), oldHeight = canvasH();
        boolean first = w == 0;
        var win = minecraft.getWindow();
        double target = Math.max(.8, Math.pow(win.getHeight() / 590.0, .76));
        scale = Math.min(Math.min(width / 850.0, height / 475.0), target / win.getGuiScale());
        w = (int) Math.ceil(width / scale);
        h = (int) Math.ceil(height / scale);
        left = Math.clamp(w / 7, 125, 151);
        right = w - Math.clamp(w / 5, 205, 247);
        themes = UiTheme.available(minecraft.getResourceManager());
        String preference = UiTheme.preferred();
        theme = themes.stream().filter(candidate -> candidate.id().equals(preference))
                .findFirst().orElse(themes.getFirst());
        if (first) fit();
        else view.pan((canvasW() - oldWidth) / 2.0, (canvasH() - oldHeight) / 2.0);
    }

    @Override
    public boolean isPauseScreen() { return false; }

    @Override
    public void removed() { cancelGesture(); }

    private void cancelGesture() {
        cableStart = null;
        dragging = null;
        dragOffset = null;
        panning = false;
        dragButton = -1;
    }

    @Override
    public void render(GuiGraphics g, int rawX, int rawY, float partialTick) {
        double mx = rawX / scale, my = rawY / scale;
        g.pose().pushPose();
        g.pose().scale((float) scale, (float) scale, 1);
        var p = new UiPainter(g, font);
        try {
            g.drawManaged(() -> {
                p.rect(0, 0, w, h, c(BACKGROUND));
                p.rect(left, top(), canvasW(), canvasH(), c(CANVAS));
                g.enableScissor((int) Math.ceil(left * scale), (int) Math.ceil(top() * scale),
                        (int) Math.floor(right * scale), (int) Math.floor(bottom() * scale));
                try {
                    drawGrid(p);
                    for (var edge : graph.edges()) drawEdge(p, edge);
                    drawCablePreview(p, mx, my);
                    for (var node : graph.nodes()) if (node.id() != selected) drawNode(g, p, node, mx, my);
                    if (graph.node(selected) != null) drawNode(g, p, graph.node(selected), mx, my);
                    drawCanvasLegend(p);
                } finally {
                    g.disableScissor();
                }
                drawHeader(g, p, mx, my);
                drawLibrary(p, mx, my);
                inspector.draw(p, inspectorPanel(), graph.node(selected), mx, my);
                drawFooter(p);
            });
        } finally {
            g.pose().popPose();
        }
    }
    private void drawHeader(GuiGraphics g, UiPainter p, double mx, double my) {
        p.rect(0, 0, w, HEADER, c(PANEL));
        p.rect(0, HEADER - 1, w, 1, c(LINE));
        p.frame(15, 12, 31, 30, 8, c(ACCENT), c(CANVAS));
        icon(p, Kind.MACHINE, 23, 19, c(ACCENT));
        heading(g, p, Component.literal("AutoUI"), 57, 13, 1.45f, c(TEXT));
        p.text(tr("brand.sub"), 58, 33, c(MUTED), false);
        p.rect(left + 15, 16, 1, 23, c(LINE));
        p.text(tr("header.demo"), left + 30, 16, c(ACCENT), true);
        p.textLine(tr("header.subtitle"), left + 30, 33, themeX() - 108 - left - 30, c(MUTED), false);
        g.enableScissor((int) Math.ceil(themeX() * scale), (int) Math.ceil(15 * scale),
                (int) Math.floor((themeX() + THEME_W) * scale), (int) Math.floor(39 * scale));
        try {
            button(p, themeX(), 15, THEME_W, 24, tr("theme.button", theme.name()), c(TEXT), mx, my);
        } finally {
            g.disableScissor();
        }
        if (AutoUiClient.hasServer()) {
            button(p, themeX() - 98, 15, 91, 24, tr("live.open"), c(ACCENT), mx, my);
        }
        button(p, w - 40, 15, 25, 24, Component.literal("×"), c(MUTED), mx, my);

        p.rect(left, HEADER, canvasW(), TOOLBAR, c(BACKGROUND));
        p.rect(left, top() - 1, canvasW(), 1, c(LINE));
        p.text(tr("header.graph"), left + 17, HEADER + 12, c(TEXT), true);
        for (var control : toolbarControls()) {
            button(p, left + control.x(), HEADER + 6, control.width(), 23, control.label(),
                    c(control.active() ? control.color() : MUTED), mx, my);
        }
    }
    private record ToolbarControl(int x, int width, Component label, UiTheme.Color color, boolean active, Runnable action) {}

    private List<ToolbarControl> toolbarControls() {
        int faults = countFaults();
        return List.of(new ToolbarControl(canvasW() - 240, 88, tr("header.arrange"), TEXT,
                        !graph.nodes().isEmpty(), this::autoLayout),
                new ToolbarControl(canvasW() - 147, 76, tr("header.faults", faults),
                        faults > 0 ? ALERT : MUTED, true, this::focusFault),
                new ToolbarControl(canvasW() - 66, 54, tr("header.fit"), MUTED, true, this::fit));
    }

    private void drawLibrary(UiPainter p, double mx, double my) {
        p.rect(0, HEADER, left, bottom() - HEADER, c(PANEL));
        p.rect(left - 1, HEADER, 1, bottom() - HEADER, c(LINE));
        int legendY = bottom() - 18 * Type.values().length - 15;
        p.text(tr("library.title"), 15, HEADER + 15, c(TEXT), true);
        p.text(tr("library.hint"), 15, HEADER + 31, c(MUTED), false);
        for (Kind kind : DEMO_LIBRARY) {
            int y = libraryY(kind);
            boolean hover = inside(mx, my, 12, y, left - 24, 38);
            p.frame(12, y, left - 24, 38, 6, hover ? kindColor(kind) : c(LINE), hover ? c(HOVER) : c(SURFACE));
            icon(p, kind, 21, y + 12, kindColor(kind));
            p.text(tr("kind." + id(kind)), 43, y + 8, c(TEXT), true);
            p.text(tr("group." + group(kind)), 43, y + 21, c(MUTED), false);
        }
        if (legendY > libraryY(Kind.RULE) + 41) {
            p.rect(15, legendY - 10, left - 30, 1, c(LINE));
            int index = 0;
            for (Type type : Type.values()) {
                var y = legendY + index++ * 18;
                p.dot(19, y + 4, 2, typeColor(type));
                p.text(tr("type." + id(type)), 30, y, c(MUTED), false);
            }
        }
    }

    private void drawGrid(UiPainter p) {
        var origin = view.toScreen(0, 0);
        double pitch = 25 * view.zoom();
        while (pitch < 15) pitch *= 2;
        for (double y = modulo(origin.y(), pitch); y < canvasH(); y += pitch) {
            for (double x = modulo(origin.x(), pitch); x < canvasW(); x += pitch) {
                p.rect(left + (int) x, top() + (int) y, 1, 1, c(GRID));
            }
        }
    }

    private void drawEdge(UiPainter p, Edge edge) {
        Type type = graph.type(edge.from());
        boolean blocked = type == Type.ITEM && fault(graph.node(edge.to().nodeId()));
        int color = blocked ? c(ALERT) : typeColor(type);
        var points = points(edge);
        if (!new Bounds(left - 8, top() - 8, right + 8, bottom() + 8).intersects(points)) return;
        p.path(points, 5.2, alpha(color, 35), false);
        p.path(points, blocked ? 2.35 : 1.9, color, blocked || type == Type.SIGNAL);
        if (blocked && view.zoom() >= .45) {
            var point = CanvasCable.pointAt(points, .5);
            int x = (int) Math.round(point.x()), y = (int) Math.round(point.y());
            p.dot(x, y, 8, c(BACKGROUND));
            p.dot(x, y, 6, c(ALERT));
            p.text(Component.literal("!"), x - 1, y - 5, c(BACKGROUND), true);
        }
    }

    private void drawCablePreview(UiPainter p, double mx, double my) {
        if (cableStart == null) return;
        var port = graph.resolve(cableStart);
        if (port == null) return;
        var fixed = portScreen(cableStart);
        var hover = portAt(mx, my);
        var cursor = hover == null ? new Point(mx, my) : portScreen(hover);
        boolean valid = hover == null || connectResult(cableStart, hover) == ConnectResult.CONNECTED;
        int color = valid ? typeColor(port.type()) : c(ALERT);
        var points = port.output() ? CanvasCable.curve(fixed, cursor, view.zoom()) : CanvasCable.curve(cursor, fixed, view.zoom());
        p.path(points, 2.5, color, true);
    }

    private void drawNode(GuiGraphics g, UiPainter p, Node node, double mx, double my) {
        var pos = nodeScreen(node);
        double zoom = view.zoom();
        if (pos.x() > right + 10 || pos.y() > bottom() + 10 ||
                pos.x() + NODE_W * zoom < left - 10 || pos.y() + NODE_H * zoom < top() - 10) return;
        int state = nodeColor(node);
        int accent = kindColor(node.kind());
        boolean active = selected == node.id();
        var hover = portAt(node, mx, my);
        g.pose().pushPose();
        g.pose().translate(pos.x(), pos.y(), 0);
        g.pose().scale((float) zoom, (float) zoom, 1);
        try {
            p.round(1, 4, NODE_W, NODE_H, 8, alpha(c(BACKGROUND), 165));
            p.frame(0, 0, NODE_W, NODE_H, 8, active ? state : c(LINE), c(PANEL));
            p.round(1, 1, NODE_W - 2, 45, 8, c(SURFACE));
            p.rect(1, 38, NODE_W - 2, 8, c(SURFACE));
            p.rect(1, 46, NODE_W - 2, 1, c(LINE));
            p.round(10, 10, 26, 25, 5, alpha(accent, 35));
            icon(p, node.kind(), 15, 15, accent);
            p.textLine(nodeName(node), 44, 10, NODE_W - 64, c(TEXT), true);
            var subtitle = tr("group." + group(node.kind()));
            p.textLine(subtitle, 44, 27, NODE_W - 56, c(MUTED), false);
            p.dot(NODE_W - 12, 14, 2, state);
            if (zoom >= .46) {
                for (Port port : node.kind().ports()) {
                    var ref = node.port(port.id());
                    int y = portY(node, port);
                    var label = tr("port." + port.id());
                    int x = port.output() ? NODE_W - 12 - p.width(label, false) : 11;
                    p.text(label, x, y - 5, c(MUTED), false);
                    dotPort(p, port, y, ref.equals(hover) || ref.equals(cableStart));
                }
                p.rect(10, NODE_H - 25, 148, 1, c(LINE));
                p.textLine(tr("state." + id(node.status())), 12, NODE_H - 17, NODE_W - 24, state, true);
                if (node.sample() && node.kind() != Kind.RULE) {
                    p.round(98, NODE_H - 13, 58, 4, 2, c(TRACK));
                    p.round(98, NODE_H - 13, (int) Math.round(node.level() * .58), 4, 2, state);
                }
            } else {
                p.rect(10, NODE_H - 21, 148, 4, state);
            }
        } finally {
            g.pose().popPose();
        }
    }

    private void dotPort(UiPainter p, Port port, int y, boolean highlight) {
        int x = port.output() ? NODE_W - 1 : 0;
        p.dot(x, y, highlight ? 7 : 5, c(BACKGROUND));
        p.dot(x, y, highlight ? 5 : 3, typeColor(port.type()));
    }

    private void drawCanvasLegend(UiPainter p) {
        p.frame(left + 12, bottom() - 32, 71, 23, 5, c(LINE), c(BACKGROUND));
        var zoom = tr("canvas.zoom", (int) Math.round(view.zoom() * 100));
        p.text(zoom, left + 21, bottom() - 25, c(MUTED), false);
        p.frame(right - 83, bottom() - 32, 71, 23, 5, c(LINE), c(BACKGROUND));
        var counts = tr("canvas.counts", graph.nodes().size(), graph.edges().size());
        p.text(counts, right - 47 - p.width(counts, false) / 2, bottom() - 25, c(MUTED), false);
    }

    private DemoCanvasInspector.Panel inspectorPanel() { return new DemoCanvasInspector.Panel(right, w, bottom()); }

    private void drawFooter(UiPainter p) {
        p.rect(0, bottom(), w, FOOTER, c(BACKGROUND));
        p.rect(0, bottom(), w, 1, c(LINE));
        p.dot(17, bottom() + 13, 3, c(ACCENT));
        p.text(tr("footer.demo"), 28, bottom() + 8, c(ACCENT), true);
        var message = note != null && System.currentTimeMillis() < noteUntil ? note : tr("footer.controls");
        var exit = tr("footer.exit");
        int exitX = w - 16 - p.width(exit, false);
        p.textLine(message, left + 18, bottom() + 8, exitX - left - 28, c(MUTED), false);
        p.text(exit, exitX, bottom() + 8, c(MUTED), false);
    }

    private void heading(GuiGraphics g, UiPainter p, Component text, int x, int y, float factor, int color) {
        g.pose().pushPose();
        g.pose().translate(x, y, 0);
        g.pose().scale(factor, factor, 1);
        p.text(text, 0, 0, color, true);
        g.pose().popPose();
    }

    void button(UiPainter p, int x, int y, int bw, int bh, Component label, int color, double mx, double my) {
        boolean hover = inside(mx, my, x, y, bw, bh);
        p.frame(x, y, bw, bh, 5, hover ? color : c(LINE), hover ? c(HOVER) : c(SURFACE));
        int leading = Math.max(3, (bw - p.width(label, true)) / 2);
        p.textLine(label, x + leading, y + (bh - 10) / 2, bw - leading - 3, color, true);
    }

    void icon(UiPainter p, Kind kind, int x, int y, int color) {
        switch (kind) {
            case SOURCE, STORAGE -> {
                p.frame(x, y + 2, 15, 12, 2, color, c(SURFACE));
                p.rect(x, y + 6, 15, 1, color);
                p.round(x + 6, y + 5, 3, 4, 1, color);
            }
            case MACHINE, FOUNDRY -> {
                p.frame(x, y + 1, 15, 14, 3, color, c(SURFACE));
                p.rect(x + 3, y + 4, 9, 2, color);
                p.rect(x + 4, y + 9, 2, 3, color);
                p.rect(x + 8, y + 9, 3, 3, color);
            }
            case WATCH -> {
                p.rect(x, y + 13, 15, 1, color);
                p.round(x + 1, y + 8, 3, 5, 1, color);
                p.round(x + 6, y + 4, 3, 9, 1, color);
                p.round(x + 11, y + 1, 3, 12, 1, color);
            }
            case RULE -> {
                p.frame(x, y + 2, 15, 12, 3, color, c(SURFACE));
                p.rect(x + 4, y + 6, 7, 1, color);
                p.rect(x + 4, y + 9, 7, 1, color);
            }
            case ENERGY_SOURCE, ENERGY_TARGET -> {
                p.frame(x, y + 3, 13, 10, 2, color, c(SURFACE));
                p.rect(x + 13, y + 6, 2, 4, color);
                p.rect(x + 3, y + 6, 6, 4, color);
            }
            case FLUID_SOURCE, FLUID_TARGET -> {
                p.frame(x + 2, y, 12, 16, 3, color, c(SURFACE));
                p.rect(x + 4, y + 8, 8, 5, color);
                p.rect(x + 4, y + 5, 6, 1, color);
            }
        }
    }

    @Override
    public boolean mouseClicked(double rawX, double rawY, int button) {
        double x = rawX / scale, y = rawY / scale;
        if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            if (inside(x, y, w - 40, 15, 25, 24)) { onClose(); return true; }
            if (AutoUiClient.hasServer() && inside(x, y, themeX() - 98, 15, 91, 24)) {
                AutoUiClient.openLive();
                return true;
            }
            if (inside(x, y, themeX(), 15, THEME_W, 24)) { switchTheme(); return true; }
            for (var control : toolbarControls()) {
                if (inside(x, y, left + control.x(), HEADER + 6, control.width(), 23)) {
                    if (control.active()) control.action().run();
                    return true;
                }
            }
            if (inspector.click(inspectorPanel(), graph.node(selected), x, y)) return true;
            for (var kind : DEMO_LIBRARY) {
                if (inside(x, y, 12, libraryY(kind), left - 24, 38)) {
                    var center = view.toGraph(canvasW() / 2.0, canvasH() / 2.0);
                    selected = graph.add(kind, center.x() - NODE_W / 2.0, center.y() - NODE_H / 2.0).id();
                    cablePaths.clear();
                    hint(tr("notice.added", tr("kind." + id(kind))));
                    return true;
                }
            }
        }
        if (!onCanvas(x, y)) return super.mouseClicked(rawX, rawY, button);
        if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            cableStart = portAt(x, y);
            if (cableStart != null) {
                selected = cableStart.nodeId();
                hint(tr("notice.drag"));
            } else {
                dragging = nodeAt(x, y);
                selected = dragging == null ? -1 : dragging.id();
                panning = dragging == null;
                if (dragging != null) {
                    var anchor = view.toGraph(x - left, y - top());
                    dragOffset = new Point(anchor.x() - dragging.x(), anchor.y() - dragging.y());
                }
            }
            dragButton = button;
            return true;
        }
        if (button == GLFW.GLFW_MOUSE_BUTTON_MIDDLE) {
            panning = true;
            dragButton = button;
            return true;
        }
        if (button == GLFW.GLFW_MOUSE_BUTTON_RIGHT && nodeAt(x, y) == null) {
            var edge = edgeAt(x, y);
            if (edge != null) {
                graph.disconnect(edge);
                cablePaths.remove(edge);
                hint(tr("notice.disconnected"));
                return true;
            }
        }
        return super.mouseClicked(rawX, rawY, button);
    }

    @Override
    public boolean mouseDragged(double x, double y, int button, double dx, double dy) {
        if (button != dragButton) return super.mouseDragged(x, y, button, dx, dy);
        if (panning) view.pan(dx / scale, dy / scale);
        else if (dragging != null) moveDraggedNode(x, y);
        return true;
    }

    @Override
    public boolean mouseReleased(double rawX, double rawY, int button) {
        if (button != dragButton) return super.mouseReleased(rawX, rawY, button);
        if (dragging != null) moveDraggedNode(rawX, rawY);
        if (cableStart != null) {
            double x = rawX / scale, y = rawY / scale;
            var target = onCanvas(x, y) ? portAt(x, y) : null;
            if (target != null) {
                var start = graph.resolve(cableStart);
                var result = start.output() ? graph.connect(cableStart, target) : graph.connect(target, cableStart);
                hint(tr("notice." + id(result)));
            } else {
                hint(tr("notice.cancelled"));
            }
        }
        cancelGesture();
        return true;
    }

    private void moveDraggedNode(double rawX, double rawY) {
        // A press and release can occur between two frames without a mouseDragged callback.
        var cursor = view.toGraph(rawX / scale - left, rawY / scale - top());
        dragging.move(cursor.x() - dragOffset.x(), cursor.y() - dragOffset.y());
        cablePaths.clear();
    }

    @Override
    public boolean mouseScrolled(double rawX, double rawY, double scrollX, double scrollY) {
        double x = rawX / scale, y = rawY / scale;
        if (!onCanvas(x, y)) return super.mouseScrolled(rawX, rawY, scrollX, scrollY);
        view.zoomAt(x - left, y - top(), Math.pow(1.15, scrollY));
        return true;
    }

    @Override
    public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (AutoUiClient.matchesKey(key, scanCode)) {
            onClose();
            return true;
        }
        return switch (key) {
            case GLFW.GLFW_KEY_DELETE -> { deleteSelection(); yield true; }
            case GLFW.GLFW_KEY_HOME, GLFW.GLFW_KEY_F -> { fit(); yield true; }
            case GLFW.GLFW_KEY_TAB -> {
                cycleSelection((modifiers & GLFW.GLFW_MOD_SHIFT) != 0 ? -1 : 1);
                yield true;
            }
            default -> super.keyPressed(key, scanCode, modifiers);
        };
    }

    private void switchTheme() {
        theme = themes.get((themes.indexOf(theme) + 1) % themes.size());
        UiTheme.savePreference(theme.id());
        hint(tr("notice.theme"));
    }

    void deleteSelection() {
        if (graph.node(selected) == null) return;
        graph.remove(selected);
        cablePaths.clear();
        selected = -1;
        hint(tr("notice.removed"));
    }

    private void autoLayout() {
        cancelGesture();
        CanvasLayout.arrange(graph, NODE_W, NODE_H);
        cablePaths.clear();
        fit();
    }

    private void cycleSelection(int delta) {
        if (graph.nodes().isEmpty()) return;
        cancelGesture();
        var nodes = List.copyOf(graph.nodes());
        var current = graph.node(selected);
        int index = current == null ? -1 : nodes.indexOf(current);
        if (index < 0 && delta < 0) index = 0;
        var node = nodes.get(Math.floorMod(index + delta, nodes.size()));
        selected = node.id();
        var center = screenPoint(new Point(node.x() + NODE_W / 2.0, node.y() + NODE_H / 2.0));
        if (!onCanvas(center.x(), center.y())) centerOn(node);
    }

    private void fit() {
        if (graph.nodes().isEmpty()) {
            view.fit(0, 0, 1, 1, canvasW(), canvasH());
            return;
        }
        double x0 = Double.POSITIVE_INFINITY, y0 = Double.POSITIVE_INFINITY;
        double x1 = Double.NEGATIVE_INFINITY, y1 = Double.NEGATIVE_INFINITY;
        for (var n : graph.nodes()) {
            x0 = Math.min(x0, n.x());
            y0 = Math.min(y0, n.y());
            x1 = Math.max(x1, n.x() + NODE_W);
            y1 = Math.max(y1, n.y() + NODE_H);
        }
        view.fit(x0, y0, x1, y1, canvasW(), canvasH());
    }

    private void focusFault() {
        for (var node : graph.nodes()) {
            if (!fault(node)) continue;
            selected = node.id();
            centerOn(node);
            hint(tr("notice.found"));
            return;
        }
        hint(tr("notice.no_faults"));
    }

    private void centerOn(Node node) {
        var center = view.toScreen(node.x() + NODE_W / 2.0, node.y() + NODE_H / 2.0);
        view.pan(canvasW() / 2.0 - center.x(), canvasH() / 2.0 - center.y());
    }

    private PortRef portAt(double x, double y) {
        if (!onCanvas(x, y)) return null;
        var ref = portAt(graph.node(selected), x, y);
        if (ref != null) return ref;
        var active = graph.node(selected);
        if (active != null && containsNode(active, x, y)) return null;
        var nodes = new ArrayList<>(graph.nodes());
        for (var node : nodes.reversed()) {
            if (node.id() == selected) continue;
            ref = portAt(node, x, y);
            if (ref != null) return ref;
            if (containsNode(node, x, y)) return null;
        }
        return null;
    }

    private PortRef portAt(Node node, double x, double y) {
        if (node == null || view.zoom() < .46 || !onCanvas(x, y)) return null;
        double hit = Math.clamp(view.zoom() * 6.5, 4.0, 10.0);
        for (var port : node.kind().ports()) {
            var ref = node.port(port.id());
            var pos = portScreen(ref);
            if (Math.hypot(pos.x() - x, pos.y() - y) <= hit) return ref;
        }
        return null;
    }

    private Node nodeAt(double x, double y) {
        var topNode = graph.node(selected);
        if (topNode != null && containsNode(topNode, x, y)) return topNode;
        for (var node : new ArrayList<>(graph.nodes()).reversed()) if (containsNode(node, x, y)) return node;
        return null;
    }

    private boolean containsNode(Node node, double x, double y) {
        var pos = nodeScreen(node);
        return inside(x, y, pos.x(), pos.y(), NODE_W * view.zoom(), NODE_H * view.zoom());
    }

    private Edge edgeAt(double x, double y) {
        for (var edge : graph.edges().reversed()) {
            var points = points(edge);
            for (int i = 1; i < points.size(); i++) {
                var a = points.get(i - 1);
                var b = points.get(i);
                double dx = b.x() - a.x(), dy = b.y() - a.y();
                double squared = dx * dx + dy * dy;
                double t = squared < .001 ? 0 : Math.clamp(((x - a.x()) * dx + (y - a.y()) * dy) / squared, 0, 1);
                if (Math.hypot(x - a.x() - t * dx, y - a.y() - t * dy) < 6) return edge;
            }
        }
        return null;
    }

    private List<Point> points(Edge edge) {
        var path = cablePaths.computeIfAbsent(edge, this::routeEdge);
        return path.stream().map(this::screenPoint).toList();
    }

    private List<Point> routeEdge(Edge edge) {
        var fromNode = graph.node(edge.from().nodeId());
        var toNode = graph.node(edge.to().nodeId());
        var obstacles = new ArrayList<Bounds>();
        for (var node : graph.nodes()) {
            if (node == fromNode || node == toNode) continue;
            obstacles.add(nodeBounds(node));
        }
        return CanvasCable.avoiding(portPosition(edge.from()), portPosition(edge.to()),
                nodeBounds(fromNode), nodeBounds(toNode), obstacles);
    }

    private Bounds nodeBounds(Node node) {
        return new Bounds(node.x(), node.y(), node.x() + NODE_W, node.y() + NODE_H);
    }

    private Point nodeScreen(Node node) {
        return screenPoint(new Point(node.x(), node.y()));
    }

    private Point screenPoint(Point point) {
        var p = view.toScreen(point.x(), point.y());
        return new Point(left + p.x(), top() + p.y());
    }

    private Point portScreen(PortRef ref) {
        return screenPoint(portPosition(ref));
    }

    private Point portPosition(PortRef ref) {
        var node = graph.node(ref.nodeId());
        var port = graph.resolve(ref);
        return new Point(node.x() + (port.output() ? NODE_W - 1 : 0), node.y() + portY(node, port));
    }
    private static int portY(Node node, Port target) {
        int y = FIRST_PORT;
        for (var port : node.kind().ports()) {
            if (port.equals(target)) return y;
            if (port.output() == target.output()) y += PORT_GAP;
        }
        return y;
    }
    private ConnectResult connectResult(PortRef a, PortRef b) {
        return graph.resolve(a).output() ? graph.canConnect(a, b) : graph.canConnect(b, a);
    }
    private int countFaults() {
        int total = 0;
        for (var node : graph.nodes()) if (fault(node)) total++;
        return total;
    }
    void hint(Component message) { note = message; noteUntil = System.currentTimeMillis() + 5000; }
    Component nodeName(Node node) {
        return tr(node.kind() == Kind.FOUNDRY ? "kind.machine" : (node.sample() ? "demo." : "kind.") + id(node.kind()));
    }

    private boolean fault(Node node) { return node.status() == CanvasModel.Status.BLOCKED; }

    int nodeColor(Node node) { return stateColor(node.status()); }

    int kindColor(Kind kind) {
        return switch (kind) {
            case SOURCE, STORAGE -> c(ITEM);
            case MACHINE, FOUNDRY -> c(ACCENT);
            case WATCH -> c(NUMBER);
            case RULE -> c(SIGNAL);
            case ENERGY_SOURCE, ENERGY_TARGET -> c(ENERGY);
            case FLUID_SOURCE, FLUID_TARGET -> c(FLUID);
        };
    }
    int typeColor(Type type) {
        return switch (type) {
            case ITEM -> c(ITEM);
            case NUMBER -> c(NUMBER);
            case SIGNAL -> c(SIGNAL);
            case ENERGY -> c(ENERGY);
            case FLUID -> c(FLUID);
        };
    }
    private int stateColor(CanvasModel.Status status) {
        return switch (status) {
            case BLOCKED -> c(ALERT);
            case WORKING, READY -> c(ACCENT);
            case IDLE -> c(MUTED);
        };
    }
    static String group(Kind kind) {
        return switch (kind) {
            case SOURCE, STORAGE -> "logistics";
            case MACHINE, FOUNDRY -> "processing";
            case WATCH -> "telemetry";
            case RULE -> "control";
            case ENERGY_SOURCE, ENERGY_TARGET -> "energy";
            case FLUID_SOURCE, FLUID_TARGET -> "fluid";
        };
    }
    int c(UiTheme.Color color) { return theme.get(color); }
    private int themeX() { return w - 47 - THEME_W; }
    static int alpha(int color, int alpha) { return color & 0xffffff | alpha << 24; }
    static Component tr(String key, Object... args) { return Component.translatable("autoui." + key, args); }
    static String id(Enum<?> value) { return value.name().toLowerCase(Locale.ROOT); }
    private int libraryY(Kind kind) { return HEADER + 51 + kind.ordinal() * 46; }
    private int top() { return HEADER + TOOLBAR; }
    private int bottom() { return h - FOOTER; }
    private int canvasW() { return right - left; }
    private int canvasH() { return bottom() - top(); }
    private boolean onCanvas(double x, double y) { return inside(x, y, left, top(), canvasW(), canvasH()); }
    private static double modulo(double n, double modulo) { return (n % modulo + modulo) % modulo; }
    static boolean inside(double x, double y, double left, double top, double width, double height) {
        return x >= left && y >= top && x < left + width && y < top + height;
    }
}
