package dev.autoui.client.dag;

import dev.autoui.client.UiPainter;
import dev.autoui.client.UiTheme;
import dev.autoui.client.dag.DagLayout.Rect;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.client.gui.Font;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.BlockHitResult;

import static dev.autoui.client.UiTheme.Color.*;
import static dev.autoui.client.dag.DagText.*;

record CanvasInspector(UiPainter p, Font font, UiTheme theme, Rect box, DagEditor editor, DagNodeInspector nodes) {
    Component draw(int mouseX, int mouseY, ClientLevel level, BlockHitResult aim, int blockedNode, int blockedEdge) {
        p.frame(box.x(), box.y(), box.width(), box.height(), 4, theme.get(LINE), theme.get(PANEL));
        var edge = editor.edge();
        if (edge == null) {
            var title = t(editor.mode() == DagEditor.Mode.EDGE_CONFIRM ? "policy.new_link" : "inspector");
            p.textLine(title, box.x() + 8, box.y() + 7, box.width() - 58, theme.get(ACCENT), true);
        }
        if (editor.policy() != null) return drawPolicy(edge, mouseX, mouseY);
        if (edge != null) return drawEdge(edge, mouseX, mouseY, edge.id() == blockedEdge);
        var node = editor.node();
        if (node != null) return nodes.details() ? drawNode(node, mouseX, mouseY, node.id() == blockedNode)
                : nodes.draw(p, theme, mouseX, mouseY);
        line(t("no_selection"), 23, MUTED, false);
        if (level != null && aim != null && level.hasChunkAt(aim.getBlockPos())) {
            line(t("world_target"), 47, MUTED, false);
            line(level.getBlockState(aim.getBlockPos()).getBlock().getName(), 59, TEXT, true);
            line(side(aim.getDirection()), 71, MUTED, false);
        }
        return null;
    }

    private Component drawPolicy(EdgeView edge, int x, int y) {
        if (edge != null) {
            line(edgeTitle(edge), 23, mediaColor(edge.type()), true);
            line(edgeFaces(edge), 38, TEXT, false);
            return over(x, y, 35, 16) ? edgeFaces(edge) : null;
        }
        var source = editor.node();
        var target = editor.target();
        line(t("policy.endpoints", source.id(), target.id(), media(editor.activeMedia())), 23,
                mediaColor(editor.activeMedia()), true);
        return over(x, y, 21, 12) ? t("node_tooltip", source.id(), nodeName(source))
                .append("\n").append(t("target_device", target.id(), nodeName(target))) : null;
    }

    private Component drawEdge(EdgeView edge, int x, int y, boolean blocked) {
        var type = edge.type();
        line(edgeTitle(edge), 23, mediaColor(type), true);
        line(edgeFaces(edge), 35, TEXT, false);
        line(movement(edge), 47, mediaColor(type), false);
        line(status(edge.state()), 59, blocked ? ALERT : statusColor(edge.state()), true);
        if (type != MediaType.ENERGY) {
            var filter = !edge.filter().isEmpty() ? DagXray.filterSummary(edge)
                    : edge.allow().isEmpty() ? t("fallback") : edge.allow().size() == 1
                    ? t("filter", filterResource(type, edge.allow().getFirst(), false)) : t("filter_count", edge.allow().size());
            line(filter, 71, mediaColor(type), false);
        }
        var relay = editor.visibleNode(edge.relay());
        var relayLine = relay == null ? t("relay_none") : t("relay", relay.id(), nodeName(relay));
        line(relayLine, 81, relay == null ? MUTED : SIGNAL, false);
        if (over(x, y, 34, 12)) return edgeFaces(edge);
        if (over(x, y, 80, 11)) return relayLine;
        if (over(x, y, 70, 10) && !edge.filter().isEmpty()) return DagXray.filterSummary(edge);
        if (over(x, y, 70, 10) && !edge.allow().isEmpty()) {
            var rules = t("filter_count", edge.allow().size());
            for (var rule : edge.allow()) {
                var label = filterResource(type, rule, true);
                rules.append("\n").append(font.width(label) <= 210 ? label
                        : Component.literal(font.plainSubstrByWidth(label.getString(), 198) + "..."));
            }
            return rules;
        }
        return null;
    }

    enum DeviceRow {
        NAME, LINKS, POSITION, PORTS;
        int y(boolean tabs) { return (tabs ? 43 : 23) + ordinal() * 12; }
    }

    private Component drawNode(NodeView node, int x, int y, boolean blocked) {
        boolean tabs = nodes.hasTabs();
        var name = t("node_tooltip", node.id(), nodeName(node));
        line(name, DeviceRow.NAME.y(tabs), blocked ? ALERT : DagEditor.isRelay(node) ? SIGNAL : NUMBER, true);
        var edges = editor.snapshot().edges().stream().filter(edge -> editor.layer().includes(edge.type())).toList();
        line(t("node_links", edges.stream().filter(e -> e.to() == node.id()).count(),
                edges.stream().filter(e -> e.from() == node.id()).count()), DeviceRow.LINKS.y(tabs), MUTED, false);
        var pos = node.pos();
        if (pos != null) {
            line(Component.translatable("autoui.live.machine_position", pos.getX(), pos.getY(), pos.getZ()),
                    DeviceRow.POSITION.y(tabs), MUTED, false);
        }
        var ports = Component.empty();
        int count = 0;
        for (var type : MediaType.values()) {
            var faces = DagEditor.faces(node, type);
            if (faces.isEmpty() || !editor.layer().includes(type)) continue;
            if (count++ > 0) ports.append("\n");
            ports.append(t("port_faces", media(type), sides(faces)));
        }
        if (count == 0) return over(x, y, DeviceRow.NAME.y(tabs), 12) ? name : null;
        var typedFaces = DagEditor.faces(node, editor.activeMedia());
        line(typedFaces.isEmpty() ? t("port_count", count) : t("port_faces", media(editor.activeMedia()), sides(typedFaces)),
                DeviceRow.PORTS.y(tabs), typedFaces.isEmpty() ? MUTED : mediaColor(editor.activeMedia()), false);
        return over(x, y, DeviceRow.PORTS.y(tabs), 12) ? ports : over(x, y, DeviceRow.NAME.y(tabs), 12) ? name : null;
    }

    private void line(Component label, int y, UiTheme.Color color, boolean bold) {
        p.textLine(label, box.x() + 8, box.y() + y, box.width() - 16, theme.get(color), bold);
    }

    private boolean over(int x, int y, int row, int height) {
        return x >= box.x() + 8 && x < box.right() - 8 && y >= box.y() + row && y < box.y() + row + height;
    }
}
