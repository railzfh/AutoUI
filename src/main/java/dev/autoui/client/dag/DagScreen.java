package dev.autoui.client.dag;

import dev.autoui.client.AutoUiClient;
import dev.autoui.client.UiPainter;
import dev.autoui.client.UiTheme;
import dev.autoui.client.dag.DagEditor.Mode;
import dev.autoui.client.dag.DagLayout.Rect;
import dev.autoui.client.registrar.RegistrarClient;
import dev.autoui.client.registrar.DeviceRegistrarScreen;
import dev.autoui.client.registrar.DeviceRegistrarScreen.Tab;
import dev.autoui.logistics.DagNetwork;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.PeerView;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.productivity.CanvasEditNetwork;
import dev.autoui.logistics.productivity.CanvasEditNetwork.*;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.neoforged.neoforge.network.PacketDistributor;
import org.lwjgl.glfw.GLFW;

import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.function.Function;

import static dev.autoui.client.UiTheme.Color.*;
import static dev.autoui.client.dag.DagText.*;

public final class DagScreen extends Screen {
    static final int PORT_PADDING = 2;
    private static final int READ_INTERVAL = 12, RESPONSE_TICKS = 50, NOTICE_TICKS = 90;
    private final Screen parent;
    private Component lineName;
    private final DagEditor editor;
    private final DagXray xray;
    private final CanvasHistory history = new CanvasHistory();
    private final KeyMapping opener;
    private final EnumMap<Op, Control> edits = new EnumMap<>(Op.class);
    private final EnumMap<DagLayer, Control> layerTabs = new EnumMap<>(DagLayer.class);
    private ClientLevel level;
    private List<UiTheme> themes;
    private UiTheme theme;
    private DagLayout layout;
    private Control devices, ports, connect, themeButton, recordType, bindRelay, prevEdge, nextEdge, locate;
    private Control sourceFace, policyToggle, advancedFilter, detach;
    private DagPolicyWidgets policyWidgets;
    private DagCanvasTools canvas;
    private DagNodeInspector nodeInspector;
    private Op editAction;
    private boolean reading;
    private DagJump jump;
    private String notice;
    private int scroll, ticks, nextRead, responseAt, noticeUntil, lastSnapshotTick;
    private boolean awaitingSnapshot;
    private int requestedEdge, restoreNode = -1;

    public DagScreen(Screen parent, LineSelection line, KeyMapping opener, int requestedEdge, MediaType initialLayer) {
        super(t("title"));
        this.parent = parent;
        this.lineName = Component.literal(line.name());
        this.editor = new DagEditor(line.id());
        this.xray = new DagXray(editor);
        this.editor.layer(DagLayer.of(initialLayer));
        this.opener = opener;
        this.requestedEdge = requestedEdge;
    }

    public String lineId() { return editor.expectedLine(); }

    @Override public void added() {
        awaitingSnapshot = true;
        reading = false;
        jump = null;
        nextRead = ticks;
        if (history.pending() != null) abandonEdit();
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
        devices = control(top.get(0), t("devices"), () -> openDevices(Tab.ARRAYS), null);
        ports = control(top.get(1), t("ports"), this::portAction, null);
        ports.padding = PORT_PADDING;
        connect = control(top.get(2), t("connect"), () -> pick(Mode.EDGE_TARGET), "connect_tooltip");
        edit(top.get(3), "quick_connect", Op.QUICK_CONNECT, null);
        refreshQuickTooltip();
        edit(top.get(4), "start", Op.TOGGLE_LINE, null);
        themeButton = control(top.get(5), themeName(), this::cycleTheme, null);
        themeButton.setTooltip(Tooltip.create(Component.translatable("autoui.theme.button", themeName())));
        control(top.get(6), t("back"), this::onClose, null);

        var tabs = layout.frame().layerControls();
        for (var layer : DagLayer.values()) {
            var label = layer == DagLayer.CHEMICAL ? t("layer.chemical.short")
                    : layer == DagLayer.ALL ? t("layer.all") : media(layer.type());
            var tab = control(tabs.get(layer.ordinal()), label, () -> {
                editor.layer(layer);
                refreshQuickTooltip();
                updateControls();
            }, layer == DagLayer.CHEMICAL ? "layer.chemical" : null);
            tab.layerTab = layer;
            layerTabs.put(layer, tab);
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
        }, node -> {
            centerNode(node);
            updateControls();
        });
        canvas = new DagCanvasTools(this, editor, history, layout.frame(), canvas);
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
        advancedFilter = control(filters.getFirst(), t("advanced_filter.open"), () ->
                minecraft.setScreen(new AdvancedFilterScreen(this, theme, editor.snapshot(), editor.edge())), "advanced_filter.tip");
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
        detach = control(frame.inspectorControl(125), Component.translatable("autoui.registrar.tab.bindings"),
                () -> openDevices(Tab.BINDINGS), null);
        policyWidgets = new DagPolicyWidgets(this, editor, frame.policyControls());
        nodeInspector = new DagNodeInspector(this, editor, frame.nodeControls(), nodeInspector);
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

    EditBox field(Rect box, Component label) {
        var field = addRenderableWidget(new EditBox(font, box.x() + 4, box.y() + 4, box.width() - 8, box.height() - 4, label) {
            @Override public void renderWidget(GuiGraphics g, int x, int y, float delta) {
                new UiPainter(g, font).frame(box.x(), box.y(), box.width(), box.height(), 4,
                        c(isFocused() ? NUMBER : LINE), c(active ? SURFACE : PANEL));
                super.renderWidget(g, x, y, delta);
            }
        });
        field.setBordered(false);
        field.setTextShadow(false);
        return field;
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

    private boolean canRequest() { return history.pending() == null && jump == null && AutoUiClient.hasDag() && currentLine(); }

    boolean ready() { return !awaitingSnapshot && canRequest() && editor.snapshot() != null && editor.snapshot().revision() != null; }

    void send(Request operation) {
        if (operation == null) return;
        if (operation.op() == Op.READ) {
            xray.beginRead();
            reading = true;
            responseAt = ticks + RESPONSE_TICKS;
            PacketDistributor.sendToServer(operation);
        } else if (ready()) {
            var live = liveState();
            Change change = operation.op() == Op.TOGGLE_LINE
                    ? new Run(!(live == null ? editor.snapshot().running() : live.canStop())) : new Apply(operation);
            submit(history.begin(change), operation.op());
        }
    }

    void submit(Change change) { if (ready()) submit(history.begin(change), null); }
    void restore(boolean redo) { if (ready()) submit(redo ? history.redo() : history.undo(), null); }

    boolean submitExternal(Function<Ticket, ? extends CustomPacketPayload> packetFactory) {
        if (!ready()) return false;
        var ticket = history.beginExternal();
        if (ticket == null) return false;
        CustomPacketPayload packet;
        try {
            packet = packetFactory.apply(ticket);
        } catch (IllegalArgumentException invalid) {
            history.abandon();
            showNotice("invalid");
            return false;
        }
        if (packet == null) {
            history.abandon();
            return false;
        }
        sendEdit(ticket, packet, null);
        return true;
    }

    private void submit(CanvasEditNetwork.Request request, Op action) {
        if (request != null) sendEdit(request.ticket(), request, action);
    }

    private void sendEdit(Ticket ticket, CustomPacketPayload packet, Op action) {
        reading = false;
        editAction = action;
        responseAt = ticks + RESPONSE_TICKS;
        CanvasEditNetwork.send(ticket, packet);
        updateControls();
    }

    void finishExternalEdit(Result result) {
        if (result == null) history.abandon();
        else if (history.accept(result)) receive(result.view());
    }

    @Override public void tick() {
        ticks++;
        if (level != minecraft.level) jump = null;
        if (ticks % 20 == 0 && (jump != null || currentLine())) AutoUiClient.send(Action.SYNC);
        var reply = DagNetwork.takeReply();
        if (jump != null) {
            receiveJump(DagNetwork.takeJumpReply());
        } else if (!currentLine()) {
            xray.cancelLocate();
            if (editor.snapshot() != null) {
                editor.invalidate("stale");
                canvas.reset();
                refreshLayout();
            }
            history.observe(null, null);
            abandonEdit();
        } else if (history.pending() != null) {
            var result = CanvasEditNetwork.take(history.pending().id());
            if (result != null) receiveEdit(result);
            else if (ticks >= responseAt) timeout();
        } else if (reading) {
            if (reply != null && reply.focusedNode() < 0) {
                reading = false;
                if (!"throttled".equals(reply.diagnostic())) {
                    if (editor.revisionChanged(reply)) editor.deselect();
                    history.observe(reply.lineId(), reply.revision());
                }
                receive(reply);
                if (!"throttled".equals(reply.diagnostic())) xray.confirmRead(reply);
            } else if (ticks >= responseAt) timeout();
        }
        if (ticks >= nextRead && !reading && canRequest()) send(editor.request(Op.READ));
        updateControls();
    }

    private void timeout() {
        xray.cancelLocate();
        showNotice("timeout");
        abandonEdit();
        nextRead = ticks + READ_INTERVAL;
    }

    private void abandonEdit() {
        history.abandon();
        CanvasEditNetwork.clear();
        reading = false;
        editAction = null;
    }

    void jump(PeerView peer) {
        jumpFrom(editor.node(), peer, null);
    }

    void jumpFrom(NodeView node, PeerView peer, dev.autoui.logistics.EdgeDiagnostic.Cause root) {
        if (!ready() || !AutoUiClient.canJump() || node == null || !node.handoff() || !node.peers().contains(peer)) return;
        reading = false;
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
        history.observe(result.lineId(), result.revision());
        canvas.reset();
        refreshLayout();
        centerNode(result.focusedNode());
        int rootEdge = completed.rootEdge(result);
        if (rootEdge >= 0) {
            editor.selectEdge(rootEdge);
            centerNode(completed.rootNode());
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
            if (restoreNode >= 0) {
                editor.focusNode(restoreNode);
                restoreNode = -1;
            }
        }
        refreshQuickTooltip();
        nextRead = ticks + READ_INTERVAL;
        canvas.refreshSearch();
    }

    private void receiveEdit(Result result) {
        var change = history.pending().change();
        if (!history.accept(result)) return;
        var diagnostic = result.view().diagnostic();
        if ("edit_conflict".equals(diagnostic)) editor.deselect();
        else if ("ok".equals(diagnostic) && (editAction == Op.ADD_EDGE || editAction == Op.SET_POLICY || change instanceof Restore)) {
            editor.cancel();
        }
        receive(result.view());
        showNotice("held".equals(diagnostic) ? "pending" : !"ok".equals(diagnostic) ? diagnostic
                : editAction == Op.QUICK_CONNECT ? "quick_connected" : editAction == Op.ADD_NODE ? "relay_added"
                : change instanceof Copy ? "rules_copied" : change instanceof Paste ? "rules_pasted" : "ok");
        editAction = null;
    }

    private void showNotice(String key) {
        notice = key;
        noticeUntil = ticks + NOTICE_TICKS;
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

    void refreshLayout() {
        layout = DagLayout.create(xray.frame(DagLayout.frame(width, height)), editor.snapshot()).pan(layout.panOffset());
        scroll = Math.min(scroll, layout.maxScroll());
    }

    DagLayout graphLayout() { return layout; }
    int graphScroll() { return scroll; }

    void previewMove(int node, CanvasPosition position) {
        layout = DagLayout.create(layout.frame(), editor.snapshot(), node, position).pan(layout.panOffset());
    }

    void resetCanvasPan() { layout = layout.pan(0); }

    void focusCanvasNode(int id) {
        if (!editor.focusNode(id)) return;
        centerNode(id);
        refreshQuickTooltip();
        updateControls();
    }

    private void centerNode(int id) {
        layout = layout.panToNode(id);
        scroll = layout.centerNode(id, scroll);
    }

    void updateControls() {
        var edge = editor.edge();
        var node = editor.node();
        var live = liveState();
        boolean ready = ready(), drafting = editor.mode() == Mode.EDGE_CONFIRM;
        boolean policyOpen = editor.mode() == Mode.EDGE_POLICY, edgeDetails = edge != null && !policyOpen;
        boolean locating = ready && editor.canLocate(freshSnapshot(), jump != null);
        nodeInspector.update(ready, locating);
        boolean nodeDetails = node != null && !drafting && nodeInspector.details();
        for (var entry : edits.entrySet()) entry.getValue().active = ready && editor.request(entry.getKey()) != null;
        var type = edge == null ? null : edge.type();
        boolean filters = edgeDetails && type != MediaType.ENERGY;
        advancedFilter.visible = filters;
        advancedFilter.active = filters && ready && AutoUiClient.canEditFilters();
        edits.get(Op.CLEAR_FILTER).visible = filters && (!edge.allow().isEmpty() || !edge.filter().isEmpty());
        for (var op : List.of(Op.CLEAR_RELAY, Op.TOGGLE_EDGE, Op.REMOVE_EDGE)) edits.get(op).visible = edgeDetails;
        edits.get(Op.REMOVE_NODE).visible = nodeDetails && !DagEditor.registered(node) && editor.layer() == DagLayer.ALL;
        detach.visible = nodeDetails && DagEditor.registered(node);
        detach.active = detach.visible && ready && RegistrarClient.available();
        var run = edits.get(Op.TOGGLE_LINE);
        boolean running = editor.snapshot() != null && editor.snapshot().running();
        boolean canStop = live != null ? live.canStop() : running;
        run.setMessage(t(canStop ? "stop" : "start"));
        run.active &= canStop || live != null && live.runnable();
        run.setTooltip(!running && live != null && live.blockingReason() != BlockingReason.NONE
                ? Tooltip.create(AutoUiClient.blockingText(live.blockingReason())) : null);
        edits.get(Op.TOGGLE_EDGE).setMessage(t(edge != null && edge.enabled() ? "pause_edge" : "enable_edge"));
        devices.active = ready && RegistrarClient.available();
        boolean relay = !canEditPorts() && aimedRelay();
        ports.active = ready && (canEditPorts() && RegistrarClient.available() || relay && editor.addRelay() != null);
        ports.crosshair = relay;
        ports.setMessage(t(relay ? "relay_add" : "ports"));
        ports.setTooltip(relay ? Tooltip.create(t("relay_add_tip")) : null);
        connect.active = ready && editor.canBegin(Mode.EDGE_TARGET);
        bindRelay.active = ready && editor.canBegin(Mode.RELAY_TARGET);
        bindRelay.visible = edgeDetails;
        prevEdge.active = nextEdge.active = editor.hasVisibleEdges();
        recordType.active = editor.layer() == DagLayer.ALL && editor.allowedMedia().size() > 1;
        recordType.setMessage(t("record_type", media(editor.activeMedia())));
        locate.visible = nodeDetails;
        locate.active = locate.visible && locating;
        if (locate.visible) locate.setMessage(node.members().size() > 1 ? t("array.locate_all")
                : Component.translatable("autoui.live.locate"));
        sourceFace.visible = nodeDetails && editor.sourceFace() >= 0;
        sourceFace.active = sourceFace.visible && DagEditor.faces(node, editor.activeMedia(), true).size() > 1;
        sourceFace.setMessage(t("source_face", side(editor.sourceFace())));
        policyToggle.visible = edge != null;
        policyToggle.active = policyOpen || ready && editor.canBegin(Mode.EDGE_POLICY);
        policyToggle.setMessage(t(policyOpen ? "policy.details" : "policy.open"));
        policyToggle.setTooltip(edgeDetails ? Tooltip.create(policySummary(edge).append("\n").append(thresholdSummary(edge))) : null);
        policyWidgets.update(ready, ready);
        canvas.update(ready);
        recordType.visible = !canvas.searching();
        for (var tab : layerTabs.values()) tab.visible = !canvas.searching();
        xray.update(freshSnapshot(), live != null && ready);
    }

    private void refreshQuickTooltip() {
        var tip = t("quick_tooltip");
        if (editor.request(Op.QUICK_CONNECT) != null) {
            var nodes = editor.snapshot().nodes().stream().sorted(Comparator.comparingInt(NodeView::id)).toList();
            for (var node : nodes) tip.append("\n").append(t("node_tooltip", node.id(), nodeName(node)));
        }
        edits.get(Op.QUICK_CONNECT).setTooltip(Tooltip.create(tip));
    }

    private boolean canLocate() { return editor.canLocate(ready() && freshSnapshot(), jump != null); }
    boolean canLocate(int id) { return editor.canLocate(ready() && freshSnapshot(), jump != null, id); }

    void locateNode() {
        if (canLocate()) locate(editor.node(), -1);
    }

    void locateMember(MemberView member) {
        if (canLocate() && editor.node().members().contains(member)) locate(editor.node(), member.id());
    }

    private void locate(NodeView node, int member) {
        AutoUiClient.locateCanvasNode(lineId(), node, member, node.id() == blockedNode(), t("node_tooltip", node.id(), nodeName(node)));
    }

    void openDevices(Tab tab) {
        if (!ready() || !RegistrarClient.available()) return;
        var node = editor.node();
        restoreNode = node == null ? -1 : node.id();
        minecraft.setScreen(new DeviceRegistrarScreen(this, lineId(), tab == Tab.ARRAYS ? null : node,
                editor.allowedMedia(), editor.activeMedia(), tab));
    }

    public void selectPortMedium(MediaType media) { editor.layer(DagLayer.of(media)); }

    private boolean canEditPorts() {
        var node = editor.node();
        return node != null && node.pos() != null && node.deviceId() != null && !DagEditor.isRelay(node) && !node.lost();
    }

    private boolean aimedRelay() {
        if (!(minecraft.hitResult instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK) return false;
        var pos = hit.getBlockPos();
        return minecraft.level != null && minecraft.level.hasChunkAt(pos)
                && DagEditor.STOCK_RELAY.equals(BuiltInRegistries.BLOCK.getKey(minecraft.level.getBlockState(pos).getBlock()));
    }

    private void portAction() {
        if (canEditPorts()) openDevices(Tab.PORTS);
        else if (aimedRelay()) send(editor.addRelay());
    }

    private void pick(Mode mode) {
        if (!ready()) return;
        if (editor.mode() == mode || mode == Mode.EDGE_TARGET && editor.mode() == Mode.EDGE_CONFIRM) editor.cancel();
        else editor.begin(mode);
        updateControls();
    }

    void cycleFace(boolean output) {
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
    @Override public void removed() {
        if (canvas != null) {
            canvas.cancelDrag();
            canvas.releaseFocus();
        }
        if (history.pending() != null) abandonEdit();
    }
    @Override public void renderBackground(GuiGraphics g, int x, int y, float delta) {}

    @Override public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (canvas.keyPressed(key, modifiers)) return true;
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
            setFocused(null);
            if (hit.node() >= 0) {
                if (editor.mode() == Mode.SELECT || ready()) {
                    send(hit.port() == null ? editor.pickNode(hit.node()) : editor.pickPort(hit.port()));
                    if (hit.badge() != null && editor.mode() == Mode.SELECT) nodeInspector.open(hit.badge().kind());
                    else if (hit.port() == null && ready() && editor.mode() == Mode.SELECT) canvas.arm(hit.node(), x, y);
                }
            } else if (hit.edge() >= 0) editor.selectEdge(hit.edge());
            else editor.deselect();
            if (previousMedia != editor.activeMedia()) refreshQuickTooltip();
            updateControls();
            return true;
        }
        boolean handled = super.mouseClicked(x, y, button);
        canvas.afterClick();
        return handled;
    }

    @Override public boolean mouseDragged(double x, double y, int button, double dx, double dy) {
        return button == GLFW.GLFW_MOUSE_BUTTON_LEFT && canvas.drag(x, y) || super.mouseDragged(x, y, button, dx, dy);
    }

    @Override public boolean mouseReleased(double x, double y, int button) {
        return button == GLFW.GLFW_MOUSE_BUTTON_LEFT && canvas.release(x, y) || super.mouseReleased(x, y, button);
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
        int titleLimit = DagXray.titleLimit(layout.frame());
        p.textLine(getTitle(), 8, 9, Math.min(103, titleLimit - 8), c(ACCENT), true);
        var color = RegistrarClient.canvasColor(lineId());
        int lineX = color == null ? 115 : 126;
        if (color != null) p.rect(115, 10, 7, 7, 0xFF000000 | color);
        p.textLine(lineName, lineX, 9, titleLimit - lineX, c(TEXT), true);
        var graph = new DagGraphView(g, p, theme, layout, editor, scroll, xray);
        var hit = DagGraphView.hit(layout, editor.layer(), x, y, scroll);
        boolean fresh = freshSnapshot();
        graph.draw(hit, blockedNode(), blockedEdge(), fresh);
        var tip = new CanvasInspector(p, font, theme, layout.frame().inspector(), editor, nodeInspector)
                .draw(x, y, blockedNode(), blockedEdge());
        var footer = layout.frame().footer();
        var phase = phase();
        var blocker = "paused".equals(phase) ? blockingMessage() : null;
        var feedback = RegistrarClient.feedback();
        var label = feedback != null ? feedback : blocker != null ? blocker : status(phase);
        p.textLine(label, footer.x(), footer.y(), footer.width(), c(blocker != null ? ALERT : statusColor(phase)), false);
        canvas.draw(p);
        super.render(g, x, y, delta);
        if (tip == null && x >= lineX && x < titleLimit && y >= 8 && y < 22 && p.width(lineName, true) > titleLimit - lineX) tip = lineName;
        if (tip == null && footer.contains(x, y)) tip = feedback == null ? blocker : feedback;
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
        if (history.pending() != null) return "applying";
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

    int c(UiTheme.Color role) { return theme.get(role); }

    final class Control extends DagButton {
        Control(Rect box, Component label, Runnable press) { super(box, label, press, DagScreen.this.font); }
        @Override int c(UiTheme.Color role) { return DagScreen.this.c(role); }
        @Override boolean chosen() {
            return selected || layerTab == editor.layer() || this == connect && (editor.mode() == Mode.EDGE_TARGET
                    || editor.mode() == Mode.EDGE_CONFIRM) || this == bindRelay && editor.mode() == Mode.RELAY_TARGET;
        }
    }
}
