package dev.autoui.client.dag;

import dev.autoui.client.AutoUiClient;
import dev.autoui.client.ControllerScreen;
import dev.autoui.client.UiPainter;
import dev.autoui.client.UiTheme;
import dev.autoui.client.dag.DagEditor.Mode;
import dev.autoui.client.dag.DagLayout.Rect;
import dev.autoui.client.registrar.RegistrarClient;
import dev.autoui.client.registrar.DeviceRegistrarScreen;
import dev.autoui.logistics.DagNetwork;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.PeerView;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.PagedWire.GraphState;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.productivity.CanvasEditNetwork;
import dev.autoui.logistics.productivity.CanvasEditNetwork.*;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import org.lwjgl.glfw.GLFW;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

import static dev.autoui.client.UiTheme.Color.*;
import static dev.autoui.client.dag.DagText.*;

public final class DagScreen extends ControllerScreen {
    private Component lineName;
    private final DagEditor editor;
    private final DagSocketDrag wiring;
    private final DagXray xray;
    private final CanvasHistory history;
    private final DagViewport viewport = new DagViewport();
    private boolean panning;
    private final DagRefresh refresh;
    private boolean hadWriteRole;
    private List<UiTheme> themes;
    private UiTheme theme;
    private DagControls controls;
    private DagCanvasTools canvas;
    private DagJump jump;

    public DagScreen(ControllerScreen parent, LineSelection line, int requestedEdge, MediaType initialLayer) {
        super(t("title"), parent);
        this.lineName = Component.literal(line.name());
        this.editor = new DagEditor(line.id());
        this.wiring = new DagSocketDrag(editor);
        this.xray = new DagXray(editor);
        this.refresh = new DagRefresh(editor, viewport, requestedEdge);
        this.editor.layer(DagLayer.of(initialLayer));
        this.history = new CanvasHistory(hostToken());
    }

    public String lineId() { return editor.expectedLine(); }

    @Override public void added() {
        if (!isSessionScreen()) return;
        refresh.reopen();
        jump = null;
        if (history.pending() != null) abandonEdit();
        DagNetwork.clearRead();
        DagNetwork.clearJump();
        syncHost();
    }

    @Override protected void init() {
        wiring.reset();
        themes = UiTheme.available(minecraft.getResourceManager());
        String preferred = UiTheme.preferred();
        theme = themes.stream().filter(option -> option.id().equals(preferred)).findFirst().orElse(themes.getFirst());
        var baseFrame = DagLayout.frame(width, height);
        viewport.resize(xray.frame(baseFrame), editor.snapshot());
        controls = new DagControls(this, editor, viewport, baseFrame, controls);
        xray.init(this, baseFrame, () -> {
            viewport.reflow(xray.frame(baseFrame), editor.snapshot());
            updateControls();
        }, node -> {
            viewport.center(node);
            updateControls();
        });
        canvas = new DagCanvasTools(this, editor, history, viewport, baseFrame, canvas);
        updateControls();
    }

    DagButton control(Rect box, Component label, Runnable press, String tip) {
        var button = addRenderableWidget(new DagButton(box, label, press, font, this::c));
        if (tip != null) button.tooltip(t(tip));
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

    private boolean currentLine() { return liveState() != null; }

    private Snapshot liveState() {
        var live = liveSnapshot();
        return live != null && lineId().equals(live.lineId()) ? live : null;
    }

    private boolean canRequest() { return history.pending() == null && jump == null && AutoUiClient.hasDag() && currentLine(); }

    boolean ready() { return refresh.ready() && canRequest() && !graphChanged(liveState()); }
    boolean writable() { return currentRole().canWrite() && ready(); }

    private boolean graphChanged(Snapshot live) {
        return live != null && editor.snapshot() != null && !Objects.equals(editor.snapshot().revision(), live.graphRevision());
    }

    boolean canToggleLine(Snapshot live) {
        return currentRole().canWrite() && canRequest() && live != null && live.graphRevision() != null
                && (live.canStop() || live.runnable());
    }

    void toggleLine() {
        var live = liveState();
        if (!canToggleLine(live)) return;
        if (live.graphState() == GraphState.DENIED && live.canStop()) {
            sendAction(Action.STOP, live.lineId());
            return;
        }
        history.observe(live.lineId(), live.graphRevision());
        submit(history.begin(new Run(!live.canStop())));
    }

    void send(Request operation) {
        if (operation == null) return;
        if (operation.op() == Op.READ) {
            if (!canRequest() || !lineId().equals(operation.expectedLine())) return;
            xray.beginRead();
            refresh.waitForReply(true);
            DagNetwork.requestRead(hostToken(), operation.expectedLine());
        } else if (operation.op() == Op.TOGGLE_LINE) toggleLine();
        else if (writable()) submit(history.begin(new Apply(operation)));
    }

    void submit(Change change) { if (writable()) submit(history.begin(change)); }
    void restore(boolean redo) { if (writable()) submit(redo ? history.redo() : history.undo()); }

    boolean submitExternal(AdvancedFilterScreen source, Function<Ticket, ? extends CustomPacketPayload> packetFactory) {
        var live = source.submissionView(this);
        if (live == null || !lineId().equals(live.lineId()) || !refresh.ready() || graphChanged(live) || jump != null) return false;
        var ticket = history.beginExternal();
        if (ticket == null) return false;
        CustomPacketPayload packet;
        try {
            packet = packetFactory.apply(ticket);
        } catch (IllegalArgumentException invalid) {
            history.abandon();
            refresh.showNotice("invalid");
            return false;
        }
        if (packet == null) {
            history.abandon();
            return false;
        }
        sendEdit(ticket, packet, live);
        return true;
    }

    private void submit(CanvasEditNetwork.Request request) {
        if (request != null) sendEdit(request.ticket(), request, liveState());
    }

    private void sendEdit(Ticket ticket, CustomPacketPayload packet, Snapshot live) {
        DagNetwork.clearRead();
        refresh.beginEdit(history.pending().change(), live);
        CanvasEditNetwork.send(ticket, packet);
        updateControls();
    }

    void finishExternalEdit(Result result) {
        if (result == null) history.abandon();
        else if (history.accept(result)) receive(result.view());
    }

    @Override public void tick() {
        super.tick();
        refresh.tick();
        boolean writeRole = currentRole().canWrite();
        if (hadWriteRole && !writeRole) editor.cancel();
        hadWriteRole = writeRole;
        if (!writeRole || !minecraft.isWindowActive()) {
            wiring.reset();
            canvas.cancelDrag();
        }
        if (!currentRole().canRead() || jump == null && !currentLine()) {
            jump = null;
            xray.cancelLocate();
            if (editor.snapshot() != null) {
                editor.invalidate("stale");
                canvas.reset();
                viewport.update(null);
            }
            history.observe(null, null);
            abandonEdit();
        } else if (jump != null) {
            receiveJump(DagNetwork.takeJumpReply());
        } else if (history.pending() != null) {
            var result = CanvasEditNetwork.take(history.pending().id());
            if (result != null) receiveEdit(result);
            else if (refresh.expired() && !CanvasEditNetwork.inProgress()) timeout();
        } else if (refresh.reading()) {
            var reply = DagNetwork.takeReply();
            if (reply != null && reply.focusedNode() < 0) {
                boolean admitted = !"throttled".equals(reply.diagnostic());
                if (admitted) {
                    if (editor.revisionChanged(reply)) editor.deselect();
                    history.observe(reply.lineId(), reply.revision());
                }
                receive(reply);
                if (admitted) xray.confirmRead(hostToken(), reply);
            } else if (refresh.expired() && !DagNetwork.readInProgress()) timeout();
        }
        if (refresh.readDue() && canRequest()) send(editor.request(Op.READ));
        updateControls();
    }

    private void timeout() {
        xray.cancelLocate();
        refresh.showNotice(history.pending() == null ? "timeout" : "edit_reply_unknown");
        DagNetwork.clearRead();
        abandonEdit();
        refresh.postponeRead();
    }

    private void abandonEdit() {
        history.abandon();
        if (hasBoundToken()) CanvasEditNetwork.clear();
        refresh.abandon();
    }

    void jump(PeerView peer) {
        jumpFrom(editor.node(), peer, null);
    }

    void jumpFrom(NodeView node, PeerView peer, dev.autoui.logistics.EdgeDiagnostic.Cause root) {
        if (!ready() || !AutoUiClient.canJump() || node == null || !node.handoff() || !node.peers().contains(peer)) return;
        jump = new DagJump(peer, root);
        refresh.waitForReply(false);
        DagNetwork.jump(hostToken(), lineId(), node.id(), peer.lineId(), peer.nodeId());
        updateControls();
    }

    private void receiveJump(DagNetwork.Reply reply) {
        var live = liveSnapshot();
        var result = jump.receive(reply, live == null ? null : live.lineId(), live == null ? null : live.graphRevision());
        if (result == null && (!refresh.expired() || DagNetwork.jumpInProgress() || dev.autoui.logistics.PagedNetwork.inProgress(dev.autoui.logistics.PagedWire.Kind.LIVE))) return;
        var completed = jump;
        jump = null;
        DagNetwork.clearJump();
        refresh.postponeRead();
        if (result == null || !editor.focus(result)) {
            refresh.showNotice(result == null ? "timeout" : result.diagnostic());
            return;
        }
        lineName = Component.literal(live.selection().name());
        refresh.jumped();
        history.observe(result.lineId(), result.revision());
        canvas.reset();
        viewport.rebuild(editor.snapshot());
        if (result.hasTopology()) viewport.center(result.focusedNode());
        else refresh.showNotice(result.graphState().diagnostic());
        int rootEdge = completed.rootEdge(result);
        if (rootEdge >= 0) {
            editor.selectEdge(rootEdge);
            viewport.center(completed.rootNode());
        }
        controls.resetRole();
    }

    private void receive(DagNetwork.Reply reply) {
        refresh.receive(reply);
        canvas.refreshSearch();
    }

    private void receiveEdit(Result result) {
        var change = history.pending().change();
        if (!history.accept(result)) return;
        var diagnostic = result.view().diagnostic();
        var request = change instanceof Apply apply ? apply.operation() : null;
        var op = request == null ? null : request.op();
        boolean ok = "ok".equals(diagnostic);
        if ("edit_conflict".equals(diagnostic)) editor.deselect();
        else if (ok && (op == Op.ADD_EDGE || op == Op.SET_POLICY || change instanceof Restore)) {
            editor.cancel();
        }
        var view = result.view();
        if (view.graphState() != GraphState.PENDING || editor.snapshot() == null
                || !editor.snapshot().hasTopology() || editor.revisionChanged(view)) receive(view);
        if (ok && op == Op.ADD_EDGE) {
            result.view().edges().stream().filter(edge -> edge.from() == request.a() && edge.to() == request.b()
                    && edge.type() == request.mediaType() && edge.fromFace() == request.fromFace()
                    && edge.toFace() == request.toFace()).findFirst().ifPresent(edge -> refresh.selectEdge(edge.id()));
        }
        refresh.edited(change, result);
    }

    void updateControls() {
        var live = liveState();
        boolean allowed = canRequest(), ready = ready(), fresh = freshSnapshot(), writable = currentRole().canWrite() && ready;
        boolean world = canLocateInWorld();
        controls.update(ready, writable, allowed, ready && world && editor.canLocate(fresh, jump != null), live, canvas.searching());
        canvas.update(writable);
        xray.update(fresh, world && DagRefresh.currentLive(editor.snapshot(), live) != null && ready);
    }

    private boolean canLocate() { return editor.canLocate(ready() && freshSnapshot() && canLocateInWorld(), jump != null); }
    boolean canLocate(int id) { return editor.canLocate(ready() && freshSnapshot() && canLocateInWorld(), jump != null, id); }

    void locateNode() {
        if (canLocate()) locate(editor.node(), -1);
    }

    void locateMember(MemberView member) {
        if (canLocate() && editor.node().members().contains(member)) locate(editor.node(), member.id());
    }

    private void locate(NodeView node, int member) {
        AutoUiClient.locateCanvasNode(hostToken(), lineId(), node, member, node.id() == blockedNode(liveState()),
                t("node_tooltip", node.id(), nodeName(node)));
    }

    void openDevices(String device, int targetArray) {
        if (!canRequest() || !RegistrarClient.available() || (device != null || targetArray >= 0) && !writable()) return;
        var node = editor.node();
        refresh.rememberNode(node == null ? -1 : node.id());
        showChild(new DeviceRegistrarScreen(this, lineId(), editor.allowedMedia(), editor.activeMedia(), device, targetArray));
    }

    void openDevice(UUID id) { if (id != null) openDevices(id.toString(), -1); }

    void openFilter() {
        var edge = editor.edge();
        if (ready() && AutoUiClient.canEditFilters() && edge != null && edge.type() != MediaType.ENERGY) {
            showChild(new AdvancedFilterScreen(this, theme, editor.snapshot(), edge));
        }
    }

    boolean aimedRelay() {
        if (!(minecraft.hitResult instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK) return false;
        var pos = hit.getBlockPos();
        return minecraft.level != null && minecraft.level.hasChunkAt(pos)
                && DagEditor.STOCK_RELAY.equals(BuiltInRegistries.BLOCK.getKey(minecraft.level.getBlockState(pos).getBlock()));
    }

    void cycleTheme() {
        theme = themes.get((themes.indexOf(theme) + 1) % themes.size());
        UiTheme.savePreference(theme.id());
    }

    Component themeName() {
        String key = "theme." + theme.id();
        return I18n.exists("autoui.dag." + key) ? t(key) : theme.name();
    }

    @Override public void removed() {
        panning = false;
        if (hasBoundToken()) {
            DagNetwork.clearRead();
            DagNetwork.clearJump();
        }
        wiring.reset();
        xray.cancelLocate();
        if (canvas != null) {
            canvas.cancelDrag();
            canvas.releaseFocus();
        }
        if (history.pending() != null) abandonEdit();
        super.removed();
    }
    @Override public void renderBackground(GuiGraphics g, int x, int y, float delta) {}

    @Override public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (wiring.captured()) {
            if (key == GLFW.GLFW_KEY_ESCAPE) wiring.cancel();
            return true;
        }
        if (canvas.keyPressed(key, modifiers)) return true;
        if (key == GLFW.GLFW_KEY_ESCAPE && editor.cancel()) {
            updateControls();
            return true;
        }
        if ((key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER) && controls.policy.submitAmount()) return true;
        return super.keyPressed(key, scanCode, modifiers);
    }

    @Override public boolean mouseClicked(double x, double y, int button) {
        if (wiring.captured()) return true;
        var layout = viewport.layout();
        if (button == GLFW.GLFW_MOUSE_BUTTON_MIDDLE && layout.frame().graph().contains(x, y)) {
            panning = true;
            return true;
        }
        if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT && layout.frame().graph().contains(x, y)) {
            if (graphNotice(liveState()) != null) return true;
            setFocused(null);
            int scroll = viewport.scroll();
            var hit = DagGraphView.hit(layout, editor.layer(), x, y, scroll);
            if (wiring.press(layout, scroll, x, y, writable(), controls.connectionRole())) canvas.cancelDrag();
            else if (hit.node() >= 0) {
                if (editor.mode() != Mode.RELAY_TARGET || writable()) {
                    send(editor.pickNode(hit.node()));
                    if (hit.badge() != null && editor.mode() == Mode.SELECT) controls.nodes.open(hit.badge().kind());
                    else if (hit.port() == null && writable() && editor.mode() == Mode.SELECT) canvas.arm(hit.node(), x, y);
                }
            } else if (hit.edge() >= 0) editor.selectEdge(hit.edge());
            else editor.deselect();
            updateControls();
            return true;
        }
        boolean handled = super.mouseClicked(x, y, button);
        canvas.afterClick();
        return handled;
    }

    @Override public boolean mouseDragged(double x, double y, int button, double dx, double dy) {
        if (panning && button == GLFW.GLFW_MOUSE_BUTTON_MIDDLE) {
            viewport.move(dx, dy);
            return true;
        }
        if (wiring.captured()) {
            wiring.update(viewport.layout(), viewport.scroll(), x, y, writable());
            return true;
        }
        return button == GLFW.GLFW_MOUSE_BUTTON_LEFT && canvas.drag(x, y) || super.mouseDragged(x, y, button, dx, dy);
    }

    @Override public boolean mouseReleased(double x, double y, int button) {
        if (panning && button == GLFW.GLFW_MOUSE_BUTTON_MIDDLE) {
            panning = false;
            return true;
        }
        if (wiring.captured()) {
            if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT) send(wiring.release(viewport.layout(), viewport.scroll(), x, y, writable()));
            return true;
        }
        return button == GLFW.GLFW_MOUSE_BUTTON_LEFT && canvas.release(x, y) || super.mouseReleased(x, y, button);
    }

    @Override public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        return wiring.captured() || (hasControlDown() ? viewport.zoomAt(x, y, vertical) : viewport.scrollAt(x, y, vertical))
                || super.mouseScrolled(x, y, horizontal, vertical);
    }

    @Override public void render(GuiGraphics g, int x, int y, float delta) {
        var p = new UiPainter(g, font);
        p.rect(0, 0, width, height, c(BACKGROUND));
        var layout = viewport.layout();
        int scroll = viewport.scroll();
        int titleLimit = DagXray.titleLimit(layout.frame());
        p.textLine(getTitle(), 8, 9, Math.min(103, titleLimit - 8), c(ACCENT), true);
        var color = RegistrarClient.canvasColor(lineId());
        int lineX = color == null ? 115 : 126;
        if (color != null) p.rect(115, 10, 7, 7, 0xFF000000 | color);
        p.textLine(lineName, lineX, 9, titleLimit - lineX, c(TEXT), true);
        wiring.update(layout, scroll, x, y, writable() && !canvas.dragging());
        var graph = new DagGraphView(g, p, theme, layout, editor, scroll, xray, wiring);
        var hit = DagGraphView.hit(layout, editor.layer(), x, y, scroll);
        boolean fresh = freshSnapshot();
        var live = liveState();
        int blockedNode = blockedNode(live), blockedEdge = blockedEdge(live);
        var topologyNotice = graphNotice(live);
        graph.draw(hit, blockedNode, blockedEdge, fresh, topologyNotice, x, y);
        var tip = topologyNotice != null ? null : new CanvasInspector(p, font, theme, layout.frame().inspector(), editor, controls.nodes)
                .draw(x, y, blockedNode, blockedEdge);
        var footer = layout.frame().footer();
        var phase = phase(live);
        var blocker = "paused".equals(phase) ? blockingMessage(live, blockedNode, blockedEdge) : null;
        var feedback = DagRefresh.edgeToggleNotice(phase) ? status(phase) : RegistrarClient.feedback();
        var footerTip = blocker != null ? blocker : feedback;
        boolean restart = DagRefresh.restartNotice(phase);
        p.textLine(footerTip != null ? footerTip : status(phase), footer.x(), footer.y(), footer.width(),
                c(blocker != null ? ALERT : statusColor(phase)), restart);
        canvas.draw(p);
        super.render(g, x, y, delta);
        if (tip == null && x >= lineX && x < titleLimit && y >= 8 && y < 22 && p.width(lineName, true) > titleLimit - lineX) tip = lineName;
        if (tip == null && footer.contains(x, y)) tip = footerTip;
        if (tip != null) {
            g.renderTooltip(font, font.split(tip, Math.min(width - 20, 220)), x, y);
        } else if (topologyNotice == null && (tip = graph.tooltip(hit, fresh)) != null) {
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
        return refresh.fresh() && jump == null && currentLine() && !graphChanged(liveState());
    }

    private String graphNotice(Snapshot live) {
        var view = editor.snapshot();
        if (!currentLine()) return "stale";
        if (view != null && !graphChanged(live)) return view.hasTopology() ? null : view.graphState().diagnostic();
        if (live != null && !live.hasTopology()) return live.graphState().diagnostic();
        return DagNetwork.readInProgress() ? GraphState.PENDING.diagnostic() : "connecting";
    }

    private String phase(Snapshot live) {
        if (!AutoUiClient.hasDag()) return "unavailable";
        if (jump != null) return "applying";
        if (!currentLine()) return "stale";
        if (history.pending() != null) return "applying";
        return refresh.phase(live);
    }

    private int blockedNode(Snapshot live) {
        var graph = editor.snapshot();
        return graph != null && graph.blockedNode() >= 0 ? graph.blockedNode() : live == null ? -1 : live.blockedNode();
    }

    private int blockedEdge(Snapshot live) {
        var graph = editor.snapshot();
        return graph != null && graph.blockedEdge() >= 0 ? graph.blockedEdge() : live == null ? -1 : live.blockedEdge();
    }

    private Component blockingMessage(Snapshot live, int node, int edge) {
        var reason = DagRefresh.startBlocker(editor.snapshot(), live);
        if (reason == BlockingReason.NONE) return null;
        var message = AutoUiClient.blockingText(reason).copy();
        if (node >= 0) message.append(" ").append(Component.translatable("autoui.live.blocked_node", node));
        if (edge >= 0) message.append(" ").append(Component.translatable("autoui.live.blocked_edge", edge));
        return message;
    }

    int c(UiTheme.Color role) { return theme.get(role); }
}
