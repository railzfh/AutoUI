package dev.autoui.client.dag;

import dev.autoui.client.AutoUiClient;
import dev.autoui.client.UiPainter;
import dev.autoui.client.UiTheme;
import dev.autoui.client.dag.DagLayout.NodeControls;
import dev.autoui.client.dag.DagLayout.PagedRows;
import dev.autoui.client.dag.DagLayout.Rect;
import dev.autoui.client.dag.DagScreen.Control;
import dev.autoui.client.registrar.RegistrarClient;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.PeerView;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static dev.autoui.client.UiTheme.Color.*;
import static dev.autoui.client.dag.DagText.*;

final class DagNodeInspector {
    static final int TAB_PADDING = 1;
    private enum Tab { DETAILS, PEERS, ARRAY }

    private final DagScreen screen;
    private final DagEditor editor;
    private final NodeControls layout;
    private final List<Control> tabs, dispatch;
    private final Pager peers, members;
    private final Control toggle, add, locateAll;
    private final List<Control> jumpButtons = new ArrayList<>(), locateButtons = new ArrayList<>(), removeButtons = new ArrayList<>();
    private List<PeerView> peerRows = List.of();
    private List<MemberView> memberRows = List.of();
    private Tab tab = Tab.DETAILS;
    private String line;
    private int device = -1;

    DagNodeInspector(DagScreen screen, DagEditor editor, NodeControls layout, DagNodeInspector previous) {
        this.screen = screen;
        this.editor = editor;
        this.layout = layout;
        tabs = List.of(tab(Tab.DETAILS, "node.tab"), tab(Tab.PEERS, "handoff.tab"), tab(Tab.ARRAY, "array.tab"));
        dispatch = List.of(mode(ParallelDispatchMode.ROUND_ROBIN, "array.rotate", "array.round_robin"),
                mode(ParallelDispatchMode.PRIORITY_FILL, "array.priority", "array.priority_fill"));
        peers = new Pager(layout.peers());
        members = new Pager(layout.members());
        if (previous != null) {
            tab = previous.tab;
            line = previous.line;
            device = previous.device;
            peers.page = previous.peers.page;
            members.page = previous.members.page;
        }
        toggle = screen.control(layout.action(), Component.empty(), () -> screen.send(editor.request(Op.TOGGLE_HANDOFF)), null);
        var arrayActions = layout.action().split(1, 1);
        add = screen.control(arrayActions.getFirst(), t("array.add"),
                () -> screen.openDevices(null, RegistrarClient.canvasArray(editor.expectedLine(), editor.node().id())), "array.add_tip");
        locateAll = screen.control(arrayActions.getLast(), t("array.locate_all"), screen::locateNode, "array.locate_all");
        add.padding = locateAll.padding = TAB_PADDING;
        for (var row : layout.peers().rows()) {
            int i = jumpButtons.size();
            jumpButtons.add(screen.control(row.actions().getFirst(), Component.literal(">"),
                    () -> screen.jump(peerRows.get(i)), "handoff.jump"));
        }
        for (var row : layout.members().rows()) {
            int i = locateButtons.size();
            var locate = screen.control(row.actions().getFirst(), t("array.locate"),
                    () -> screen.locateMember(memberRows.get(i)), "array.locate");
            locate.crosshair = true;
            locateButtons.add(locate);
            removeButtons.add(screen.control(row.actions().getLast(), Component.literal("-"),
                    () -> remove(memberRows.get(i)), "array.remove"));
        }
    }

    private Control tab(Tab value, String key) {
        var button = screen.control(layout.tabs().get(value.ordinal()), t(key), () -> {
            tab = value;
            screen.updateControls();
        }, null);
        button.padding = TAB_PADDING;
        return button;
    }

    private Control mode(ParallelDispatchMode mode, String label, String tip) {
        int i = mode.ordinal();
        return screen.control(layout.dispatch().get(i), t(label),
                () -> screen.send(editor.nodeRequest(Op.SET_DISPATCH, i)), tip);
    }

    private void syncSelection() {
        var node = editor.node();
        int id = node != null && editor.mode() == DagEditor.Mode.SELECT && !DagEditor.isRelay(node) ? node.id() : -1;
        if (id != device || !Objects.equals(line, editor.expectedLine())) {
            device = id;
            line = editor.expectedLine();
            peers.page = members.page = 0;
            tab = Tab.DETAILS;
        }
    }

    void open(DagBadge.Kind badge) {
        syncSelection();
        if (hasTabs()) tab = badge == DagBadge.Kind.HANDOFF ? Tab.PEERS : Tab.ARRAY;
    }

    boolean hasTabs() { return device >= 0; }

    boolean details() { return tab == Tab.DETAILS; }

    void update(boolean ready, boolean canLocate) {
        syncSelection();
        var node = editor.node();
        boolean showPeers = hasTabs() && tab == Tab.PEERS, showMembers = hasTabs() && tab == Tab.ARRAY;
        for (int i = 0; i < tabs.size(); i++) {
            var button = tabs.get(i);
            button.selected = i == tab.ordinal();
            show(button, hasTabs(), true);
        }
        for (int i = 0; i < dispatch.size(); i++) {
            var button = dispatch.get(i);
            button.selected = showMembers && i == node.mode().ordinal();
            show(button, showMembers, ready && editor.nodeRequest(Op.SET_DISPATCH, i) != null);
        }
        peerRows = peers.update(showPeers ? node.peers() : List.of(), showPeers);
        memberRows = members.update(showMembers ? node.members() : List.of(), showMembers);
        boolean canJump = !peerRows.isEmpty() && ready && AutoUiClient.canJump();
        for (int i = 0; i < jumpButtons.size(); i++) show(jumpButtons.get(i), i < peerRows.size(), canJump);
        for (int i = 0; i < locateButtons.size(); i++) {
            var member = i < memberRows.size() ? memberRows.get(i) : null;
            show(locateButtons.get(i), member != null, canLocate && member != null && member.pos() != null);
            boolean registered = member != null && member.deviceId() != null;
            show(removeButtons.get(i), member != null && (registered || member.id() != 0), ready && member != null
                    && (registered ? RegistrarClient.available() : editor.nodeRequest(Op.REMOVE_MEMBER, member.id()) != null));
        }
        if (showPeers) toggle.setMessage(t(node.handoff() ? "handoff.disable" : "handoff.enable"));
        show(toggle, showPeers, ready && editor.request(Op.TOGGLE_HANDOFF) != null);
        boolean canJoin = showMembers && DagEditor.registered(node)
                && RegistrarClient.canvasArray(editor.expectedLine(), node.id()) >= 0;
        show(add, canJoin, ready && RegistrarClient.available());
        show(locateAll, showMembers && node.members().size() > 1, canLocate);
    }

    private void remove(MemberView member) {
        if (member.deviceId() != null) screen.openDevice(member.deviceId());
        else screen.send(editor.nodeRequest(Op.REMOVE_MEMBER, member.id()));
    }

    Component draw(UiPainter painter, UiTheme theme, int x, int y) {
        Component tooltip = null;
        if (tab == Tab.PEERS) {
            peers.draw(painter, theme);
            if (peerRows.isEmpty()) {
                var area = peers.layout.pager();
                int left = area.getFirst().x() + 2;
                painter.textLine(t(editor.node().handoff() ? "handoff.empty" : "handoff.off"),
                        left, layout.peers().rows().getFirst().text().y() + 2, area.getLast().right() - left - 2,
                        theme.get(MUTED), false);
            }
            for (int i = 0; i < peerRows.size(); i++) {
                var row = layout.peers().rows().get(i).text();
                var peer = peerRows.get(i);
                var title = t("node_tooltip", peer.nodeId(), Component.literal(peer.name()));
                var state = peerState(peer);
                var reason = peerReason(peer);
                drawLine(painter, row, 0, title, theme.get(TEXT), true);
                drawLine(painter, row, 11, Component.literal(DagBadge.arrow(peer.direction()) + " ").append(state),
                        theme.get(DagBadge.peerTone(peer)), true);
                if (reason != null) drawLine(painter, row, 22, reason, theme.get(MUTED), false);
                if (row.contains(x, y)) {
                    var tip = title.append("\n").append(peerDirection(peer)).append(" / ").append(state);
                    tooltip = reason == null ? tip : tip.append("\n").append(reason);
                }
            }
        } else if (tab == Tab.ARRAY) {
            members.draw(painter, theme);
            for (int i = 0; i < memberRows.size(); i++) {
                var row = layout.members().rows().get(i).text();
                var member = memberRows.get(i);
                var title = memberTitle(member);
                var state = memberState(member);
                var position = member.pos();
                var coordinates = position == null ? Component.empty()
                        : Component.literal(position.getX() + ", " + position.getY() + ", " + position.getZ());
                drawLine(painter, row, 0, title.copy().append(" ").append(state),
                        theme.get(DagBadge.healthy(member) ? ACCENT : ALERT), true);
                drawLine(painter, row, 11, coordinates, theme.get(TEXT), false);
                if (row.contains(x, y)) {
                    tooltip = title.copy().append(" / ").append(state).append("\n").append(coordinates);
                }
            }
        }
        return tooltip;
    }

    private static void drawLine(UiPainter painter, Rect row, int y, Component label, int ink, boolean bold) {
        painter.textLine(label, row.x(), row.y() + y + 1, row.width(), ink, bold);
    }

    private static void show(Control control, boolean visible, boolean active) {
        control.visible = visible;
        control.active = visible && active;
    }

    private final class Pager {
        final PagedRows layout;
        final Control prev, next;
        int page, count;

        Pager(PagedRows layout) {
            this.layout = layout;
            prev = screen.control(layout.pager().getFirst(), Component.literal("<"), () -> change(-1), "page.previous");
            next = screen.control(layout.pager().getLast(), Component.literal(">"), () -> change(1), "page.next");
        }

        private void change(int amount) {
            page += amount;
            screen.updateControls();
        }

        <T> List<T> update(List<T> entries, boolean visible) {
            count = visible ? layout.pageCount(entries.size()) : 0;
            if (visible) page = Math.clamp(page, 0, count - 1);
            show(prev, visible && !entries.isEmpty(), page > 0);
            show(next, visible && !entries.isEmpty(), page + 1 < count);
            return layout.slice(entries, page);
        }

        void draw(UiPainter painter, UiTheme theme) {
            if (!prev.visible) return;
            var box = layout.pager().get(1);
            var label = Component.literal((page + 1) + "/" + count);
            int inset = Math.max(0, (box.width() - painter.width(label, true)) / 2);
            painter.textLine(label, box.x() + inset, box.y() + 3, box.width() - inset, theme.get(MUTED), true);
        }
    }
}
