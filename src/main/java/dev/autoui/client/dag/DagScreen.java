package dev.autoui.client.dag;

import dev.autoui.client.AutoUiClient;
import dev.autoui.client.UiPainter;
import dev.autoui.client.UiTheme;
import dev.autoui.client.dag.DagEditor.Mode;
import dev.autoui.client.dag.DagLayout.Rect;
import dev.autoui.logistics.DagNetwork;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.PeerView;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule.Unit;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.neoforged.neoforge.network.PacketDistributor;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.function.Consumer;

import static dev.autoui.client.UiTheme.Color.*;
import static dev.autoui.client.dag.DagText.*;
import static dev.autoui.logistics.dag.DagGraph.MAX_PRIORITY;

public final class DagScreen extends Screen {
    private static final int READ_INTERVAL = 12, RESPONSE_TICKS = 50, NOTICE_TICKS = 90;
    private final Screen parent;
    private Component lineName;
    private final DagEditor editor;
    private final DagXray xray;
    private final KeyMapping opener;
    private final Consumer<DagScreen> worldAim;
    private final EnumMap<Op, Control> edits = new EnumMap<>(Op.class);
    private ClientLevel level;
    private List<UiTheme> themes;
    private UiTheme theme;
    private DagLayout layout;
    private Control aim, connect, themeButton, recordType, bindRelay, prevEdge, nextEdge, locate;
    private Control sourceFace, policyToggle;
    private PolicyWidgets policyWidgets;
    private DagNodeInspector nodeInspector;
    private MediaType sampleTooltip;
    private Op pending;
    private DagJump jump;
    private Request memberAim;
    private String notice;
    private int scroll, ticks, nextRead, responseAt, noticeUntil, lastSnapshotTick;
    private boolean awaitingSnapshot;
    private int requestedEdge;

    public DagScreen(Screen parent, LineSelection line, KeyMapping opener, Consumer<DagScreen> worldAim,
                     int requestedEdge, MediaType initialLayer) {
        super(t("title"));
        this.parent = parent;
        this.lineName = Component.literal(line.name());
        this.editor = new DagEditor(line.id());
        this.xray = new DagXray(editor);
        this.editor.layer(DagLayer.of(initialLayer));
        this.opener = opener;
        this.worldAim = worldAim;
        this.requestedEdge = requestedEdge;
    }

    public String lineId() { return editor.expectedLine(); }
    public Request memberAim() { return memberAim; }

    @Override public void added() {
        awaitingSnapshot = true;
        pending = null;
        jump = null;
        memberAim = null;
        nextRead = ticks;
        DagNetwork.takeReply();
        DagNetwork.clearJump();
        AutoUiClient.send(Action.SYNC);
    }

    @Override protected void init() {
        if (level == null) level = minecraft.level;
        themes = UiTheme.available(minecraft.getResourceManager());
        String preferred = UiTheme.preferred();
        theme = themes.stream().filter(option -> option.id().equals(preferred)).findFirst().orElse(themes.getFirst());
        var baseFrame = DagLayout.frame(width, height);
        layout = DagLayout.create(xray.frame(baseFrame), editor.snapshot());
        scroll = Math.min(scroll, layout.maxScroll());
        edits.clear();
        var top = layout.frame().toolbarControls();
        aim = control(top.get(0), t("aim"), () -> worldAim.accept(this), "aim_tooltip",
                AutoUiClient.portKey(MediaType.ITEM), AutoUiClient.portKey(MediaType.FLUID),
                AutoUiClient.portKey(MediaType.ENERGY), opener.getTranslatedKeyMessage());
        aim.crosshair = true;
        edit(top.get(1), "add_node", Op.ADD_NODE, "add_node_tooltip");
        connect = control(top.get(2), t("connect"), () -> pick(Mode.EDGE_TARGET), "connect_tooltip");
        edit(top.get(3), "quick_connect", Op.QUICK_CONNECT, null);
        refreshQuickTooltip();
        edit(top.get(4), "start", Op.TOGGLE_LINE, null);
        themeButton = control(top.get(5), themeName(), this::cycleTheme, null);
        themeButton.setTooltip(Tooltip.create(Component.translatable("autoui.theme.button", themeName())));
        control(top.get(6), t("back"), this::onClose, null);

        var tabs = layout.frame().layerControls();
        for (var layer : DagLayer.values()) {
            var label = layer == DagLayer.ALL ? t("layer.all") : media(layer.type());
            var tab = control(tabs.get(layer.ordinal()), label, () -> {
                editor.layer(layer);
                refreshQuickTooltip();
                updateControls();
            }, null);
            tab.layerTab = layer;
        }
        recordType = control(layout.frame().recordType(), Component.empty(), () -> {
            editor.cycleRecordType();
            refreshQuickTooltip();
            updateControls();
        }, "record_type_tooltip");
        initInspector();
        xray.init(this, baseFrame, width, () -> {
            refreshLayout();
            updateControls();
        }, () -> {
            revealEdge();
            updateControls();
        });
        updateControls();
    }

    private void initInspector() {
        var frame = layout.frame();
        var box = frame.inspector();
        prevEdge = control(new Rect(box.right() - 46, box.y() + 4, 18, 15), Component.literal("<"),
                () -> cycleEdge(-1), "previous_edge");
        nextEdge = control(new Rect(box.right() - 24, box.y() + 4, 18, 15), Component.literal(">"),
                () -> cycleEdge(1), "next_edge");
        policyToggle = control(new Rect(box.x() + 6, box.y() + 4, box.width() - 58, 15),
                t("policy.open"), this::togglePolicy, null);
        var filters = frame.inspectorRow(91);
        edit(filters.getFirst(), "set_held", Op.SET_HELD, null);
        edit(filters.getLast(), "clear_filter", Op.CLEAR_FILTER, "clear_filter_tooltip");
        var relays = frame.inspectorRow(108);
        bindRelay = control(relays.getFirst(), t("bind_relay"), () -> pick(Mode.RELAY_TARGET), "bind_relay_tooltip");
        edit(relays.getLast(), "clear_relay", Op.CLEAR_RELAY, "clear_relay_tooltip");
        var actions = frame.inspectorRow(125);
        edit(actions.getFirst(), "pause_edge", Op.TOGGLE_EDGE, null);
        edit(actions.getLast(), "remove", Op.REMOVE_EDGE, null);

        sourceFace = control(frame.inspectorControl(91), Component.empty(), () -> cycleFace(true), "face_cycle");
        locate = control(frame.inspectorControl(108), Component.translatable("autoui.live.locate"), this::locateNode, null);
        edit(frame.inspectorControl(125), "remove_node", Op.REMOVE_NODE, null);
        policyWidgets = new PolicyWidgets(frame.policyControls());
        nodeInspector = new DagNodeInspector(this, editor, frame.nodeControls(), nodeInspector);
        sampleTooltip = null;
    }

    private void togglePolicy() {
        if (editor.mode() == Mode.EDGE_POLICY) editor.cancel();
        else if (ready()) editor.begin(Mode.EDGE_POLICY);
        updateControls();
    }

    Control control(Rect box, Component label, Runnable press, String tip, Object... args) {
        var button = addRenderableWidget(new Control(box, label, press));
        if (tip != null) button.setTooltip(Tooltip.create(t(tip, args)));
        return button;
    }

    private void edit(Rect box, String label, Op op, String tip) {
        edits.put(op, control(box, t(label), () -> send(editor.request(op)), tip));
    }

    private boolean currentLine() {
        var live = LiveLineNetwork.snapshot();
        return level == minecraft.level && (live == null || editor.expectedLine().equals(live.lineId()));
    }

    private Snapshot liveState() {
        var live = LiveLineNetwork.snapshot();
        return live != null && currentLine() ? live : null;
    }

    private boolean canRequest() { return pending == null && jump == null && AutoUiClient.hasDag() && currentLine(); }

    private boolean ready() { return !awaitingSnapshot && canRequest(); }

    void send(Request request) {
        if (request == null || !(request.op() == Op.READ ? canRequest() : ready())) return;
        pending = request.op();
        responseAt = ticks + RESPONSE_TICKS;
        PacketDistributor.sendToServer(request);
        updateControls();
    }

    @Override public void tick() {
        ticks++;
        if (level != minecraft.level) jump = null;
        if (ticks % 20 == 0 && (jump != null || currentLine())) AutoUiClient.send(Action.SYNC);
        var reply = DagNetwork.takeReply();
        if (jump != null) {
            receiveJump(DagNetwork.takeJumpReply());
        } else if (!currentLine()) {
            if (editor.snapshot() != null) {
                editor.invalidate("stale");
                refreshLayout();
            }
            pending = null;
        } else if (reply != null && reply.focusedNode() < 0) {
            receive(reply);
        } else if (pending != null && ticks >= responseAt) {
            notice = "timeout";
            noticeUntil = ticks + NOTICE_TICKS;
            pending = null;
            nextRead = ticks + READ_INTERVAL;
        }
        if (ticks >= nextRead && pending == null) send(editor.request(Op.READ));
        updateControls();
    }

    void jump(PeerView peer) {
        jumpFrom(editor.node(), peer, null);
    }

    void jumpFrom(NodeView node, PeerView peer, dev.autoui.logistics.EdgeDiagnostic.Cause root) {
        if (!ready() || !AutoUiClient.canJump() || node == null || !node.handoff() || !node.peers().contains(peer)) return;
        jump = new DagJump(peer, root);
        responseAt = ticks + RESPONSE_TICKS;
        DagNetwork.jump(lineId(), node.id(), peer.lineId(), peer.nodeId());
        updateControls();
    }

    private void receiveJump(DagNetwork.Reply reply) {
        var live = LiveLineNetwork.snapshot();
        var result = jump.receive(reply, live == null ? null : live.lineId());
        if (result == null && ticks < responseAt) return;
        var completed = jump;
        jump = null;
        DagNetwork.clearJump();
        nextRead = ticks + READ_INTERVAL;
        if (result == null || !editor.focus(result)) {
            notice = result == null ? "timeout" : result.diagnostic();
            noticeUntil = ticks + NOTICE_TICKS;
            return;
        }
        lineName = Component.literal(live.selection().name());
        requestedEdge = -1;
        awaitingSnapshot = false;
        lastSnapshotTick = ticks;
        notice = null;
        refreshLayout();
        scroll = layout.revealNode(result.focusedNode(), 0);
        int rootEdge = completed.rootEdge(result);
        if (rootEdge >= 0) {
            editor.selectEdge(rootEdge);
            revealEdge();
        }
        refreshQuickTooltip();
    }

    private void receive(DagNetwork.Reply reply) {
        var old = editor.snapshot();
        editor.receive(reply);
        var snapshot = editor.snapshot();
        if (!sameLayout(old, snapshot)) refreshLayout();
        if (snapshot != null && editor.expectedLine().equals(reply.lineId())) {
            awaitingSnapshot = false;
            lastSnapshotTick = ticks;
            if (requestedEdge >= 0) {
                editor.selectEdge(requestedEdge);
                revealEdge();
                requestedEdge = -1;
            }
        }
        refreshQuickTooltip();
        if (pending != null && pending != Op.READ) {
            var diagnostic = editor.diagnostic();
            if ("ok".equals(diagnostic) && (pending == Op.ADD_EDGE || pending == Op.SET_POLICY)) editor.cancel();
            notice = "held".equals(diagnostic) ? "pending" : !"ok".equals(diagnostic) ? diagnostic
                    : pending == Op.QUICK_CONNECT ? "quick_connected" : pending == Op.ADD_NODE ? "port_recorded" : "ok";
            noticeUntil = ticks + NOTICE_TICKS;
            AutoUiClient.send(Action.SYNC);
        }
        pending = null;
        nextRead = ticks + READ_INTERVAL;
    }

    private static boolean sameLayout(DagNetwork.Reply old, DagNetwork.Reply next) {
        if (old == null || next == null) return old == next;
        if (!old.nodes().equals(next.nodes()) || old.edges().size() != next.edges().size()) return false;
        for (int i = 0; i < old.edges().size(); i++) {
            var a = old.edges().get(i);
            var b = next.edges().get(i);
            if (a.id() != b.id() || a.from() != b.from() || a.to() != b.to()
                    || a.type() != b.type() || a.fromFace() != b.fromFace() || a.toFace() != b.toFace()
                    || a.role() != b.role()) return false;
        }
        return true;
    }

    private void refreshLayout() {
        layout = DagLayout.create(xray.frame(DagLayout.frame(width, height)), editor.snapshot());
        scroll = Math.min(scroll, layout.maxScroll());
    }

    void updateControls() {
        var edge = editor.edge();
        var node = editor.node();
        var live = liveState();
        boolean ready = ready(), drafting = editor.mode() == Mode.EDGE_CONFIRM;
        boolean policyOpen = editor.mode() == Mode.EDGE_POLICY, edgeDetails = edge != null && !policyOpen;
        nodeInspector.update(ready, ready && live != null);
        boolean nodeDetails = node != null && !drafting && nodeInspector.details();
        for (var entry : edits.entrySet()) entry.getValue().active = ready && editor.request(entry.getKey()) != null;
        var type = edge == null ? null : edge.type();
        boolean filters = edgeDetails && type != MediaType.ENERGY;
        edits.get(Op.SET_HELD).visible = edits.get(Op.CLEAR_FILTER).visible = filters;
        if (filters && sampleTooltip != type) {
            edits.get(Op.SET_HELD).setTooltip(Tooltip.create(t("set_held_tooltip." + key(type))));
            sampleTooltip = type;
        }
        for (var op : List.of(Op.CLEAR_RELAY, Op.TOGGLE_EDGE, Op.REMOVE_EDGE)) edits.get(op).visible = edgeDetails;
        edits.get(Op.REMOVE_NODE).visible = nodeDetails && editor.layer() == DagLayer.ALL;
        var run = edits.get(Op.TOGGLE_LINE);
        boolean running = editor.snapshot() != null && editor.snapshot().running();
        boolean canStop = live != null ? live.canStop() : running;
        run.setMessage(t(canStop ? "stop" : "start"));
        run.active &= canStop || live != null && live.runnable();
        run.setTooltip(!running && live != null && live.blockingReason() != BlockingReason.NONE
                ? Tooltip.create(AutoUiClient.blockingText(live.blockingReason())) : null);
        edits.get(Op.TOGGLE_EDGE).setMessage(t(edge != null && edge.enabled() ? "pause_edge" : "enable_edge"));
        aim.active = canRequest();
        connect.active = ready && editor.canBegin(Mode.EDGE_TARGET);
        bindRelay.active = ready && editor.canBegin(Mode.RELAY_TARGET);
        bindRelay.visible = edgeDetails;
        prevEdge.active = nextEdge.active = editor.hasVisibleEdges();
        recordType.active = editor.layer() == DagLayer.ALL && editor.allowedMedia().size() > 1;
        recordType.setMessage(t("record_type", media(editor.activeMedia())));
        locate.visible = nodeDetails;
        locate.active = locate.visible && node.pos() != null && live != null && jump == null;
        sourceFace.visible = nodeDetails && editor.sourceFace() >= 0;
        sourceFace.active = sourceFace.visible && DagEditor.faces(node, editor.activeMedia(), true).size() > 1;
        sourceFace.setMessage(t("source_face", side(editor.sourceFace())));
        policyToggle.visible = edge != null;
        policyToggle.active = policyOpen || ready && editor.canBegin(Mode.EDGE_POLICY);
        policyToggle.setMessage(t(policyOpen ? "policy.details" : "policy.open"));
        policyToggle.setTooltip(edgeDetails ? Tooltip.create(policySummary(edge).append("\n").append(thresholdSummary(edge))) : null);
        policyWidgets.update(ready, ready || pending == Op.READ && !awaitingSnapshot && AutoUiClient.hasDag() && currentLine());
        xray.update(freshSnapshot(), live != null && jump == null);
    }

    private void refreshQuickTooltip() {
        var tip = t("quick_tooltip");
        if (editor.request(Op.QUICK_CONNECT) != null) {
            var nodes = editor.snapshot().nodes().stream().sorted(Comparator.comparingInt(NodeView::id)).toList();
            for (var node : nodes) tip.append("\n").append(t("node_tooltip", node.id(), nodeName(node)));
        }
        edits.get(Op.QUICK_CONNECT).setTooltip(Tooltip.create(tip));
    }

    private void locateNode() {
        var node = editor.node();
        if (node != null && liveState() != null) {
            AutoUiClient.locateGraphNode(editor.expectedLine(), node, node.id() == blockedNode());
        }
    }

    void aimMember() {
        if (!ready()) return;
        memberAim = editor.request(Op.ADD_MEMBER);
        if (memberAim != null) worldAim.accept(this);
    }

    private void pick(Mode mode) {
        if (!ready()) return;
        if (editor.mode() == mode || mode == Mode.EDGE_TARGET && editor.mode() == Mode.EDGE_CONFIRM) editor.cancel();
        else editor.begin(mode);
        updateControls();
    }

    private void cycleFace(boolean output) {
        editor.cycleFace(output, 1);
        updateControls();
    }

    private void cycleEdge(int step) {
        editor.cycleEdge(step);
        revealEdge();
        updateControls();
    }

    private void revealEdge() {
        var edge = editor.edge();
        if (edge != null) scroll = layout.revealEdge(edge.id(), scroll);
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

    @Override public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (key == GLFW.GLFW_KEY_ESCAPE && editor.cancel()) {
            updateControls();
            return true;
        }
        if (opener.matches(key, scanCode)) {
            onClose();
            return true;
        }
        if ((key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER) && policyWidgets.submitAmount()) return true;
        return super.keyPressed(key, scanCode, modifiers);
    }

    @Override public boolean mouseClicked(double x, double y, int button) {
        if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT && layout.frame().graph().contains(x, y)) {
            var hit = DagGraphView.hit(layout, editor.layer(), x, y, scroll);
            var previousMedia = editor.activeMedia();
            if (hit.node() >= 0) {
                if (editor.mode() == Mode.SELECT || ready()) {
                    send(hit.port() == null ? editor.pickNode(hit.node()) : editor.pickPort(hit.port()));
                    if (hit.badge() != null && editor.mode() == Mode.SELECT) nodeInspector.open(hit.badge().kind());
                }
            } else if (hit.edge() >= 0) editor.selectEdge(hit.edge());
            else editor.deselect();
            if (previousMedia != editor.activeMedia()) refreshQuickTooltip();
            updateControls();
            return true;
        }
        return super.mouseClicked(x, y, button);
    }

    @Override public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        if (layout.frame().graph().contains(x, y) && layout.maxScroll() > 0) {
            scroll = Math.clamp(scroll - (int) Math.round(vertical * 24), 0, layout.maxScroll());
            return true;
        }
        return super.mouseScrolled(x, y, horizontal, vertical);
    }

    @Override public void render(GuiGraphics g, int x, int y, float delta) {
        var p = new UiPainter(g, font);
        p.rect(0, 0, width, height, c(BACKGROUND));
        p.textLine(getTitle(), 8, 9, 103, c(ACCENT), true);
        int nameWidth = width - 173;
        p.textLine(lineName, 115, 9, nameWidth, c(TEXT), true);
        var graph = new DagGraphView(g, p, theme, layout, editor, scroll, xray);
        var hit = DagGraphView.hit(layout, editor.layer(), x, y, scroll);
        boolean fresh = freshSnapshot();
        graph.draw(hit, blockedNode(), blockedEdge(), fresh);
        var aim = minecraft.hitResult instanceof BlockHitResult block && block.getType() == HitResult.Type.BLOCK ? block : null;
        var tip = new CanvasInspector(p, font, theme, layout.frame().inspector(), editor, nodeInspector)
                .draw(x, y, minecraft.level, aim, blockedNode(), blockedEdge());
        var footer = layout.frame().footer();
        var phase = phase();
        var blocker = "paused".equals(phase) ? blockingMessage() : null;
        var label = blocker != null ? blocker : status(phase);
        p.textLine(label, footer.x(), footer.y(), footer.width(), c(blocker != null ? ALERT : statusColor(phase)), false);
        super.render(g, x, y, delta);
        if (tip == null && x >= 115 && x < 115 + nameWidth && y >= 8 && y < 22 && p.width(lineName, true) > nameWidth) tip = lineName;
        if (tip == null && blocker != null && footer.contains(x, y)) tip = blocker;
        if (tip != null) {
            g.renderTooltip(font, font.split(tip, Math.min(width - 20, 220)), x, y);
        } else if ((tip = graph.tooltip(hit, fresh)) != null) {
            if (xray.active() && hit.edge() >= 0 && hit.node() < 0) {
                DagXrayTooltip.draw(g, p, font, theme, tip, x, y, width, height);
                return;
            }
            var board = layout.frame().board();
            g.renderTooltip(font, font.split(tip, board.width() - 12), (sw, sh, mx, my, w, h) ->
                    new org.joml.Vector2i(Math.clamp(mx + 8, board.x() + 4, Math.max(board.x() + 4, board.right() - w - 5)),
                            Math.clamp(my - h - 8, 5, Math.max(5, sh - h - 5))), x, y);
        }
    }

    private boolean freshSnapshot() {
        return !awaitingSnapshot && jump == null && currentLine() && ticks - lastSnapshotTick <= 2 * READ_INTERVAL + 8;
    }

    private String phase() {
        if (!AutoUiClient.hasDag()) return "unavailable";
        if (jump != null) return "applying";
        if (!currentLine()) return "stale";
        if (pending != null && pending != Op.READ) return "applying";
        if ((editor.mode() == Mode.SELECT || "timeout".equals(notice))
                && notice != null && !"ok".equals(notice) && ticks < noticeUntil) return notice;
        if (!"ok".equals(editor.diagnostic())) return editor.diagnostic();
        var snapshot = editor.snapshot();
        if (awaitingSnapshot || snapshot == null) return "connecting";
        var live = liveState();
        return switch (editor.mode()) {
            case EDGE_TARGET -> "edge_target";
            case EDGE_CONFIRM -> "edge_confirm";
            case EDGE_POLICY -> "edge_policy";
            case RELAY_TARGET -> "relay_target";
            case SELECT -> live != null && live.resumePending() ? "resume_pending" : snapshot.running() ? "running" : "paused";
        };
    }

    private int blockedNode() {
        var graph = editor.snapshot();
        var live = liveState();
        return graph != null && graph.blockedNode() >= 0 ? graph.blockedNode() : live == null ? -1 : live.blockedNode();
    }

    private int blockedEdge() {
        var graph = editor.snapshot();
        var live = liveState();
        return graph != null && graph.blockedEdge() >= 0 ? graph.blockedEdge() : live == null ? -1 : live.blockedEdge();
    }

    private Component blockingMessage() {
        var live = liveState();
        if (live == null || live.runnable() || live.blockingReason() == BlockingReason.NONE) return null;
        var message = AutoUiClient.blockingText(live.blockingReason()).copy();
        if (blockedNode() >= 0) message.append(" ").append(Component.translatable("autoui.live.blocked_node", blockedNode()));
        if (blockedEdge() >= 0) message.append(" ").append(Component.translatable("autoui.live.blocked_edge", blockedEdge()));
        return message;
    }

    private int c(UiTheme.Color role) { return theme.get(role); }

    private final class PolicyWidgets {
        private final Control output, input, role, priority, mode, unit, minus, plus, apply;
        private final EditBox amount;
        private final List<Control> presets = new ArrayList<>(3);

        private PolicyWidgets(DagLayout.PolicyControls rows) {
            output = control(rows.faces().getFirst(), Component.empty(), () -> cycleFace(true), null);
            input = control(rows.faces().getLast(), Component.empty(), () -> cycleFace(false), null);
            role = control(rows.role().getFirst(), Component.empty(), () -> change(editor::cyclePolicyRole), "policy.role_tip");
            priority = control(rows.role().getLast(), Component.empty(), () -> change(editor.policy()::cyclePriority), null);
            mode = control(rows.mode().getFirst(), Component.empty(), () -> change(editor.policy()::cycleMode), null);
            unit = control(rows.mode().getLast(), Component.empty(),
                    () -> change(() -> editor.policy().cycleUnit(medium())), "policy.unit_tip");
            minus = control(rows.amount().getFirst(), Component.literal("-"), () -> adjust(-1), "policy.decrease");
            plus = control(rows.amount().getLast(), Component.literal("+"), () -> adjust(1), "policy.increase");
            var field = rows.amount().get(1);
            amount = addRenderableWidget(new EditBox(font, field.x() + 4, field.y() + 4,
                    field.width() - 8, field.height() - 4, t("policy.amount")) {
                @Override public void renderWidget(GuiGraphics g, int x, int y, float delta) {
                    new UiPainter(g, font).frame(field.x(), field.y(), field.width(), field.height(), 4,
                            c(isFocused() ? NUMBER : LINE), c(active ? SURFACE : PANEL));
                    super.renderWidget(g, x, y, delta);
                }
            });
            amount.setBordered(false);
            amount.setTextShadow(false);
            amount.setMaxLength(10);
            amount.setFilter(value -> editor.policy() != null && editor.policy().acceptsAmount(value));
            amount.setResponder(value -> change(() -> editor.policy().amount(value)));
            for (int i = 0; i < rows.presets().size(); i++) {
                int index = i;
                var preset = control(rows.presets().get(i), Component.empty(),
                        () -> change(() -> editor.policy().amount(editor.policy().presets(medium()).get(index).toString())),
                        "policy.preset");
                preset.padding = 2;
                presets.add(preset);
            }
            apply = control(rows.apply(), Component.empty(), () -> send(policyRequest()), null);
        }

        private void update(boolean ready, boolean canChange) {
            var draft = editor.policy();
            boolean visible = draft != null, creating = editor.mode() == Mode.EDGE_CONFIRM;
            boolean enabled = visible && draft.enabled();
            show(output, creating, creating && canChange && DagEditor.faces(editor.node(), medium(), true).size() > 1);
            show(input, creating, creating && canChange && DagEditor.faces(editor.target(), medium(), false).size() > 1);
            show(role, visible, canChange && editor.hasRoleChoice());
            show(priority, visible, canChange);
            show(mode, visible, canChange);
            for (var button : List.of(unit, minus, plus)) show(button, visible, enabled && canChange);
            for (var preset : presets) show(preset, enabled, canChange);
            show(apply, visible, ready && policyRequest() != null);
            amount.setVisible(enabled);
            amount.active = enabled && canChange;
            amount.setEditable(amount.active);
            if (!amount.active && getFocused() == amount) setFocused(null);
            if (!visible) return;
            if (creating) {
                face(output, true, editor.sourceFace());
                face(input, false, editor.targetFace());
            }
            role.setMessage(policyRole(draft.role()));
            priority.setMessage(t("policy.priority", draft.priority()));
            priority.setTooltip(Tooltip.create(t("policy.priority_tip", draft.priority(), MAX_PRIORITY)));
            mode.setMessage(policyMode(draft.mode()));
            mode.setTooltip(Tooltip.create(policyModeTip(draft.mode())));
            unit.setMessage(enabled ? policyUnit(draft.unit(), medium()) : Component.literal("-"));
            amount.setTextColor(c(TEXT));
            amount.setTextColorUneditable(c(MUTED));
            if (enabled && !amount.getValue().equals(draft.amount())) amount.setValue(draft.amount());
            var choices = draft.presets(medium());
            for (int i = 0; i < presets.size(); i++) {
                presets.get(i).setMessage(Component.literal(choices.get(i) + (draft.unit() == Unit.PERCENT ? "%" : "")));
            }
            apply.setMessage(t(creating ? "confirm_edge" : "policy.apply"));
        }

        private void face(Control button, boolean output, int face) {
            button.setMessage(side(face));
            var label = t(output ? "source_face" : "target_face", side(face));
            if (button.active) label.append("\n").append(t("face_cycle"));
            button.setTooltip(Tooltip.create(label));
        }

        private MediaType medium() { return editor.edge() == null ? editor.activeMedia() : editor.edge().type(); }

        private Request policyRequest() {
            return editor.mode() == Mode.EDGE_CONFIRM ? editor.confirmEdge() : editor.request(Op.SET_POLICY);
        }

        private boolean submitAmount() {
            if (!amount.isFocused()) return false;
            if (apply.active) send(policyRequest());
            return true;
        }

        private void adjust(int delta) { change(() -> editor.policy().adjust(delta)); }

        private void change(Runnable action) {
            if (editor.policy() != null) {
                action.run();
                updateControls();
            }
        }

        private void show(Control button, boolean visible, boolean active) {
            button.visible = visible;
            button.active = visible && active;
        }
    }

    final class Control extends Button {
        boolean crosshair, selected;
        int padding = 3;
        private DagLayer layerTab;

        private Control(Rect box, Component label, Runnable press) {
            super(box.x(), box.y(), box.width(), box.height(), label, button -> press.run(), DEFAULT_NARRATION);
        }

        @Override protected void renderWidget(GuiGraphics g, int mouseX, int mouseY, float delta) {
            var p = new UiPainter(g, font);
            int w = getWidth(), h = getHeight(), x = getX(), y = getY();
            boolean chosen = selected || layerTab == editor.layer() || this == connect && (editor.mode() == Mode.EDGE_TARGET
                    || editor.mode() == Mode.EDGE_CONFIRM) || this == bindRelay && editor.mode() == Mode.RELAY_TARGET;
            var tone = layerTab == null || layerTab == DagLayer.ALL ? ACCENT : mediaColor(layerTab.type());
            int color = c(chosen ? tone : active ? TEXT : MUTED);
            p.frame(x, y, w, h, 4, c(chosen ? tone : active && isHoveredOrFocused() ? NUMBER : LINE),
                    c(chosen || active && isHoveredOrFocused() ? HOVER : active ? SURFACE : PANEL));
            if (crosshair) {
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
}
