package dev.autoui.client.dag;

import dev.autoui.canvas.CanvasCable;
import dev.autoui.client.AutoUiClient;
import dev.autoui.client.UiPainter;
import dev.autoui.client.UiTheme;
import dev.autoui.client.dag.DagEditor.Mode;
import dev.autoui.client.dag.DagLayout.Rect;
import dev.autoui.logistics.DagNetwork;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import net.minecraft.Util;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.neoforged.neoforge.network.PacketDistributor;
import org.lwjgl.glfw.GLFW;

import java.util.EnumMap;
import java.util.List;
import java.util.function.Consumer;

import static dev.autoui.client.UiTheme.Color.*;

public final class DagScreen extends Screen {
    private static final int READ_INTERVAL = 12, RESPONSE_TICKS = 50, NOTICE_TICKS = 90;
    private final Screen parent;
    private final Component lineName;
    private final DagEditor editor;
    private final KeyMapping opener;
    private final Consumer<DagScreen> worldAim;
    private final EnumMap<Op, Control> edits = new EnumMap<>(Op.class);
    private ClientLevel level;
    private List<UiTheme> themes;
    private UiTheme theme;
    private DagLayout layout;
    private Control aim, connect, themeButton, bindRelay, prevEdge, nextEdge, locate;
    private Op pending;
    private String notice;
    private int scroll, ticks, nextRead, responseAt, noticeUntil, lastSnapshotTick;
    private boolean awaitingSnapshot;

    private int requestedEdge;

    public DagScreen(Screen parent, LineSelection line, KeyMapping opener, Consumer<DagScreen> worldAim, int requestedEdge) {
        super(t("title"));
        this.parent = parent;
        this.lineName = Component.literal(line.name());
        this.editor = new DagEditor(line.id());
        this.opener = opener;
        this.worldAim = worldAim;
        this.requestedEdge = requestedEdge;
    }

    @Override public void added() {
        awaitingSnapshot = true;
        pending = null;
        nextRead = ticks;
        DagNetwork.takeReply();
        AutoUiClient.send(Action.SYNC);
    }

    @Override protected void init() {
        if (level == null) level = minecraft.level;
        themes = UiTheme.available(minecraft.getResourceManager());
        String preferred = UiTheme.preferred();
        theme = themes.stream().filter(option -> option.id().equals(preferred)).findFirst().orElse(themes.getFirst());
        layout = DagLayout.create(DagLayout.frame(width, height), editor.snapshot());
        scroll = Math.min(scroll, layout.maxScroll());
        edits.clear();
        var top = layout.frame().toolbarControls();
        aim = control(top.get(0), t("aim"), () -> worldAim.accept(this));
        aim.crosshair = true;
        aim.setTooltip(Tooltip.create(t("aim_tooltip", opener.getTranslatedKeyMessage())));
        edit(top.get(1), "add_node", Op.ADD_NODE);
        edits.get(Op.ADD_NODE).setTooltip(Tooltip.create(t("add_node_tooltip")));
        connect = control(top.get(2), t("connect"), () -> pick(Mode.EDGE_TARGET));
        edit(top.get(3), "quick_connect", Op.QUICK_CONNECT);
        refreshQuickTooltip();
        edit(top.get(4), "start", Op.TOGGLE_LINE);
        themeButton = control(top.get(5), themeName(), this::cycleTheme);
        themeButton.setTooltip(Tooltip.create(Component.translatable("autoui.theme.button", themeName())));
        control(top.get(6), t("back"), this::onClose);

        var p = layout.frame().inspector();
        prevEdge = control(new Rect(p.right() - 46, p.y() + 4, 18, 15), Component.literal("<"), () -> cycleEdge(-1));
        prevEdge.setTooltip(Tooltip.create(t("previous_edge")));
        nextEdge = control(new Rect(p.right() - 24, p.y() + 4, 18, 15), Component.literal(">"), () -> cycleEdge(1));
        nextEdge.setTooltip(Tooltip.create(t("next_edge")));
        var filters = layout.frame().inspectorRow(94);
        edit(filters.get(0), "set_held", Op.SET_HELD);
        edits.get(Op.SET_HELD).setTooltip(Tooltip.create(t("set_held_tooltip")));
        edit(filters.get(1), "clear_filter", Op.CLEAR_FILTER);
        edits.get(Op.CLEAR_FILTER).setTooltip(Tooltip.create(t("clear_filter_tooltip")));
        var relays = layout.frame().inspectorRow(114);
        bindRelay = control(relays.get(0), t("bind_relay"), () -> pick(Mode.RELAY_TARGET));
        bindRelay.setTooltip(Tooltip.create(t("bind_relay_tooltip")));
        edit(relays.get(1), "clear_relay", Op.CLEAR_RELAY);
        edits.get(Op.CLEAR_RELAY).setTooltip(Tooltip.create(t("clear_relay_tooltip")));
        var actions = layout.frame().inspectorRow(134);
        edit(actions.get(0), "pause_edge", Op.TOGGLE_EDGE);
        edit(actions.get(1), "remove", Op.REMOVE_EDGE);
        edit(new Rect(p.x() + 6, p.y() + 134, p.width() - 12, 17), "remove_node", Op.REMOVE_NODE);
        locate = control(new Rect(p.x() + 6, p.y() + 114, p.width() - 12, 17),
                Component.translatable("autoui.live.locate"), this::locateNode);
        updateControls();
    }

    private Control control(Rect box, Component label, Runnable press) {
        return addRenderableWidget(new Control(box, label, press));
    }

    private void edit(Rect box, String label, Op op) {
        edits.put(op, control(box, t(label), () -> send(editor.request(op))));
    }

    private boolean currentLine() {
        var live = LiveLineNetwork.snapshot();
        return level == minecraft.level && (live == null || editor.expectedLine().equals(live.lineId()));
    }

    private Snapshot liveState() {
        var live = LiveLineNetwork.snapshot();
        return live != null && level == minecraft.level && editor.expectedLine().equals(live.lineId()) ? live : null;
    }

    private boolean canRequest() { return pending == null && AutoUiClient.hasDag() && currentLine(); }

    private boolean ready() { return !awaitingSnapshot && canRequest(); }

    private void send(Request request) {
        if (request == null || !(request.op() == Op.READ ? canRequest() : ready())) return;
        pending = request.op();
        responseAt = ticks + RESPONSE_TICKS;
        PacketDistributor.sendToServer(request);
        updateControls();
    }

    @Override
    public void tick() {
        ticks++;
        if (ticks % 20 == 0 && currentLine()) AutoUiClient.send(Action.SYNC);
        var reply = DagNetwork.takeReply();
        if (!currentLine()) {
            if (editor.snapshot() != null) {
                editor.invalidate("stale");
                refreshLayout();
            }
            pending = null;
        } else if (reply != null) {
            var old = editor.snapshot();
            editor.receive(reply);
            var snapshot = editor.snapshot();
            if (snapshot != null && editor.expectedLine().equals(reply.lineId())) {
                awaitingSnapshot = false;
                lastSnapshotTick = ticks;
                if (requestedEdge >= 0) {
                    editor.selectEdge(requestedEdge);
                    requestedEdge = -1;
                }
            }
            refreshQuickTooltip();
            if (!sameLayout(old, snapshot)) refreshLayout();
            if (pending != null && pending != Op.READ) {
                var diagnostic = editor.diagnostic();
                notice = "held".equals(diagnostic) ? "pending"
                        : pending == Op.QUICK_CONNECT && "ok".equals(diagnostic) ? "quick_connected" : diagnostic;
                noticeUntil = ticks + NOTICE_TICKS;
                AutoUiClient.send(Action.SYNC);
            }
            pending = null;
            nextRead = ticks + READ_INTERVAL;
        } else if (pending != null && ticks >= responseAt) {
            notice = "timeout";
            noticeUntil = ticks + NOTICE_TICKS;
            pending = null;
            nextRead = ticks + READ_INTERVAL;
        }
        if (ticks >= nextRead && pending == null) send(editor.request(Op.READ));
        updateControls();
    }

    private static boolean sameLayout(DagNetwork.Reply old, DagNetwork.Reply next) {
        if (old == null || next == null) return old == next;
        if (!old.nodes().equals(next.nodes()) || old.edges().size() != next.edges().size()) return false;
        for (int i = 0; i < old.edges().size(); i++) {
            var a = old.edges().get(i);
            var b = next.edges().get(i);
            if (a.id() != b.id() || a.from() != b.from() || a.to() != b.to()) return false;
        }
        return true;
    }

    private void refreshLayout() {
        layout = DagLayout.create(layout.frame(), editor.snapshot());
        scroll = Math.min(scroll, layout.maxScroll());
    }

    private void updateControls() {
        var snapshot = editor.snapshot();
        var edge = editor.edge();
        var node = editor.node();
        var live = liveState();
        boolean ready = ready();
        for (var entry : edits.entrySet()) entry.getValue().active = ready && editor.request(entry.getKey()) != null;
        for (var op : List.of(Op.SET_HELD, Op.CLEAR_FILTER, Op.CLEAR_RELAY, Op.TOGGLE_EDGE, Op.REMOVE_EDGE)) {
            edits.get(op).visible = edge != null;
        }
        edits.get(Op.REMOVE_NODE).visible = node != null;
        var run = edits.get(Op.TOGGLE_LINE);
        boolean running = snapshot != null && snapshot.running();
        boolean canStop = live != null ? live.canStop() : running;
        run.setMessage(t(canStop ? "stop" : "start"));
        run.active &= canStop || live != null && live.runnable();
        run.setTooltip(!running && live != null && live.blockingReason() != BlockingReason.NONE
                ? Tooltip.create(AutoUiClient.blockingText(live.blockingReason())) : null);
        edits.get(Op.TOGGLE_EDGE).setMessage(t(edge != null && edge.enabled() ? "pause_edge" : "enable_edge"));
        aim.active = AutoUiClient.hasDag() && currentLine() && (pending == null || pending == Op.READ);
        connect.active = ready && editor.canBegin(Mode.EDGE_TARGET);
        bindRelay.active = ready && editor.canBegin(Mode.RELAY_TARGET);
        bindRelay.visible = edge != null;
        prevEdge.active = nextEdge.active = snapshot != null && !snapshot.edges().isEmpty();
        locate.visible = node != null;
        locate.active = locate.visible && node.pos() != null && live != null;
    }

    private void refreshQuickTooltip() {
        var tip = t("quick_tooltip");
        if (editor.request(Op.QUICK_CONNECT) != null) {
            var nodes = editor.snapshot().nodes().stream().sorted(java.util.Comparator.comparingInt(NodeView::id)).toList();
            for (var node : nodes) tip.append("\n").append(t("node_tooltip", node.id(), nodeName(node)));
        }
        edits.get(Op.QUICK_CONNECT).setTooltip(Tooltip.create(tip));
    }

    private void locateNode() {
        var node = editor.node();
        var live = liveState();
        if (node != null && live != null) {
            AutoUiClient.locateGraphNode(editor.expectedLine(), node, node.id() == live.blockedNode());
        }
    }

    private void pick(Mode mode) {
        if (!ready()) return;
        if (editor.mode() == mode) editor.cancel();
        else editor.begin(mode);
        updateControls();
    }

    private void cycleEdge(int step) {
        editor.cycleEdge(step);
        updateControls();
    }

    private void cycleTheme() {
        theme = themes.get((themes.indexOf(theme) + 1) % themes.size());
        UiTheme.savePreference(theme.id());
        var name = themeName();
        themeButton.setMessage(name);
        themeButton.setTooltip(Tooltip.create(Component.translatable("autoui.theme.button", name)));
    }

    private Component themeName() {
        String key = "theme." + theme.id();
        return I18n.exists("autoui.dag." + key) ? t(key) : theme.name();
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void onClose() { minecraft.setScreen(level == minecraft.level ? parent : null); }
    @Override public void renderBackground(GuiGraphics g, int x, int y, float delta) {}

    @Override
    public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (key == GLFW.GLFW_KEY_ESCAPE && editor.cancel()) return true;
        if (opener.matches(key, scanCode)) {
            onClose();
            return true;
        }
        return super.keyPressed(key, scanCode, modifiers);
    }

    @Override
    public boolean mouseClicked(double x, double y, int button) {
        if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT && layout.frame().graph().contains(x, y)) {
            int node = layout.nodeAt(x, y, scroll);
            int edge = layout.edgeAt(x, y, scroll);
            if (node >= 0) {
                if (editor.mode() == Mode.SELECT || ready()) send(editor.pickNode(node));
            } else if (edge >= 0) {
                editor.selectEdge(edge);
            } else {
                editor.deselect();
            }
            updateControls();
            return true;
        }
        return super.mouseClicked(x, y, button);
    }

    @Override
    public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        if (layout.frame().graph().contains(x, y) && layout.maxScroll() > 0) {
            scroll = Math.clamp(scroll - (int) Math.round(vertical * 24), 0, layout.maxScroll());
            return true;
        }
        return super.mouseScrolled(x, y, horizontal, vertical);
    }

    @Override
    public void render(GuiGraphics g, int x, int y, float delta) {
        var p = new UiPainter(g, font);
        p.rect(0, 0, width, height, c(BACKGROUND));
        p.textLine(getTitle(), 8, 9, 103, c(ACCENT), true);
        p.textLine(lineName, 115, 9, width - 123, c(TEXT), true);
        drawGraph(g, p, x, y);
        var tip = drawInspector(p, x, y);
        var footer = layout.frame().footer();
        var status = status();
        p.textLine(t("status." + status), footer.x(), footer.y(), footer.width(), c(statusColor(status)), false);
        super.render(g, x, y, delta);
        if (tip != null) g.renderTooltip(font, font.split(tip, 220), x, y);
        else if ((tip = graphTooltip(x, y)) != null) {
            var board = layout.frame().board();
            g.renderTooltip(font, font.split(tip, board.width() - 12), (sw, sh, mx, my, w, h) ->
                    new org.joml.Vector2i(Math.clamp(mx + 8, board.x() + 4, Math.max(board.x() + 4, board.right() - w - 5)),
                            Math.clamp(my - h - 8, 5, Math.max(5, sh - h - 5))), x, y);
        }
    }

    private String status() {
        if (!AutoUiClient.hasDag()) return "unavailable";
        if (!currentLine()) return "stale";
        if (pending != null && pending != Op.READ) return "applying";
        if (notice != null && !"ok".equals(notice) && ticks < noticeUntil) return checkedStatus(notice);
        var diagnostic = editor.diagnostic();
        if (!"ok".equals(diagnostic)) return checkedStatus(diagnostic);
        var snapshot = editor.snapshot();
        if (awaitingSnapshot || snapshot == null) return "connecting";
        var live = liveState();
        return switch (editor.mode()) {
            case EDGE_TARGET -> "edge_target";
            case RELAY_TARGET -> "relay_target";
            case SELECT -> live != null && live.resumePending() ? "resume_pending"
                    : snapshot.running() ? "running" : "paused";
        };
    }

    private void drawGraph(GuiGraphics g, UiPainter p, int x, int y) {
        var board = layout.frame().board();
        var graph = layout.frame().graph();
        p.frame(board.x(), board.y(), board.width(), board.height(), 4, c(LINE), c(CANVAS));
        p.rect(graph.x(), graph.y() - 1, graph.width(), 1, c(LINE));
        if (layout.layers() == 0) {
            p.textLine(t("empty"), graph.x() + 8, graph.y() + 10, graph.width() - 16, c(MUTED), false);
            return;
        }
        for (int layer = 0; layer < layout.layers(); layer++) {
            int center = layout.columnX(layer);
            var title = t("layer", layer + 1);
            int labelWidth = p.width(title, false);
            p.textLine(title, center - labelWidth / 2, board.y() + 6, labelWidth, c(MUTED), false);
            p.rect(center, graph.y(), 1, graph.height(), c(GRID));
        }
        int hoveredNode = layout.nodeAt(x, y, scroll);
        int hoveredEdge = hoveredNode < 0 ? layout.edgeAt(x, y, scroll) : -1;
        int selectedEdge = editor.edge() == null ? -1 : editor.edge().id();
        g.enableScissor(graph.x(), graph.y(), graph.right(), graph.bottom());
        g.pose().pushPose();
        g.pose().translate(0, -scroll, 0);
        try {
            for (var wire : layout.wires()) if (wire.id() != selectedEdge) drawWire(p, wire, false, wire.id() == hoveredEdge);
            for (var wire : layout.wires()) if (wire.id() == selectedEdge) drawWire(p, wire, true, false);
            for (var node : layout.nodes()) drawNode(g, p, node, node.id() == hoveredNode);
        } finally {
            g.pose().popPose();
            g.disableScissor();
        }
        if (layout.maxScroll() > 0) {
            int thumb = Math.max(10, graph.height() * graph.height() / (graph.height() + layout.maxScroll()));
            int offset = (graph.height() - thumb) * scroll / layout.maxScroll();
            p.rect(graph.right() - 3, graph.y() + offset, 2, thumb, c(MUTED));
        }
    }

    private void drawWire(UiPainter p, DagLayout.Wire wire, boolean selected, boolean hover) {
        var edge = editor.edge(wire.id());
        var live = liveState();
        boolean blocked = live != null && live.blockedEdge() == edge.id();
        int color = c(blocked ? ALERT : selected ? NUMBER : hover ? TEXT : edge.enabled() ? statusColor(edge.state()) : MUTED);
        p.path(wire.path(), selected ? 2.8 : 1.4, color, false);
        p.path(wire.arrow(), selected ? 1.9 : 1.35, color, false);
        if (editor.flowing(edge.id(), !awaitingSnapshot && ticks - lastSnapshotTick <= 2 * READ_INTERVAL + 8)) {
            double phase = ((Util.getMillis() + wire.id() * 97L) % 850) / 850.0;
            p.pulse(CanvasCable.pointAt(wire.path(), phase), (c(ITEM) & 0x00ffffff) | 0x58000000, c(ITEM));
        }
    }

    private void drawNode(GuiGraphics g, UiPainter p, DagLayout.Node node, boolean hover) {
        var view = editor.node(node.id());
        var box = node.box();
        boolean selected = editor.node() != null && node.id() == editor.node().id();
        var live = liveState();
        boolean blocked = live != null && live.blockedNode() == node.id();
        p.frame(box.x(), box.y(), box.width(), box.height(), 4, c(blocked ? ALERT : selected ? ACCENT : hover ? NUMBER : LINE),
                c(selected || hover ? HOVER : SURFACE));
        var id = Component.literal((box.width() < 23 ? "" : "#") + node.id());
        int idColor = c(DagEditor.isRelay(view) ? SIGNAL : NUMBER);
        var blockId = view.block();
        var item = blockId != null && BuiltInRegistries.BLOCK.containsKey(blockId)
                ? BuiltInRegistries.BLOCK.get(blockId).asItem().getDefaultInstance() : ItemStack.EMPTY;
        int inset = box.width() >= 62 && !item.isEmpty() ? 23 : 5;
        var name = nodeName(view);
        if (box.width() < 43 || !item.isEmpty() && p.width(name, false) > box.width() - inset - 4) {
            if (!item.isEmpty()) {
                g.pose().pushPose();
                g.pose().translate(box.x() + box.width() / 2 - 5, box.y() + 2, 0);
                g.pose().scale(0.625f, 0.625f, 1);
                try {
                    g.renderItem(item, 0, 0);
                } finally {
                    g.pose().popPose();
                }
            }
            p.textLine(id, box.x() + Math.max(1, (box.width() - p.width(id, true)) / 2),
                    box.y() + (item.isEmpty() ? 8 : 13),
                    box.width() - 2, idColor, true);
            return;
        }
        if (inset == 23) {
            g.renderItem(item, box.x() + 4, box.y() + 4);
        }
        p.textLine(id, box.x() + inset, box.y() + 3, box.width() - inset - 4, idColor, true);
        p.textLine(name, box.x() + inset, box.y() + 13, box.width() - inset - 4, c(TEXT), false);
    }

    private Component drawInspector(UiPainter p, int mouseX, int mouseY) {
        var box = layout.frame().inspector();
        int x = box.x() + 8, y = box.y(), room = box.width() - 16;
        p.frame(box.x(), y, box.width(), box.height(), 4, c(LINE), c(PANEL));
        p.textLine(t("inspector"), x, y + 7, room - 41, c(ACCENT), true);
        var edge = editor.edge();
        var node = editor.node();
        if (edge != null) {
            p.textLine(t("edge_title", edge.id(), edge.from(), edge.to()), x, y + 26, room, c(NUMBER), true);
            p.textLine(t("status." + checkedStatus(edge.state())), x, y + 40, room, c(statusColor(edge.state())), true);
            p.textLine(t("transfer", edge.moved()), x, y + 54, room, c(TEXT), false);
            var filter = filter(edge);
            p.textLine(filter, x, y + 68, room, c(ITEM), false);
            var relay = editor.node(edge.relay());
            p.textLine(relay == null ? t("relay_none") : t("relay", relay.id(), nodeName(relay)),
                    x, y + 81, room, c(relay == null ? MUTED : SIGNAL), false);
            if (mouseX >= x && mouseX < x + room && mouseY >= y + 67 && mouseY < y + 80 && !edge.allow().isEmpty()) {
                var all = t("filter_count", edge.allow().size());
                for (var item : edge.allow()) {
                    var label = itemName(item);
                    all.append("\n").append(font.width(label) <= 210 ? label
                            : Component.literal(font.plainSubstrByWidth(label.getString(), 200) + "..."));
                }
                return all;
            }
        } else if (node != null) {
            p.textLine(t("node_title", node.id()), x, y + 26, room, c(NUMBER), true);
            p.textLine(nodeName(node), x, y + 40, room, c(TEXT), false);
            var edges = editor.snapshot().edges();
            p.textLine(t("node_links", edges.stream().filter(e -> e.to() == node.id()).count(),
                    edges.stream().filter(e -> e.from() == node.id()).count()), x, y + 54, room, c(MUTED), false);
            var pos = node.pos();
            if (pos != null) {
                p.textLine(Component.translatable("autoui.live.machine_position", pos.getX(), pos.getY(), pos.getZ()),
                        x, y + 68, room, c(MUTED), false);
            }
            if (!DagEditor.isRelay(node)) {
                p.textLine(t("faces", side(node.input()), side(node.output())), x, y + 82, room, c(TEXT), false);
            }
        } else {
            p.textLine(t("no_selection"), x, y + 26, room, c(MUTED), false);
            if (minecraft.level != null && minecraft.hitResult instanceof BlockHitResult hit
                    && hit.getType() == HitResult.Type.BLOCK && minecraft.level.hasChunkAt(hit.getBlockPos())) {
                p.textLine(t("world_target"), x, y + 48, room, c(MUTED), false);
                p.textLine(minecraft.level.getBlockState(hit.getBlockPos()).getBlock().getName(),
                        x, y + 62, room, c(TEXT), true);
                p.textLine(Component.translatable("autoui.live.side." + hit.getDirection().getName()),
                        x, y + 75, room, c(MUTED), false);
            }
        }
        return null;
    }

    private Component filter(EdgeView edge) {
        if (edge.allow().isEmpty()) return t("fallback");
        return edge.allow().size() == 1 ? t("filter", itemName(edge.allow().getFirst())) : t("filter_count", edge.allow().size());
    }

    private Component graphTooltip(int x, int y) {
        var node = editor.node(layout.nodeAt(x, y, scroll));
        if (node != null) return t("node_tooltip", node.id(), nodeName(node));
        var edge = editor.edge(layout.edgeAt(x, y, scroll));
        return edge == null ? null : t("edge_title", edge.id(), edge.from(), edge.to())
                .append("\n").append(t("status." + checkedStatus(edge.state())));
    }

    private static Component nodeName(NodeView node) {
        var id = node.block();
        if (id != null && id.toString().equals(node.name()) && BuiltInRegistries.BLOCK.containsKey(id)) {
            return Component.literal(ChatFormatting.stripFormatting(BuiltInRegistries.BLOCK.get(id).getName().getString()));
        }
        return Component.literal(node.name());
    }

    private static Component side(Direction direction) {
        return direction == null ? Component.literal("-") : Component.translatable("autoui.live.side." + direction.getName());
    }

    private static Component itemName(String name) {
        var id = ResourceLocation.tryParse(name);
        return id != null && BuiltInRegistries.ITEM.containsKey(id) ? BuiltInRegistries.ITEM.get(id).getDescription()
                : Component.literal(name);
    }

    private static String checkedStatus(String key) {
        return I18n.exists("autoui.dag.status." + key) ? key : "unknown";
    }

    private static UiTheme.Color statusColor(String state) {
        return switch (state) {
            case "running", "moved", "ok", "quick_connected" -> ACCENT;
            case "held", "gated" -> SIGNAL;
            case "paused", "connecting", "waiting", "empty", "unknown" -> MUTED;
            case "edge_target", "relay_target", "applying" -> NUMBER;
            default -> ALERT;
        };
    }

    private static MutableComponent t(String key, Object... args) {
        return Component.translatable("autoui.dag." + key, args);
    }

    private int c(UiTheme.Color role) { return theme.get(role); }

    private final class Control extends Button {
        private boolean crosshair;

        private Control(Rect box, Component label, Runnable press) {
            super(box.x(), box.y(), box.width(), box.height(), label, button -> press.run(), DEFAULT_NARRATION);
        }

        @Override
        protected void renderWidget(GuiGraphics g, int mouseX, int mouseY, float delta) {
            var p = new UiPainter(g, font);
            int w = getWidth(), h = getHeight(), x = getX(), y = getY();
            boolean chosen = this == connect && editor.mode() == Mode.EDGE_TARGET
                    || this == bindRelay && editor.mode() == Mode.RELAY_TARGET;
            int color = c(active ? (chosen ? ACCENT : TEXT) : MUTED);
            p.frame(x, y, w, h, 4, c(chosen ? ACCENT : active && isHoveredOrFocused() ? NUMBER : LINE),
                    c(active ? (isHoveredOrFocused() ? HOVER : SURFACE) : PANEL));
            if (crosshair) {
                int center = x + w / 2, mid = y + h / 2;
                p.frame(center - 4, mid - 4, 9, 9, 2, color, c(SURFACE));
                p.rect(center - 6, mid, 4, 1, color);
                p.rect(center + 3, mid, 4, 1, color);
                p.rect(center, mid - 6, 1, 4, color);
                p.rect(center, mid + 3, 1, 4, color);
            } else {
                var text = getMessage();
                int inset = Math.max(3, (w - p.width(text, true)) / 2);
                p.textLine(text, x + inset, y + (h - font.lineHeight) / 2 + 1, w - inset - 3, color, true);
            }
        }
    }
}
