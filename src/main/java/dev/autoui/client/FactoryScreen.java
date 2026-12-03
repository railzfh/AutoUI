package dev.autoui.client;

import dev.autoui.canvas.CanvasCable;
import dev.autoui.canvas.CanvasCable.Bounds;
import dev.autoui.canvas.CanvasModel;
import dev.autoui.canvas.CanvasModel.ConnectResult;
import dev.autoui.canvas.CanvasModel.Edge;
import dev.autoui.canvas.CanvasModel.Kind;
import dev.autoui.canvas.CanvasModel.Node;
import dev.autoui.canvas.CanvasModel.Port;
import dev.autoui.canvas.CanvasModel.PortRef;
import dev.autoui.canvas.CanvasModel.Status;
import dev.autoui.canvas.CanvasModel.Type;
import dev.autoui.canvas.Viewport;
import dev.autoui.canvas.CanvasLayout;
import dev.autoui.canvas.LiveCanvas;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.client.AutoUiClient.DeviceLocation;
import dev.autoui.client.highlight.HighlightTarget;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.LiveLineNetwork.ControlCompare;
import dev.autoui.logistics.LiveLineNetwork.ControlEdit;
import dev.autoui.logistics.LiveLineNetwork.ControlSource;
import dev.autoui.logistics.LiveLineNetwork.GroupKind;
import dev.autoui.logistics.LiveLineNetwork.GroupReading;
import dev.autoui.logistics.LiveLineNetwork.LineOverview;
import dev.autoui.logistics.LiveLineNetwork.Route;
import dev.autoui.logistics.LiveLineNetwork.RouteEdit;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.canvas.Viewport.Point;
import dev.autoui.logistics.adapter.DeviceTelemetry;
import net.minecraft.Util;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import com.mojang.logging.LogUtils;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.io.IOException;
import java.nio.file.Path;

import static dev.autoui.client.UiTheme.Color.*;

final class FactoryScreen extends Screen {
    private static final int HEADER = 54, TOOLBAR = 35, FOOTER = 27;
    private static final int NODE_W = 168, NODE_H = 125, FIRST_PORT = 61, PORT_GAP = 19;
    private static final int LIVE_NODE_H = 152;
    private static final int THEME_W = 128, LOCATE_W = 82;
    private static final int OVERVIEW_X = 34, OVERVIEW_CAPSULE_W = 43, OVERVIEW_Y = HEADER + 32;
    private static final int OVERVIEW_W = 284, OVERVIEW_HEADING_H = 23, OVERVIEW_ROW_H = 24;
    private CanvasModel graph;
    private LiveCanvas live;
    private CanvasLayout layout;
    private final Path legacyLayoutFile;
    private Path layoutFile;
    private Map<Integer, Map<String, String>> blueprintParams = Map.of();
    private String blueprintName = "AutoUI";
    private final Viewport view = new Viewport();
    private final Map<Edge, List<Point>> cablePaths = new HashMap<>();
    private String preferredTheme = UiTheme.preferred();
    private List<UiTheme> themes = List.of();
    private UiTheme theme;
    private double scale = 1;
    private int w, h, left, right, selected = 3;
    private PortRef cableStart;
    private boolean cableDragged;
    private Node dragging;
    private Point dragOffset;
    private boolean panning;
    private int dragButton = -1;
    private Component note;
    private long noteUntil;
    private int refreshTick;
    private LiveLineNetwork.Snapshot snapshot;
    private long lastPulseFrame;
    private double feedPhase, outputPhase;
    private boolean spaceHeld;
    private boolean overviewOpen;

    FactoryScreen() {
        this(false, null);
    }

    private FactoryScreen(boolean liveMode, Path legacyLayoutFile) {
        super(tr(liveMode ? "live.canvas" : "title"));
        this.legacyLayoutFile = legacyLayoutFile;
        if (liveMode) loadLayout(null);
        else graph = CanvasModel.demo();
    }

    static FactoryScreen live(Path file) {
        return new FactoryScreen(true, file);
    }

    private void loadLayout(String lineId) {
        layoutFile = CanvasLayout.fileForLine(legacyLayoutFile, lineId);
        layout = new CanvasLayout();
        if (layoutFile != null) {
            try { layout = CanvasLayout.read(layoutFile); }
            catch (IOException e) { LogUtils.getLogger().warn("Could not load the AutoUI live canvas layout", e); }
        }
        live = new LiveCanvas(layout);
        graph = live.graph();
        cablePaths.clear();
        feedPhase = outputPhase = 0;
        selected = -1;
        cancelGesture();
    }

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
        theme = themes.stream().filter(candidate -> candidate.id().equals(preferredTheme))
                .findFirst().orElse(themes.getFirst());
        boolean switched = false;
        if (live != null) {
            switched = syncLive(oldWidth, oldHeight);
            AutoUiClient.send(Action.SYNC);
        }
        if (!switched) {
            if (first) fit();
            else view.pan((canvasW() - oldWidth) / 2.0, (canvasH() - oldHeight) / 2.0);
        }
    }

    @Override
    public boolean isPauseScreen() { return false; }

    @Override
    public void tick() {
        if (live != null) {
            if (++refreshTick % 20 == 0) AutoUiClient.send(Action.SYNC);
            syncLive(canvasW(), canvasH());
        }
    }

    private boolean syncLive(int previousWidth, int previousHeight) {
        var latest = LiveLineNetwork.snapshot();
        boolean switched = !Objects.equals(latest == null ? null : latest.lineId(), snapshot == null ? null : snapshot.lineId());
        if (switched) {
            overviewOpen = false;
            saveLayout(previousWidth, previousHeight);
            loadLayout(latest == null ? null : latest.lineId());
            note = null;
        }
        var edit = LiveLineNetwork.takeRouteEdit();
        if (edit != RouteEdit.NONE) {
            hint(tr(edit == RouteEdit.APPLIED && latest != null && latest.route() == Route.DISCONNECTED
                    ? "live.route_edit.disconnected" : "live.route_edit." + id(edit)));
        }
        var controlEdit = LiveLineNetwork.takeControlEdit();
        if (controlEdit != ControlEdit.NONE) {
            hint(tr("live.control_edit." + id(controlEdit)));
        }
        if (latest == snapshot) return false;
        snapshot = latest;
        var controlSource = latest != null && latest.relay() != null ? latest.relay().source() : ControlSource.NONE;
        if (live.sync(latest != null && latest.source() != null, latest != null && latest.target() != null,
                latest != null && latest.machine() != null, latest != null && latest.relay() != null,
                latest == null ? Route.DISCONNECTED : latest.route(), controlSource)) {
            cablePaths.clear();
            cableStart = null;
            if (dragging != null && graph.node(dragging.id()) == null) dragging = null;
            if (graph.node(selected) == null) selected = -1;
        }
        if (switched && !layout.restore(view, canvasW(), canvasH())) fit();
        return switched;
    }

    @Override
    public void removed() {
        saveLayout(canvasW(), canvasH());
        cancelGesture();
        lastPulseFrame = 0;
        spaceHeld = false;
        overviewOpen = false;
    }

    private void saveLayout(int width, int height) {
        if (live != null && width > 0 && height > 0) {
            live.rememberPositions();
            layout.capture(view, width, height);
            if (layoutFile != null) {
                try { layout.write(layoutFile); }
                catch (IOException e) { LogUtils.getLogger().warn("Could not save the AutoUI live canvas layout", e); }
            }
        }
    }

    private void cancelGesture() {
        cableStart = null;
        cableDragged = false;
        dragging = null;
        dragOffset = null;
        panning = false;
        dragButton = -1;
    }

    @Override
    public void render(GuiGraphics g, int rawX, int rawY, float partialTick) {
        double mx = rawX / scale, my = rawY / scale;
        double canvasMouseX = overviewOpen ? -1 : mx, canvasMouseY = overviewOpen ? -1 : my;
        long now = Util.getMillis();
        double frameSeconds = lastPulseFrame == 0 ? 0 : Math.clamp((now - lastPulseFrame) / 1000.0, 0, .05);
        lastPulseFrame = now;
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
                    for (var edge : graph.edges()) drawEdge(p, edge, frameSeconds);
                    drawCablePreview(p, canvasMouseX, canvasMouseY);
                    for (var node : graph.nodes()) if (node.id() != selected) drawNode(g, p, node, canvasMouseX, canvasMouseY);
                    if (graph.node(selected) != null) drawNode(g, p, graph.node(selected), canvasMouseX, canvasMouseY);
                    drawCanvasLegend(p);
                } finally {
                    g.disableScissor();
                }
                drawHeader(g, p, canvasMouseX, canvasMouseY);
                drawLibrary(p, canvasMouseX, canvasMouseY);
                drawInspector(g, p, canvasMouseX, canvasMouseY);
                drawFooter(p);
            });
            if (overviewOpen) g.drawManaged(() -> drawLineOverview(g, p, mx, my));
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
        p.text(tr(live == null ? "header.demo" : "live.canvas"), left + 30, 16, c(ACCENT), true);
        var selection = selection();
        var subtitle = selection == null ? tr(live == null ? "header.subtitle" : "live.canvas_subtitle")
                : tr("live.line.current", selection.name());
        p.textLine(subtitle, left + 30, 33, themeX() - 108 - left - 30, c(MUTED), false);
        g.enableScissor((int) Math.ceil(themeX() * scale), (int) Math.ceil(15 * scale),
                (int) Math.floor((themeX() + THEME_W) * scale), (int) Math.floor(39 * scale));
        try {
            button(p, themeX(), 15, THEME_W, 24, tr("theme.button", theme.name()), c(TEXT), mx, my);
        } finally {
            g.disableScissor();
        }
        if (AutoUiClient.hasServer()) {
            button(p, themeX() - 98, 15, 91, 24, tr(live == null ? "live.open" : "live.back_to_controls"), c(ACCENT), mx, my);
        }
        button(p, w - 40, 15, 25, 24, Component.literal("×"), c(MUTED), mx, my);

        p.rect(left, HEADER, canvasW(), TOOLBAR, c(BACKGROUND));
        p.rect(left, top() - 1, canvasW(), 1, c(LINE));
        if (live == null) p.text(tr("header.graph"), left + 17, HEADER + 12, c(TEXT), true);
        for (var control : toolbarControls()) {
            button(p, left + control.x(), HEADER + 6, control.width(), 23, control.label(),
                    c(control.active() ? control.color() : MUTED), mx, my);
        }
        if (selection != null && lineOverview().stream().anyMatch(line -> line.hasFault() && !selection.id().equals(line.id()))) {
            p.dot(left + OVERVIEW_X + OVERVIEW_CAPSULE_W - 5, HEADER + 11, 2, c(ALERT));
        }
    }

    private LiveLineNetwork.LineSelection selection() { return snapshot == null ? null : snapshot.selection(); }

    private record ToolbarControl(int x, int width, Component label, UiTheme.Color color, boolean active, Runnable action) {}

    private List<ToolbarControl> toolbarControls() {
        var controls = new ArrayList<ToolbarControl>();
        if (live == null) {
            controls.add(new ToolbarControl(94, 89, tr("blueprint.copy"), TEXT, true, this::copyBlueprint));
            controls.add(new ToolbarControl(187, 89, tr("blueprint.paste"), TEXT, true, this::pasteBlueprint));
        } else {
            var line = selection();
            boolean multiple = line != null && line.count() > 1;
            controls.addAll(List.of(
                new ToolbarControl(12, 18, Component.literal("<"), TEXT, multiple, () -> send(Action.PREV_LINE)),
                new ToolbarControl(OVERVIEW_X, OVERVIEW_CAPSULE_W, LiveLineScreen.lineCounter(line), overviewOpen ? ACCENT : TEXT,
                        !lineOverview().isEmpty(), this::openLineOverview),
                new ToolbarControl(81, 18, Component.literal(">"), TEXT, multiple, () -> send(Action.NEXT_LINE)),
                new ToolbarControl(103, 18, Component.literal("+"), ACCENT, line != null && line.canCreate(),
                        () -> send(Action.CREATE_LINE)),
                new ToolbarControl(125, 44, tr("live.line.delete"), ALERT, line != null && line.canDelete(),
                        () -> send(Action.DELETE_LINE)),
                new ToolbarControl(173, 49, tr("live.rename.button"), TEXT, line != null && AutoUiClient.canRenameLine(),
                        () -> minecraft.setScreen(new RenameLineScreen(this, theme, line))),
                new ToolbarControl(226, 50, tr("blueprint.export_short"), TEXT, line != null, this::copyBlueprint)));
        }
        int faults = countFaults();
        controls.add(new ToolbarControl(canvasW() - 240, 88, tr("header.arrange"), TEXT,
                !graph.nodes().isEmpty(), this::autoLayout));
        controls.add(new ToolbarControl(canvasW() - 147, 76, tr("header.faults", faults),
                faults > 0 ? ALERT : MUTED, true, this::focusFault));
        controls.add(new ToolbarControl(canvasW() - 66, 54, tr("header.fit"), MUTED, true, this::fit));
        return controls;
    }

    private List<LineOverview> lineOverview() { return snapshot == null ? List.of() : snapshot.overview(); }

    private void openLineOverview() {
        cancelGesture();
        overviewOpen = true;
    }

    private int overviewRowY(int row) { return OVERVIEW_Y + OVERVIEW_HEADING_H + row * OVERVIEW_ROW_H; }

    private int overviewHeight(int rows) { return OVERVIEW_HEADING_H + rows * OVERVIEW_ROW_H + 5; }

    private boolean overOverviewRow(double x, double y, int row) {
        return inside(x, y, left + OVERVIEW_X + 4, overviewRowY(row), OVERVIEW_W - 8, OVERVIEW_ROW_H - 2);
    }

    private void drawLineOverview(GuiGraphics g, UiPainter p, double mx, double my) {
        int x = left + OVERVIEW_X;
        var lines = lineOverview();
        int height = overviewHeight(lines.size());
        g.pose().pushPose();
        g.pose().translate(0, 0, 200);
        try {
            p.round(x + 3, OVERVIEW_Y + 4, OVERVIEW_W, height, 7, alpha(c(BACKGROUND), 190));
            p.frame(x, OVERVIEW_Y, OVERVIEW_W, height, 7, c(LINE), c(PANEL));
            p.textLine(tr("live.overview.title"), x + 12, OVERVIEW_Y + 7, OVERVIEW_W - 24, c(MUTED), true);
            for (int i = 0; i < lines.size(); i++) {
                var line = lines.get(i);
                int y = overviewRowY(i);
                boolean active = line.id().equals(snapshot.lineId());
                boolean hover = overOverviewRow(mx, my, i);
                p.frame(x + 4, y, OVERVIEW_W - 8, OVERVIEW_ROW_H - 2, 4,
                        c(active ? ACCENT : LINE), c(hover ? HOVER : SURFACE));
                p.dot(x + 15, y + 10, 3, c(line.running() ? ACCENT : MUTED));
                var rate = tr("live.overview.rate", String.format(Locale.ROOT, "%.1f", line.outputPerMin()));
                int rateX = x + OVERVIEW_W - 13 - p.width(rate, false);
                int alertX = rateX - 13;
                if (line.hasFault()) p.text(Component.literal("!"), alertX, y + 6, c(ALERT), true);
                p.textLine(Component.literal(line.name()), x + 26, y + 6, alertX - x - 32, c(TEXT), true);
                p.text(rate, rateX, y + 6, c(line.running() ? TEXT : MUTED), false);
            }
        } finally {
            g.pose().popPose();
        }
    }

    private void drawLibrary(UiPainter p, double mx, double my) {
        p.rect(0, HEADER, left, bottom() - HEADER, c(PANEL));
        p.rect(left - 1, HEADER, 1, bottom() - HEADER, c(LINE));
        int legendY = bottom() - 69;
        boolean showLegend = legendY > libraryY(Kind.RULE) + 41;
        if (live != null) {
            p.text(tr("live.monitor_title"), 15, HEADER + 15, c(TEXT), true);
            boolean running = snapshot != null && snapshot.running();
            boolean active = liveTransferActive();
            int transferColor = !active ? c(MUTED) : running ? c(ITEM) : c(ACCENT);
            button(p, 12, HEADER + 34, left - 24, 23, tr(running ? "live.stop" : "live.start"), transferColor, mx, my);
            int infoY = HEADER + 65;
            if (liveRecoverVisible()) {
                button(p, 12, HEADER + 63, left - 24, 23, tr("live.recover"), c(ACCENT), mx, my);
                infoY = HEADER + 94;
            }
            if (snapshot != null && snapshot.source() != null && snapshot.target() != null) {
                String mode = snapshot.route() == Route.FURNACE && LiveLineScreen.enrichment(snapshot)
                        ? "enrichment" : id(snapshot.route());
                p.text(tr("live.route." + mode), 15, infoY, c(ITEM), true);
                infoY += 16;
            }
            if (snapshot != null && snapshot.pending() > 0) {
                p.text(tr("live.pending", snapshot.pending()), 15, infoY, c(ALERT), false);
                infoY += 16;
            }
            infoY = drawRates(p, null, 15, infoY, left - 30);
            int helpEnd = p.paragraph(tr("live.monitor_help"), 15, infoY + 4, left - 30, c(MUTED));
            showLegend = showLegend && legendY > helpEnd + 10;
        } else {
            p.text(tr("library.title"), 15, HEADER + 15, c(TEXT), true);
            p.text(tr("library.hint"), 15, HEADER + 31, c(MUTED), false);
            for (Kind kind : Kind.values()) {
                if (kind == Kind.FOUNDRY) continue;
                int y = libraryY(kind);
                boolean hover = inside(mx, my, 12, y, left - 24, 38);
                p.frame(12, y, left - 24, 38, 6, hover ? kindColor(kind) : c(LINE), hover ? c(HOVER) : c(SURFACE));
                icon(p, kind, 21, y + 12, kindColor(kind));
                p.text(tr("kind." + id(kind)), 43, y + 8, c(TEXT), true);
                p.text(tr("group." + group(kind)), 43, y + 21, c(MUTED), false);
            }
        }
        if (showLegend) {
            p.rect(15, legendY - 10, left - 30, 1, c(LINE));
            int index = 0;
            for (Type type : Type.values()) {
                var y = legendY + index++ * 18;
                p.dot(19, y + 4, 2, typeColor(type));
                p.text(tr("type." + id(type)), 30, y, c(MUTED), false);
            }
        }
    }

    private boolean liveTransferActive() {
        if (live == null || snapshot == null || snapshot.status() == LiveLineNetwork.Status.UNAUTHORIZED) return false;
        if (snapshot.running()) return true;
        return snapshot.source() != null && snapshot.target() != null && snapshot.route() != Route.DISCONNECTED;
    }

    private void toggleLiveTransfer() {
        if (liveTransferActive()) {
            send(snapshot.running() ? Action.STOP : Action.START);
        } else if (snapshot == null) {
            hint(tr("live.status.connecting"));
        } else if (snapshot.status() == LiveLineNetwork.Status.UNAUTHORIZED) {
            hint(tr("live.status.unauthorized"));
        } else if (snapshot.source() != null && snapshot.target() != null
                && snapshot.route() == Route.DISCONNECTED) {
            hint(tr("live.reconnect_to_start"));
        } else {
            hint(tr("live.status.unbound"));
        }
    }

    private boolean liveRecoverVisible() {
        return live != null && snapshot != null && snapshot.pending() > 0 && !snapshot.running();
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

    private void drawEdge(UiPainter p, Edge edge, double frameSeconds) {
        boolean blocked = blocked(edge);
        Type type = graph.type(edge.from());
        int color = blocked ? c(ALERT) : typeColor(type);
        var points = points(edge);
        if (!new Bounds(left - 8, top() - 8, right + 8, bottom() + 8).intersects(points)) return;
        p.path(points, 5.2, alpha(color, 35), false);
        p.path(points, blocked ? 2.35 : 1.9, color, blocked || type == Type.SIGNAL);
        if (live != null && snapshot != null && type == Type.ITEM && !blocked) {
            drawFlowPulse(p, edge, points, frameSeconds);
        }
        if (blocked && view.zoom() >= .45) {
            var point = CanvasCable.pointAt(points, .5);
            int x = (int) Math.round(point.x()), y = (int) Math.round(point.y());
            p.dot(x, y, 8, c(BACKGROUND));
            p.dot(x, y, 6, c(ALERT));
            p.text(Component.literal("!"), x - 1, y - 5, c(BACKGROUND), true);
        }
    }

    private void drawFlowPulse(UiPainter p, Edge edge, List<Point> points, double frameSeconds) {
        boolean feed = graph.node(edge.to().nodeId()).kind() == Kind.FOUNDRY;
        var leg = feed ? snapshot.feed() : snapshot.output();
        double rate = feed ? snapshot.rates().feedPerMin() : snapshot.rates().outputPerMin();
        if (!LiveCanvas.isFlowing(snapshot.running(), leg.status(), rate)) return;

        double speed = .55 + .65 * rate / (rate + 120);
        double phase = ((feed ? feedPhase : outputPhase) + frameSeconds * speed) % 1;
        if (feed) feedPhase = phase;
        else outputPhase = phase;
        double fade = Math.min(1, 14 * Math.min(phase, 1 - phase));
        p.pulse(CanvasCable.pointAt(points, phase), alpha(c(ITEM), (int) (58 * fade)), alpha(c(TEXT), (int) (210 * fade)));
    }

    private void drawCablePreview(UiPainter p, double mx, double my) {
        if (cableStart == null) return;
        var port = graph.resolve(cableStart);
        if (port == null) return;
        var fixed = portScreen(cableStart);
        var hover = portAt(mx, my);
        var cursor = hover == null ? new Point(mx, my) : portScreen(hover);
        boolean valid = hover == null || (live == null ? connectResult(cableStart, hover) == ConnectResult.CONNECTED
                : hover.equals(cableStart) || live.routeFor(cableStart, hover) != null
                || live.controlSourceFor(cableStart, hover) != null);
        int color = !valid
                ? c(ALERT) : typeColor(port.type());
        var points = port.output() ? CanvasCable.curve(fixed, cursor, view.zoom()) : CanvasCable.curve(cursor, fixed, view.zoom());
        p.path(points, 2.5, color, true);
    }

    private void drawNode(GuiGraphics g, UiPainter p, Node node, double mx, double my) {
        var pos = nodeScreen(node);
        int nodeHeight = nodeHeight();
        double zoom = view.zoom();
        if (pos.x() > right + 10 || pos.y() > bottom() + 10 ||
                pos.x() + NODE_W * zoom < left - 10 || pos.y() + nodeHeight * zoom < top() - 10) return;
        int state = nodeColor(node);
        int accent = kindColor(node.kind());
        boolean active = selected == node.id();
        var hover = portAt(node, mx, my);
        g.pose().pushPose();
        g.pose().translate(pos.x(), pos.y(), 0);
        g.pose().scale((float) zoom, (float) zoom, 1);
        try {
            p.round(1, 4, NODE_W, nodeHeight, 9, alpha(c(BACKGROUND), 165));
            p.frame(0, 0, NODE_W, nodeHeight, 9, active ? state : c(LINE), c(PANEL));
            p.round(1, 1, NODE_W - 2, 45, 8, c(SURFACE));
            p.rect(1, 38, NODE_W - 2, 8, c(SURFACE));
            p.rect(1, 46, NODE_W - 2, 1, c(LINE));
            p.round(10, 10, 26, 25, 5, alpha(accent, 35));
            icon(p, node.kind(), 15, 15, accent);
            if (live != null && node.kind() == Kind.FOUNDRY) drawMachineTitle(p, 44, 10, NODE_W - 64);
            else p.textLine(nodeName(node), 44, 10, NODE_W - 64, c(TEXT), true);
            p.text(tr("group." + group(node.kind())), 44, 27, c(MUTED), false);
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
                p.text(nodeShortStatus(node), 12, NODE_H - 17, state, true);
                if (live != null) {
                    drawTelemetry(p, node, 12, NODE_H - 2, NODE_W - 24, true);
                } else if (node.sample() && node.kind() != Kind.RULE) {
                    p.round(98, NODE_H - 13, 58, 4, 2, c(TRACK));
                    p.round(98, NODE_H - 13, (int) Math.round(node.level() * .58), 4, 2, state);
                }
            } else {
                p.rect(10, nodeHeight - 21, 148, 4, state);
            }
        } finally {
            g.pose().popPose();
        }
    }

    private int nodeHeight() { return live == null ? NODE_H : LIVE_NODE_H; }

    private int drawRates(UiPainter p, Kind kind, int x, int y, int width) {
        if (selection() == null || kind == Kind.RULE) return y;
        var rates = snapshot.rates();
        boolean routed = snapshot.route() == Route.FURNACE;
        if (routed && (kind == null || kind == Kind.SOURCE || kind == Kind.FOUNDRY)) {
            y = drawRate(p, "feed", rates.feedPerMin(), rates.idleTicks(), x, y, width);
        }
        if (kind == null || kind == Kind.STORAGE || routed && kind == Kind.FOUNDRY || !routed && kind == Kind.SOURCE) {
            y = drawRate(p, "output", rates.outputPerMin(), rates.idleTicks(), x, y, width);
        }
        return y;
    }

    private int drawRate(UiPainter p, String leg, double rate, int idleTicks, int x, int y, int width) {
        var reading = rate > 0 ? tr("live.rate.unit", String.format(Locale.ROOT, "%.1f", rate))
                : tr(idleTicks < 0 ? "live.rate.none" : "live.rate.idle");
        p.textLine(tr("live.rate." + leg, reading), x, y, width, c(rate > 0 ? ITEM : MUTED), false);
        return y + 16;
    }

    private int drawTelemetry(UiPainter p, Node node, int x, int y, int width, boolean compact) {
        if (snapshot == null) return y;
        var values = switch (node.kind()) {
            case SOURCE -> snapshot.telemetry().source();
            case FOUNDRY -> snapshot.telemetry().machine();
            case STORAGE -> snapshot.telemetry().target();
            default -> DeviceTelemetry.UNKNOWN;
        };
        if (values.hasInventory()) {
            y = meter(p, x, y, width, tr("live.telemetry.slots"), values.occupiedSlots(), values.totalSlots(), ITEM, compact);
        }
        if (!compact || node.kind() == Kind.FOUNDRY) {
            if (values.hasEnergy()) {
                y = meter(p, x, y, width, Component.literal("FE"), values.energyStored(), values.energyCapacity(), NUMBER, compact);
            }
            if (values.hasFluid()) {
                y = meter(p, x, y, width, Component.literal("mB"), values.fluidAmount(), values.fluidCapacity(), ACCENT, compact);
            }
        }
        return y;
    }

    private int meter(UiPainter p, int x, int y, int width, Component unit, long value, long capacity,
                      UiTheme.Color color, boolean compact) {
        var label = compact ? unit : Component.literal(value + " / " + capacity + " ").append(unit);
        p.textLine(label, x, y, width, c(TEXT), false);
        int labelWidth = compact ? 38 : 0;
        int barY = y + (compact ? 3 : 11), barWidth = width - labelWidth;
        double ratio = capacity > 0 ? Math.clamp((double) value / capacity, 0, 1) : 0;
        p.round(x + labelWidth, barY, barWidth, 4, 2, c(TRACK));
        p.round(x + labelWidth, barY, (int) Math.round(barWidth * ratio), 4, 2, c(color));
        return y + (compact ? 12 : 20);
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

    private void drawInspector(GuiGraphics g, UiPainter p, double mx, double my) {
        int panelW = w - right - 28, x = right + 14;
        p.rect(right, HEADER, w - right, bottom() - HEADER, c(PANEL));
        p.rect(right, HEADER, 1, bottom() - HEADER, c(LINE));
        p.text(tr("inspector.title"), x, HEADER + 15, c(TEXT), true);
        var node = graph.node(selected);
        if (node == null) {
            p.paragraph(tr("inspector.empty"), x, HEADER + 41, panelW, c(MUTED));
            return;
        }
        if (live != null) {
            var kind = groupKind(node);
            if (kind == GroupKind.MACHINE) drawMachineTitle(p, x, HEADER + 43, panelW);
            else p.textLine(nodeName(node), x, HEADER + 43, panelW, c(TEXT), true);
            p.paragraph(liveLocation(node), x, HEADER + 63, panelW, c(MUTED));
            p.rect(x, HEADER + 84, panelW, 1, c(LINE));
            p.text(tr("inspector.diagnostic"), x, HEADER + 99, nodeColor(node), true);
            int end = p.paragraph(liveDiagnostic(node), x, HEADER + 119, panelW, c(TEXT));
            var group = groupReading(node);
            if (kind == GroupKind.MACHINE && group != null && group.lastFault() != null) {
                end = p.paragraph(groupFaultMessage(group), x, end + 5, panelW, c(ALERT));
            }
            end = drawRates(p, node.kind(), x, end + 6, panelW);
            end = drawTelemetry(p, node, x, end + 6, panelW, false);
            if (group != null && group.members() > 0) {
                int limit = bottom() - switch (kind) {
                    case SOURCE -> 144;
                    case MACHINE -> 94;
                    case TARGET -> 65;
                };
                if (kind != GroupKind.MACHINE && group.lastFault() != null && end + 20 < limit) {
                    var message = groupFaultMessage(group);
                    if (end + 39 < limit) {
                        end = p.paragraph(message, x, end + 9, panelW, c(ALERT));
                    } else {
                        p.textLine(message, x, end + 6, panelW, c(ALERT), false);
                        end += 16;
                    }
                }
                if (end + 45 < limit) {
                    String hint = switch (kind) {
                        case SOURCE -> "live.group_hint";
                        case MACHINE -> "live.machine_group_hint";
                        case TARGET -> "live.target_group_hint";
                    };
                    p.paragraph(tr(hint, AutoUiClient.groupKey(kind)), x, end + 8, panelW, c(MUTED));
                }
            }
            if (snapshot != null && node.kind() == Kind.SOURCE) {
                var filter = snapshot.filter();
                p.text(tr("live.filter.summary", tr("live.filter." + id(filter.mode())), filter.rules().size()),
                        x, bottom() - 144, c(TEXT), true);
                var shown = filter.toRuleStrings().stream().limit(2).toList();
                p.textLine(shown.isEmpty() ? tr("live.filter.no_rules")
                        : Component.literal(String.join(", ", shown) + (filter.rules().size() > 2 ? " …" : "")),
                        x, bottom() - 130, panelW, c(MUTED), false);
            }
            for (var control : inspectorControls(node, panelW)) {
                button(p, x + control.x(), control.y(), control.width(), 22, control.label(),
                        c(control.active() ? ACCENT : MUTED), mx, my);
            }
            var relay = selectedRelay();
            if (relay != null) {
                if (end + 54 < bottom() - 95) {
                    p.paragraph(tr("live.relay_hint"), x, end + 12, panelW, c(MUTED));
                }
                var compareLabel = tr(relay.compare() == ControlCompare.AT_MOST
                        ? "live.relay_compare.at_most" : "live.relay_compare.at_least", relay.threshold());
                button(p, x, bottom() - 95, panelW, 23, compareLabel, c(NUMBER), mx, my);
                int stepY = bottom() - 65;
                int buttonWidth = (panelW - 8) / 2;
                button(p, x, stepY, buttonWidth, 23, Component.literal("−"),
                        relay.threshold() > 1 ? c(SIGNAL) : c(MUTED), mx, my);
                button(p, x + panelW - buttonWidth, stepY, buttonWidth, 23, Component.literal("+"),
                        relay.threshold() < relay.maxThreshold() ? c(SIGNAL) : c(MUTED), mx, my);
                button(p, x, bottom() - 35, panelW, 23, tr("live.disarm_relay"), c(ALERT), mx, my);
            }
            return;
        }
        int state = nodeColor(node);
        int cardY = HEADER + 36;
        p.frame(x, cardY, panelW, 70, 7, c(LINE), c(SURFACE));
        int accent = kindColor(node.kind());
        p.round(x + 10, cardY + 12, 28, 28, 6, alpha(accent, 40));
        icon(p, node.kind(), x + 16, cardY + 18, accent);
        heading(g, p, nodeName(node), x + 46, cardY + 13, 1.15f, c(TEXT));
        p.text(tr("group." + group(node.kind())), x + 46, cardY + 33, c(MUTED), false);
        p.dot(x + 15, cardY + 54, 3, state);
        p.text(tr("state." + id(node.status())), x + 24, cardY + 49, state, true);

        int y = cardY + 86;
        p.text(tr("inspector.readings"), x, y, c(MUTED), true);
        if (node.sample() && node.kind() != Kind.RULE) {
            p.text(tr("metric." + id(node.kind())), x, y + 19, c(TEXT), false);
            var value = Component.literal(node.level() + "%");
            p.text(value, x + panelW - p.width(value, true), y + 19, state, true);
            p.round(x, y + 37, panelW, 5, 2, c(TRACK));
            p.round(x, y + 37, node.level() * panelW / 100, 5, 2, state);
        } else {
            p.text(tr(node.sample() ? "demo.rule.reading" : "inspector.no_data"), x, y + 19, c(TEXT), false);
        }

        int diagnosticY = y + 53;
        p.frame(x, diagnosticY, panelW, 72, 7, node.status() == Status.BLOCKED ? state : c(LINE), c(CANVAS));
        p.text(tr("inspector.diagnostic"), x + 10, diagnosticY + 10, state, true);
        p.paragraph(tr(node.sample() ? "demo." + id(node.kind()) + ".detail" : "inspector.unbound"),
                x + 10, diagnosticY + 29, panelW - 20, c(MUTED));
        y = diagnosticY + 88;
        p.text(tr("inspector.ports"), x, y, c(MUTED), true);
        for (var port : node.kind().ports()) {
            y += 19;
            if (y > bottom() - 36) break;
            p.rect(x, y + 14, panelW, 1, c(LINE));
            p.dot(x + 3, y + 4, 2, typeColor(port.type()));
            p.text(tr("port." + port.id()), x + 13, y, c(TEXT), false);
            var direction = tr(port.output() ? "inspector.output" : "inspector.input");
            p.text(direction, x + panelW - p.width(direction, false), y, c(MUTED), false);
        }
        button(p, x, bottom() - 31, panelW, 21, tr("inspector.remove"), c(MUTED), mx, my);
    }

    private record InspectorControl(int x, int y, int width, Component label, Runnable action, boolean active) {}

    private List<InspectorControl> inspectorControls(Node node, int panelW) {
        if (selection() == null || node == null) return List.of();
        var controls = new ArrayList<InspectorControl>();
        if (livePosition(node) != null) {
            controls.add(new InspectorControl(panelW - LOCATE_W, HEADER + 8, LOCATE_W, tr("live.locate"),
                    () -> locate(deviceLocation(node)), true));
        }
        if (node.kind() == Kind.FOUNDRY) {
            var binding = snapshot.binding();
            boolean editable = snapshot.pending() == 0;
            controls.add(new InspectorControl(0, bottom() - 91, panelW,
                    tr("live.machine_input_face", tr("live.side." + binding.inputSide().getName())),
                    () -> send(Action.CYCLE_MACHINE_INPUT_SIDE), editable));
            controls.add(new InspectorControl(0, bottom() - 63, panelW,
                    tr("live.machine_output_face", tr("live.side." + binding.outputSide().getName())),
                    () -> send(Action.CYCLE_MACHINE_OUTPUT_SIDE), editable));
        }
        if (node.kind() == Kind.SOURCE) {
            int half = (panelW - 6) / 2;
            controls.add(new InspectorControl(0, bottom() - 114, panelW, tr("live.filter.toggle"),
                    () -> send(Action.FILTER_TOGGLE_MODE), true));
            controls.add(new InspectorControl(0, bottom() - 88, half, tr("live.filter.held_item"),
                    () -> send(Action.FILTER_ADD_HELD_ITEM), true));
            controls.add(new InspectorControl(panelW - half, bottom() - 88, half, tr("live.filter.held_mod"),
                    () -> send(Action.FILTER_ADD_HELD_MOD), true));
            controls.add(new InspectorControl(0, bottom() - 62, panelW, tr("live.filter.clear"),
                    () -> send(Action.FILTER_CLEAR), true));
        } else if (node.kind() == Kind.STORAGE && snapshot.target() != null) {
            controls.add(new InspectorControl(0, bottom() - 63, panelW,
                    tr("live.distribution.mode", tr("live.distribution." + id(snapshot.distribution()))),
                    () -> send(Action.CYCLE_TARGET_DISTRIBUTION), true));
        }
        var kind = groupKind(node);
        if (kind != null) {
            int faultWidth = Math.min(72, panelW / 2), membersWidth = panelW - faultWidth - 6;
            var groupFault = groupFaultLocation(kind);
            boolean members = snapshot.group(kind).members() > 0 && AutoUiClient.hasMemberInspector();
            if (members) {
                controls.add(new InspectorControl(0, bottom() - 35, groupFault == null ? panelW : membersWidth,
                        GroupMembersScreen.title(kind), () -> minecraft.setScreen(new GroupMembersScreen(this, theme, kind)), true));
            }
            if (groupFault != null) {
                controls.add(new InspectorControl(members ? panelW - faultWidth : 0, bottom() - 35, members ? faultWidth : panelW,
                        tr("live.locate_fault"), () -> locate(groupFault), true));
            }
        }
        return controls;
    }

    private LiveLineNetwork.RelayReading selectedRelay() {
        var node = graph.node(selected);
        return live != null && snapshot != null && node != null && node.kind() == Kind.RULE ? snapshot.relay() : null;
    }

    private void drawFooter(UiPainter p) {
        p.rect(0, bottom(), w, FOOTER, c(BACKGROUND));
        p.rect(0, bottom(), w, 1, c(LINE));
        p.dot(17, bottom() + 13, 3, c(ACCENT));
        p.text(tr(live == null ? "footer.demo" : "live.monitor_badge"), 28, bottom() + 8, c(ACCENT), true);
        var message = note != null && System.currentTimeMillis() < noteUntil ? note
                : tr(live == null ? "footer.controls" : "live.monitor_controls");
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

    private void button(UiPainter p, int x, int y, int bw, int bh, Component label, int color, double mx, double my) {
        boolean hover = inside(mx, my, x, y, bw, bh);
        p.frame(x, y, bw, bh, 5, hover ? color : c(LINE), hover ? c(HOVER) : c(SURFACE));
        int leading = Math.max(3, (bw - p.width(label, true)) / 2);
        p.textLine(label, x + leading, y + (bh - 10) / 2, bw - leading - 3, color, true);
    }

    private void icon(UiPainter p, Kind kind, int x, int y, int color) {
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
        }
    }

    @Override
    public boolean mouseClicked(double rawX, double rawY, int button) {
        double x = rawX / scale, y = rawY / scale;
        if (overviewOpen) {
            var lines = lineOverview();
            if (!inside(x, y, left + OVERVIEW_X, OVERVIEW_Y, OVERVIEW_W, overviewHeight(lines.size()))) {
                overviewOpen = false;
            } else if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
                for (int i = 0; i < lines.size(); i++) {
                    if (!overOverviewRow(x, y, i)) continue;
                    AutoUiClient.selectLine(lines.get(i).id());
                    overviewOpen = false;
                    break;
                }
            }
            return true;
        }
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
            if (live != null && inside(x, y, 12, HEADER + 34, left - 24, 23)) {
                toggleLiveTransfer();
                return true;
            }
            if (liveRecoverVisible() && inside(x, y, 12, HEADER + 63, left - 24, 23)) {
                send(Action.RECOVER);
                return true;
            }
            var relay = selectedRelay();
            if (relay != null) {
                int start = right + 14, panelW = w - right - 28, buttonWidth = (panelW - 8) / 2;
                if (inside(x, y, start, bottom() - 95, panelW, 23)) {
                    send(relay.compare() == ControlCompare.AT_MOST
                            ? Action.CONTROL_AT_LEAST : Action.CONTROL_AT_MOST);
                    return true;
                }
                if (inside(x, y, start, bottom() - 65, buttonWidth, 23)) {
                    if (relay.threshold() > 1) send(Action.LOWER_THRESHOLD);
                    return true;
                }
                if (inside(x, y, start + panelW - buttonWidth, bottom() - 65, buttonWidth, 23)) {
                    if (relay.threshold() < relay.maxThreshold()) send(Action.RAISE_THRESHOLD);
                    return true;
                }
                if (inside(x, y, start, bottom() - 35, panelW, 23)) {
                    send(Action.DISARM_RELAY);
                    return true;
                }
            }
            var node = graph.node(selected);
            if (live != null) {
                for (var control : inspectorControls(node, w - right - 28)) {
                    if (inside(x, y, right + 14 + control.x(), control.y(), control.width(), 22)) {
                        if (control.active()) control.action().run();
                        else hint(tr("live.side_edit_pending"));
                        return true;
                    }
                }
            }
            if (live == null && inside(x, y, right + 14, bottom() - 31, w - right - 28, 21) && graph.node(selected) != null) {
                deleteSelection();
                return true;
            }
            for (var kind : Kind.values()) {
                if (live != null || kind == Kind.FOUNDRY) break;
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
            var endpoint = portAt(x, y);
            if (live != null && cableStart != null) {
                var start = cableStart;
                cableStart = null;
                if (endpoint != null) {
                    if (start.equals(endpoint)) hint(tr("notice.cancelled"));
                    else connectLive(start, endpoint);
                    return true;
                }
            }
            cableStart = live == null || live.editable(endpoint) ? endpoint : null;
            cableDragged = false;
            if (cableStart != null) {
                selected = cableStart.nodeId();
                hint(tr(live == null ? "notice.drag"
                        : graph.type(cableStart) == Type.NUMBER ? "live.control_choose" : "live.route_choose"));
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
                if (live == null) {
                    graph.disconnect(edge);
                    cablePaths.remove(edge);
                    hint(tr("notice.disconnected"));
                    return true;
                }
                if (graph.type(edge.from()) == Type.ITEM) {
                    cableStart = null;
                    requestRoute(Route.DISCONNECTED);
                    return true;
                }
                if (graph.type(edge.from()) == Type.NUMBER) {
                    cableStart = null;
                    requestControlSource(ControlSource.NONE);
                    return true;
                }
            }
        }
        return super.mouseClicked(rawX, rawY, button);
    }

    @Override
    public boolean mouseDragged(double x, double y, int button, double dx, double dy) {
        if (overviewOpen) return true;
        if (button != dragButton) return super.mouseDragged(x, y, button, dx, dy);
        if (cableStart != null && (dx != 0 || dy != 0)) cableDragged = true;
        if (panning) view.pan(dx / scale, dy / scale);
        else if (dragging != null) moveDraggedNode(x, y);
        return true;
    }

    @Override
    public boolean mouseReleased(double rawX, double rawY, int button) {
        if (overviewOpen) return true;
        if (button != dragButton) return super.mouseReleased(rawX, rawY, button);
        if (dragging != null) moveDraggedNode(rawX, rawY);
        boolean keepCable = false;
        if (cableStart != null) {
            double x = rawX / scale, y = rawY / scale;
            var target = onCanvas(x, y) ? portAt(x, y) : null;
            if (live != null && button == GLFW.GLFW_MOUSE_BUTTON_MIDDLE) {
                keepCable = true;
            } else if (live != null && !cableDragged && cableStart.equals(target)) {
                keepCable = true;
            } else if (live != null && target != null && !cableStart.equals(target)) {
                connectLive(cableStart, target);
            } else if (live == null && target != null) {
                var start = graph.resolve(cableStart);
                var result = start.output() ? graph.connect(cableStart, target) : graph.connect(target, cableStart);
                hint(tr("notice." + id(result)));
            } else {
                hint(tr("notice.cancelled"));
            }
        }
        if (!keepCable) cableStart = null;
        panning = false;
        dragging = null;
        dragOffset = null;
        dragButton = -1;
        return true;
    }

    private void moveDraggedNode(double rawX, double rawY) {
        // A press and release can occur between two frames without a mouseDragged callback.
        var cursor = view.toGraph(rawX / scale - left, rawY / scale - top());
        dragging.move(cursor.x() - dragOffset.x(), cursor.y() - dragOffset.y());
        cablePaths.clear();
    }

    private void connectLive(PortRef first, PortRef second) {
        var route = live.routeFor(first, second);
        if (route != null) {
            requestRoute(route);
            return;
        }
        var control = live.controlSourceFor(first, second);
        if (control != null) {
            requestControlSource(control);
            return;
        }
        var firstType = graph.type(first);
        var secondType = graph.type(second);
        hint(tr(firstType == Type.NUMBER || secondType == Type.NUMBER
                ? "live.control_invalid" : "live.route_invalid"));
    }

    private void requestRoute(Route route) {
        send(switch (route) {
            case DIRECT -> Action.ROUTE_DIRECT;
            case FURNACE -> Action.ROUTE_FURNACE;
            case DISCONNECTED -> Action.ROUTE_DISCONNECT;
        });
        hint(tr("live.route_sent"));
    }

    private void requestControlSource(ControlSource source) {
        send(switch (source) {
            case NONE -> Action.CONTROL_NONE;
            case TARGET -> Action.CONTROL_TARGET;
            case SOURCE -> Action.CONTROL_SOURCE;
        });
        hint(tr("live.control_sent"));
    }

    private void send(Action action) {
        if (selection() != null) AutoUiClient.send(action, snapshot.lineId());
    }

    private void copyBlueprint() {
        var blueprint = WorkflowBlueprint.fromCanvas(live == null ? blueprintName : "AutoUI", graph, blueprintParams);
        var json = blueprint.toCompactJson();
        var result = WorkflowBlueprint.decode(json);
        if (!result.isSuccess()) {
            blueprintError(result);
            return;
        }
        minecraft.keyboardHandler.setClipboard(json);
        hint(tr("blueprint.copied"));
    }

    private void pasteBlueprint() {
        var result = WorkflowBlueprint.decode(minecraft.keyboardHandler.getClipboard());
        if (!result.isSuccess()) {
            blueprintError(result);
            return;
        }
        var imported = result.blueprint().toCanvasWithMapping();
        graph = imported.model();
        cablePaths.clear();
        blueprintParams = imported.nodeParams();
        blueprintName = result.blueprint().name();
        selected = -1;
        cancelGesture();
        fit();
        hint(tr("blueprint.imported", graph.nodes().size(), graph.edges().size()));
    }

    private void blueprintError(WorkflowBlueprint.DecodeResult result) {
        var error = result.errors().getFirst();
        hint(tr("blueprint.invalid", error.code().name(), error.path(), error.message()));
    }

    @Override
    public boolean mouseScrolled(double rawX, double rawY, double scrollX, double scrollY) {
        if (overviewOpen) return true;
        double x = rawX / scale, y = rawY / scale;
        if (!onCanvas(x, y)) return super.mouseScrolled(rawX, rawY, scrollX, scrollY);
        view.zoomAt(x - left, y - top(), Math.pow(1.15, scrollY));
        return true;
    }

    @Override
    public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (overviewOpen) {
            if (key == GLFW.GLFW_KEY_ESCAPE) overviewOpen = false;
            return true;
        }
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
            case GLFW.GLFW_KEY_SPACE -> {
                if (live == null) yield super.keyPressed(key, scanCode, modifiers);
                if (!spaceHeld) toggleLiveTransfer();
                spaceHeld = true;
                yield true;
            }
            case GLFW.GLFW_KEY_L -> {
                if (live == null) yield super.keyPressed(key, scanCode, modifiers);
                locateSelection();
                yield true;
            }
            default -> super.keyPressed(key, scanCode, modifiers);
        };
    }

    @Override
    public boolean keyReleased(int key, int scanCode, int modifiers) {
        if (key == GLFW.GLFW_KEY_SPACE && live != null) {
            spaceHeld = false;
            return true;
        }
        return overviewOpen || super.keyReleased(key, scanCode, modifiers);
    }

    private void switchTheme() {
        theme = themes.get((themes.indexOf(theme) + 1) % themes.size());
        preferredTheme = theme.id();
        UiTheme.savePreference(preferredTheme);
        hint(tr("notice.theme"));
    }

    private void deleteSelection() {
        if (live != null || graph.node(selected) == null) return;
        graph.remove(selected);
        cablePaths.clear();
        selected = -1;
        hint(tr("notice.removed"));
    }

    private void autoLayout() {
        cancelGesture();
        CanvasLayout.arrange(graph, NODE_W, nodeHeight());
        cablePaths.clear();
        fit();
        saveLayout(canvasW(), canvasH());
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
        var center = screenPoint(new Point(node.x() + NODE_W / 2.0, node.y() + nodeHeight() / 2.0));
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
            y1 = Math.max(y1, n.y() + nodeHeight());
        }
        view.fit(x0, y0, x1, y1, canvasW(), canvasH());
    }

    private void focusFault() {
        for (var node : graph.nodes()) {
            if (!fault(node)) continue;
            selected = node.id();
            centerOn(node);
            hint(tr(live == null ? "notice.found" : "live.found_issue"));
            return;
        }
        hint(tr("notice.no_faults"));
    }

    private void centerOn(Node node) {
        var center = view.toScreen(node.x() + NODE_W / 2.0, node.y() + nodeHeight() / 2.0);
        view.pan(canvasW() / 2.0 - center.x(), canvasH() / 2.0 - center.y());
    }

    private void locateSelection() {
        var node = graph.node(selected);
        if (node != null) {
            locate(deviceLocation(node));
            return;
        }
        var faults = new LinkedHashMap<BlockPos, DeviceLocation>();
        for (var candidate : graph.nodes()) {
            if (!faultOnNode(candidate)) continue;
            var target = deviceLocation(candidate);
            if (target != null) faults.put(target.pos(), target);
        }
        for (var kind : GroupKind.values()) {
            var groupFault = groupFaultLocation(kind);
            if (groupFault != null) faults.putIfAbsent(groupFault.pos(), groupFault);
        }
        if (faults.isEmpty()) hint(tr("notice.no_faults"));
        else locateCurrentLine(List.copyOf(faults.values()));
    }

    private void locate(DeviceLocation location) {
        if (location == null) hint(tr("live.unbound"));
        else locateCurrentLine(List.of(location));
    }

    private void locateCurrentLine(List<DeviceLocation> locations) {
        var current = LiveLineNetwork.snapshot();
        if (snapshot != null && current != null && Objects.equals(snapshot.lineId(), current.lineId())) {
            AutoUiClient.locateBlocks(locations);
        }
    }

    private DeviceLocation deviceLocation(Node node) {
        var pos = livePosition(node);
        if (pos == null) return null;
        var kind = faultOnNode(node) ? HighlightTarget.Kind.FAULT : switch (node.kind()) {
            case SOURCE -> HighlightTarget.Kind.SOURCE;
            case STORAGE -> HighlightTarget.Kind.TARGET;
            case RULE -> HighlightTarget.Kind.RELAY;
            default -> HighlightTarget.Kind.MACHINE;
        };
        return new DeviceLocation(pos, kind, nodeName(node));
    }

    private static GroupKind groupKind(Node node) {
        return switch (node.kind()) {
            case SOURCE -> GroupKind.SOURCE;
            case FOUNDRY -> GroupKind.MACHINE;
            case STORAGE -> GroupKind.TARGET;
            default -> null;
        };
    }

    private GroupReading groupReading(Node node) {
        var kind = groupKind(node);
        return snapshot == null || kind == null ? null : snapshot.group(kind);
    }

    private DeviceLocation groupFaultLocation(GroupKind kind) {
        if (snapshot == null || snapshot.group(kind).lastFault() == null) return null;
        return new DeviceLocation(snapshot.group(kind).lastFault(), HighlightTarget.Kind.FAULT, GroupMembersScreen.memberLabel(kind));
    }

    private Component groupFaultMessage(GroupReading group) {
        var pos = group.lastFault();
        return tr("live.group_fault", pos.getX(), pos.getY(), pos.getZ(), tr("live.device.short." + id(group.fault())));
    }

    private void drawMachineTitle(UiPainter p, int x, int y, int width) {
        var name = LiveLineScreen.enrichment(snapshot) ? tr("live.enrichment_short") : LiveLineScreen.machineName(snapshot);
        int count = snapshot == null ? 0 : snapshot.machineGroup().members();
        LiveLineScreen.drawCountedTitle(p, name, count, x, y, width, c(TEXT));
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
        return inside(x, y, pos.x(), pos.y(), NODE_W * view.zoom(), nodeHeight() * view.zoom());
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
        return new Bounds(node.x(), node.y(), node.x() + NODE_W, node.y() + nodeHeight());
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
    private boolean blocked(Edge edge) {
        return graph.type(edge.from()) == Type.ITEM && fault(graph.node(edge.to().nodeId()));
    }
    private int countFaults() {
        int total = 0;
        for (var node : graph.nodes()) if (fault(node)) total++;
        return total;
    }
    private void hint(Component message) { note = message; noteUntil = System.currentTimeMillis() + 5000; }
    private Component nodeName(Node node) {
        if (live == null) {
            if (node.kind() == Kind.FOUNDRY) return tr("kind.machine");
            return tr((node.sample() ? "demo." : "kind.") + id(node.kind()));
        }
        if (node.kind() == Kind.FOUNDRY) return LiveLineScreen.machineName(snapshot);
        var group = groupReading(node);
        if (group != null && group.members() > 1) {
            return tr(node.kind() == Kind.SOURCE ? "live.input_group" : "live.output_group", group.members());
        }
        return tr("live." + switch (node.kind()) {
            case SOURCE -> "input";
            case RULE -> "relay_node";
            default -> "output";
        });
    }

    private LiveLineNetwork.Result liveResult(Node node) {
        if (snapshot == null) return new LiveLineNetwork.Result(LiveLineNetwork.Status.WAITING, 0);
        return switch (node.kind()) {
            case SOURCE -> snapshot.route() == Route.FURNACE ? snapshot.feed() : snapshot.output();
            case FOUNDRY -> snapshot.route() == Route.FURNACE ? snapshot.feed()
                    : new LiveLineNetwork.Result(LiveLineNetwork.Status.PAUSED, 0);
            default -> snapshot.output();
        };
    }

    private boolean fault(Node node) {
        var group = groupReading(node);
        return faultOnNode(node) || group != null && group.lastFault() != null;
    }

    private boolean faultOnNode(Node node) {
        if (live == null) return node.status() == Status.BLOCKED;
        if (availability(node).fault()) return true;
        if (node.kind() == Kind.RULE) {
            var relay = snapshot == null ? null : snapshot.relay();
            return relay != null && relay.source() != ControlSource.NONE && !relay.hasReading();
        }
        if (node.kind() == Kind.FOUNDRY && snapshot != null && snapshot.route() != Route.FURNACE) return false;
        var reason = liveResult(node).status();
        if (node.kind() == Kind.SOURCE) {
            return reason == LiveLineNetwork.Status.REJECTED || reason == LiveLineNetwork.Status.EMPTY
                    && snapshot != null && (snapshot.route() != Route.FURNACE || !snapshot.lit());
        }
        return reason == LiveLineNetwork.Status.BLOCKED || reason == LiveLineNetwork.Status.REJECTED;
    }

    private LiveLineNetwork.Availability availability(Node node) {
        if (snapshot == null) return LiveLineNetwork.Availability.UNKNOWN;
        return switch (node.kind()) {
            case SOURCE -> snapshot.devices().source();
            case FOUNDRY -> snapshot.devices().machine();
            case STORAGE -> snapshot.devices().target();
            default -> LiveLineNetwork.Availability.UNKNOWN;
        };
    }

    private int nodeColor(Node node) {
        if (live == null) return stateColor(node.status());
        if (fault(node)) return c(ALERT);
        if (snapshot != null && node.kind() == Kind.RULE && snapshot.relay() != null && snapshot.relay().powered()) {
            return c(SIGNAL);
        }
        return liveResult(node).status() == LiveLineNetwork.Status.MOVED ? c(ACCENT) : c(MUTED);
    }

    private Component nodeShortStatus(Node node) {
        if (live == null) return tr("state." + id(node.status()));
        if (node.kind() == Kind.FOUNDRY && snapshot != null && snapshot.machineGroup().members() > 1) {
            return LiveLineScreen.machineState(snapshot);
        }
        var availability = availability(node);
        if (availability.fault()) return tr("live.device.short." + id(availability));
        if (snapshot != null) {
            if (node.kind() == Kind.FOUNDRY) return LiveLineScreen.machineState(snapshot);
            if (node.kind() == Kind.RULE && snapshot.relay() != null) {
                var relay = snapshot.relay();
                if (relay.source() == ControlSource.NONE) return tr("live.relay_unwired_short");
                if (!relay.hasReading()) return tr("live.relay_unknown_short");
                return tr("live.signal_value", relay.powered() ? 15 : 0);
            }
        }
        return tr("live.short." + id(liveResult(node).status()));
    }

    private Component liveLocation(Node node) {
        var pos = livePosition(node);
        return pos == null ? tr("live.unbound") : tr("live.machine_position", pos.getX(), pos.getY(), pos.getZ());
    }

    private BlockPos livePosition(Node node) {
        if (snapshot == null) return null;
        return switch (node.kind()) {
            case SOURCE -> snapshot.source() == null ? null : snapshot.source().pos();
            case STORAGE -> snapshot.target() == null ? null : snapshot.target().pos();
            case FOUNDRY -> snapshot.machine();
            case RULE -> snapshot.relay() == null ? null : snapshot.relay().relayPos();
            default -> null;
        };
    }

    private Component liveDiagnostic(Node node) {
        if (snapshot == null) return tr("live.status.connecting");
        var availability = availability(node);
        if (availability.fault()) return tr("live.device.detail." + id(availability));
        if (node.kind() == Kind.RULE && snapshot.relay() != null) {
            var relay = snapshot.relay();
            String op = LiveLineScreen.compareSymbol(relay.compare());
            if (relay.source() == ControlSource.NONE) {
                return tr("live.relay_detail.unwired", op, relay.threshold());
            }
            var sourceLabel = LiveLineScreen.controlSourceName(relay.source());
            if (!relay.hasReading()) {
                return tr("live.relay_detail.unknown", sourceLabel, op, relay.threshold());
            }
            return tr("live.relay_detail.active", sourceLabel, LiveLineScreen.relaySlots(relay), op, relay.threshold(),
                    relay.powered() ? 15 : 0);
        }
        var result = liveResult(node);
        if (node.kind() == Kind.FOUNDRY && snapshot.route() != Route.FURNACE) return tr("live.furnace_bypassed");
        if (node.kind() == Kind.STORAGE && snapshot.route() == Route.FURNACE && result.status() == LiveLineNetwork.Status.EMPTY) {
            return tr("live.no_product");
        }
        return tr("live.status." + id(result.status()), result.moved());
    }
    private int kindColor(Kind kind) {
        return switch (kind) {
            case SOURCE, STORAGE -> c(ITEM);
            case MACHINE, FOUNDRY -> c(ACCENT);
            case WATCH -> c(NUMBER);
            case RULE -> c(SIGNAL);
        };
    }
    private int typeColor(Type type) {
        return switch (type) { case ITEM -> c(ITEM); case NUMBER -> c(NUMBER); case SIGNAL -> c(SIGNAL); };
    }
    private int stateColor(Status status) {
        return switch (status) {
            case BLOCKED -> c(ALERT);
            case WORKING, READY -> c(ACCENT);
            case IDLE -> c(MUTED);
        };
    }
    private static String group(Kind kind) {
        return switch (kind) {
            case SOURCE, STORAGE -> "logistics";
            case MACHINE, FOUNDRY -> "processing";
            case WATCH -> "telemetry";
            case RULE -> "control";
        };
    }
    private int c(UiTheme.Color color) { return theme.get(color); }
    private int themeX() { return w - 47 - THEME_W; }
    private static int alpha(int color, int alpha) { return color & 0xffffff | alpha << 24; }
    private static Component tr(String key, Object... args) { return Component.translatable("autoui." + key, args); }
    private static String id(Enum<?> value) { return value.name().toLowerCase(Locale.ROOT); }
    private int libraryY(Kind kind) { return HEADER + 51 + kind.ordinal() * 46; }
    private int top() { return HEADER + TOOLBAR; }
    private int bottom() { return h - FOOTER; }
    private int canvasW() { return right - left; }
    private int canvasH() { return bottom() - top(); }
    private boolean onCanvas(double x, double y) { return inside(x, y, left, top(), canvasW(), canvasH()); }
    private static double modulo(double n, double modulo) { return (n % modulo + modulo) % modulo; }
    private static boolean inside(double x, double y, double left, double top, double width, double height) {
        return x >= left && y >= top && x < left + width && y < top + height;
    }
}
