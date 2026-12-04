package dev.autoui.client.dag;

import dev.autoui.canvas.CanvasCable;
import dev.autoui.client.UiPainter;
import dev.autoui.client.UiTheme;
import dev.autoui.client.dag.DagLayout.PortGroup;
import dev.autoui.client.registrar.RegistrarClient;
import net.minecraft.Util;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;

import static dev.autoui.client.UiTheme.Color.*;
import static dev.autoui.client.dag.DagText.*;

record DagGraphView(GuiGraphics g, UiPainter p, UiTheme theme, DagLayout layout, DagEditor editor, int scroll,
                    DagXray xray, DagSocketDrag wiring) {
    record Hit(PortGroup port, int node, int edge, DagBadge badge) {}

    static Hit hit(DagLayout layout, DagLayer layer, double x, double y, int scroll) {
        var port = layout.portAt(x, y, scroll, layer);
        if (port == null && layout.frame().graph().contains(x, y)) {
            for (var node : layout.visible(scroll).nodes()) {
                if (!layer.includes(node.view())) continue;
                for (var badge : node.badges()) {
                    if (badge.box().contains(x, y + scroll)) return new Hit(null, node.id(), -1, badge);
                }
            }
        }
        int node = port == null ? layout.nodeAt(x, y, scroll, layer) : port.node();
        int edge = node < 0 ? layout.edgeAt(x, y, scroll, layer) : -1;
        return new Hit(port, node, edge, null);
    }

    void draw(Hit hit, int blockedNode, int blockedEdge, boolean fresh, String topologyNotice, int x, int y) {
        var board = layout.frame().board();
        var graph = layout.frame().graph();
        p.frame(board.x(), board.y(), board.width(), board.height(), 4, c(LINE), c(CANVAS));
        if (topologyNotice != null) {
            p.textLine(status(topologyNotice), graph.x() + 8, board.y() + 8, graph.width() - 16,
                    c(statusColor(topologyNotice)), false);
            return;
        }
        if (!layout.hasNodes(editor.layer())) {
            p.textLine(t(layout.layers() == 0 ? "empty" : "empty_layer"), graph.x() + 8, board.y() + 8,
                    graph.width() - 16, c(MUTED), false);
            return;
        }
        p.rect(graph.x(), graph.y() - 1, graph.width(), 1, c(LINE));
        for (int layer = layout.firstColumnAt(graph.x()), end = layout.firstColumnAt(graph.right()); layer < end; layer++) {
            int center = layout.columnX(layer);
            var title = t("layer", layer + 1);
            int labelWidth = p.width(title, false);
            p.textLine(title, center - labelWidth / 2, board.y() + 6, labelWidth, c(MUTED), false);
            p.rect(center, graph.y(), 1, graph.height(), c(GRID));
        }
        var choice = editor.edge();
        int selectedEdge = choice == null ? -1 : choice.id();
        g.enableScissor(graph.x(), graph.y(), graph.right(), graph.bottom());
        try {
            g.pose().pushPose();
            g.pose().translate(0, -scroll, 0);
            try {
                for (var wire : layout.visible(scroll).wires()) {
                    if (wire.id() != selectedEdge) drawWire(wire, false, hit.edge() == wire.id(), blockedEdge, fresh);
                }
                for (var wire : layout.visible(scroll).wires()) {
                    if (wire.id() == selectedEdge) drawWire(wire, true, false, blockedEdge, fresh);
                }
                if (wiring.type() != null) {
                    var preview = wiring.path(layout, scroll, x, y);
                    p.path(preview, 3.6, c(PANEL), false);
                    p.path(preview, 1.8, c(mediaColor(wiring.type())), false);
                }
                for (var node : layout.visible(scroll).nodes()) {
                    if (editor.layer().includes(node.view())) drawNode(node, hit, node.id() == blockedNode);
                }
            } finally {
                g.pose().popPose();
            }
            if (wiring.picker() != null) drawPicker(wiring.picker());
        } finally {
            g.disableScissor();
        }
        if (layout.maxScroll() > 0) {
            int thumb = Math.max(10, graph.height() * graph.height() / (graph.height() + layout.maxScroll()));
            int offset = (graph.height() - thumb) * scroll / layout.maxScroll();
            p.rect(graph.right() - 3, graph.y() + offset, 2, thumb, c(MUTED));
        }
    }

    private void drawWire(DagLayout.Wire wire, boolean selected, boolean hovered, int blockedEdge, boolean fresh) {
        var edge = editor.edge(wire.id());
        if (edge == null) return;
        int medium = c(mediaColor(wire.type()));
        boolean blocked = blockedEdge == edge.id() || "lost".equals(edge.state());
        boolean emphasized = selected || hovered || blocked;
        if (xray.active()) {
            var sample = xray.sample(edge.id(), fresh);
            boolean matches = xray.matches(sample);
            int color = c(matches ? DagXray.color(sample) : TRACK);
            double width = matches ? xray.thickness(edge, sample) : 1.1;
            if (selected || hovered || blocked && matches) {
                p.path(wire.path(), width + 1.8, c(blocked ? ALERT : TEXT), wire.dashed());
            }
            boolean fault = sample != null && sample.state() == dev.autoui.logistics.EdgeDiagnostic.State.FAULTED;
            p.path(wire.path(), width, color, wire.dashed() || fault);
            p.path(wire.arrow(), 1.5, color, false);
            if (matches && sample != null) {
                if (sample.state() == dev.autoui.logistics.EdgeDiagnostic.State.FLOWING) pulse(wire, color);
                else if (sample.cause() != null) DagXray.mark(p, wire, color);
            }
            return;
        }
        if (emphasized) p.path(wire.path(), 3.8, c(blocked ? ALERT : TEXT), wire.dashed());
        int color = edge.enabled() || emphasized ? medium : (medium & 0xffffff) | 0xa0000000;
        p.path(wire.path(), emphasized ? 1.9 : edge.enabled() ? 1.5 : 1.1, color, wire.dashed());
        p.path(wire.arrow(), emphasized ? 1.8 : 1.35, color, false);
        if (editor.flowing(edge.id(), fresh)) pulse(wire, medium);
    }

    private void pulse(DagLayout.Wire wire, int color) {
        double phase = ((Util.getMillis() + wire.id() * 97L) % 850) / 850.0;
        p.pulse(CanvasCable.pointAt(wire.path(), phase), (color & 0xffffff) | 0x58000000, color);
    }

    private void drawNode(DagLayout.Node node, Hit hit, boolean blocked) {
        var view = node.view();
        var box = node.box();
        var selected = editor.node();
        boolean chosen = selected != null && node.id() == selected.id();
        boolean hover = node.id() == hit.node() && !wiring.captured();
        boolean candidate = editor.mode() == DagEditor.Mode.RELAY_TARGET && DagEditor.isRelay(view);
        p.frame(box.x(), box.y(), box.width(), box.height(), 4,
                c(blocked || DagBadge.primaryLost(view) ? ALERT : chosen ? ACCENT : hover || candidate ? NUMBER : LINE),
                c(chosen || hover ? HOVER : SURFACE));
        drawNodeLabel(node);
        for (var port : node.ports()) {
            if (editor.layer().includes(port.type())) drawPort(port, port.equals(hit.port()));
        }
        for (var badge : node.badges()) drawBadge(badge, badge.equals(hit.badge()));
    }

    private void drawBadge(DagBadge badge, boolean hover) {
        var box = badge.box();
        int ink = c(badge.tone());
        p.frame(box.x(), box.y(), box.width(), box.height(), 3, ink, c(hover ? HOVER : PANEL));
        var label = Component.literal(badge.label());
        if (badge.warning()) {
            var warning = label.copy().append("!");
            if (p.width(warning, true) <= box.width() - 2) label = warning;
            else p.rect(box.right() - 2, box.y() + 2, 1, 3, ink);
        }
        int inset = Math.max(0, (box.width() - p.width(label, true)) / 2);
        p.textLine(label, box.x() + inset, box.y() + 1, box.width() - inset, ink, true);
    }

    private void drawNodeLabel(DagLayout.Node node) {
        var view = node.view();
        var box = node.box();
        boolean lost = DagBadge.primaryLost(view);
        var id = Component.literal((box.width() < 23 ? "" : "#") + node.id() + (lost ? "!" : ""));
        int idColor = c(lost ? ALERT : DagEditor.isRelay(view) ? SIGNAL : NUMBER);
        var block = view.block();
        var item = block != null && BuiltInRegistries.BLOCK.containsKey(block)
                ? BuiltInRegistries.BLOCK.get(block).asItem().getDefaultInstance() : ItemStack.EMPTY;
        int inset = box.width() >= 62 && !item.isEmpty() ? 23 : 5;
        var name = nodeName(view);
        if (box.width() < 43 || RegistrarClient.arrayName(node.id()) == null
                && !item.isEmpty() && p.width(name, false) > box.width() - inset - 4) {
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
            p.textLine(id, box.x() + Math.max(1, (box.width() - p.width(id, true)) / 2), box.y() + (item.isEmpty() ? 8 : 13),
                    box.width() - 2, idColor, true);
            return;
        }
        if (inset == 23) g.renderItem(item, box.x() + 4, box.y() + 4);
        p.textLine(id, box.x() + inset, box.y() + 3, box.width() - inset - 4, idColor, true);
        p.textLine(name, box.x() + inset, box.y() + 13, box.width() - inset - 4, c(TEXT), false);
    }

    private void drawPort(PortGroup port, boolean hover) {
        int cx = (int) port.center().x(), cy = (int) port.center().y(), color = c(mediaColor(port.type()));
        boolean compatible = wiring.compatible(port);
        boolean expanded = wiring.picker() != null && port.equals(wiring.picker().port());
        boolean emphasized = wiring.source(port) || expanded || hover && (compatible || !wiring.captured());
        int h = port.faces().size() > 1 ? 5 : 4;
        if (emphasized || compatible) p.frame(cx - 3, cy - 3, 7, 6, 2, emphasized ? c(TEXT) : color, c(CANVAS));
        p.frame(cx - 1, cy - 2, 3, h, 1, color, port.output() || compatible ? color : c(CANVAS));
    }

    private void drawPicker(DagSocketDrag.Picker picker) {
        var panel = picker.box();
        int medium = c(mediaColor(picker.port().type()));
        p.frame(panel.x(), panel.y(), panel.width(), panel.height(), 3, medium, c(PANEL));
        for (var cell : picker.cells()) {
            var box = cell.box();
            boolean hover = cell.enabled() && cell.face() == wiring.hoveredFace();
            p.frame(box.x() + 1, box.y() + 1, box.width() - 2, box.height() - 2, 2,
                    hover ? medium : c(LINE), c(hover ? HOVER : SURFACE));
            var label = side(cell.face());
            int inset = Math.max(2, (box.width() - p.width(label, false)) / 2);
            p.textLine(label, box.x() + inset, box.y() + (box.height() - 9) / 2,
                    box.width() - inset - 2, cell.enabled() ? c(TEXT) : c(MUTED), false);
        }
    }

    Component tooltip(Hit hit, boolean fresh) {
        if (wiring.captured() || wiring.picker() != null) return null;
        var node = editor.visibleNode(hit.node());
        if (node != null) {
            if (hit.badge() != null) {
                if (hit.badge().kind() == DagBadge.Kind.ARRAY) {
                    return t("array.summary", node.members().stream().filter(DagBadge::healthy).count(), node.members().size());
                }
                var visible = t("handoff.visible", node.peers().size());
                if (hit.badge().warning()) visible.append("\n").append(t(hit.badge().tone() == ALERT
                        ? "handoff.state.blocked" : "handoff.state.paused"));
                return visible;
            }
            var label = t("node_tooltip", node.id(), nodeName(node));
            if (DagBadge.primaryLost(node)) label.append("\n").append(t("array.member.lost"));
            var port = hit.port();
            return port == null ? label : label.append("\n").append(t(port.output() ? "port_out" : "port_in",
                    media(port.type()), sides(port.faces())));
        }
        var edge = editor.edge(hit.edge());
        if (edge != null && xray.active()) return xray.tooltip(edge, fresh);
        return edge == null ? null : edgeTitle(edge).append("\n").append(movement(edge))
                .append("\n").append(edgeFaces(edge)).append("\n").append(policySummary(edge))
                .append("\n").append(thresholdSummary(edge)).append("\n").append(status(edge.state()));
    }

    private int c(UiTheme.Color role) { return theme.get(role); }
}
