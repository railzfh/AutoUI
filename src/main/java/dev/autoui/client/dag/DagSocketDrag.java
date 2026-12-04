package dev.autoui.client.dag;

import dev.autoui.canvas.CanvasCable;
import dev.autoui.canvas.Viewport.Point;
import dev.autoui.client.dag.DagLayout.PortGroup;
import dev.autoui.client.dag.DagLayout.Rect;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** A wire owns the pointer from the exact output press until the corresponding release. */
final class DagSocketDrag {
    record Cell(int face, Rect box, boolean enabled) {}
    record Picker(PortGroup port, Rect box, List<Cell> cells) {}
    private record Hit(PortGroup port, int face) {}
    private record Wire(String line, UUID revision, DagLayer layer, MediaType type, EdgeRole role, int from, int face,
                        Map<Integer, List<Integer>> targets) {}

    private final DagEditor editor;
    private Wire wire;
    private Picker picker;
    private Hit hit;
    private boolean captured;

    DagSocketDrag(DagEditor editor) { this.editor = editor; }

    boolean captured() { return captured; }
    Picker picker() { return picker; }
    int hoveredFace() { return hit == null ? -1 : hit.face(); }
    boolean source(PortGroup port) {
        return wire != null && port.output() && port.node() == wire.from() && port.type() == wire.type();
    }

    boolean compatible(PortGroup port) {
        return wire != null && !port.output() && port.type() == wire.type() && editor.socketNode(port.node())
                && port.faces().stream().anyMatch(wire.targets().getOrDefault(port.node(), List.of())::contains);
    }

    void update(DagLayout layout, int scroll, double x, double y, boolean ready) {
        if (!ready || editor.mode() != DagEditor.Mode.SELECT || wire != null && !current(layout)) cancel();
        if (!ready || editor.mode() != DagEditor.Mode.SELECT || captured && wire == null) return;
        if (picker != null) {
            var old = picker.port();
            var port = layout.port(old.node(), old.type(), old.output());
            if (port != null && port.faces().size() > 1 && usable(port) && visible(layout, port, scroll)) {
                picker = picker(layout.frame().graph(), port, scroll);
                if (picker.box().contains(x, y)) {
                    hit = new Hit(port, -1);
                    for (var cell : picker.cells()) {
                        if (cell.enabled() && cell.box().contains(x, y)) hit = new Hit(port, cell.face());
                    }
                    return;
                }
            }
        }
        picker = null;
        hit = null;
        var port = layout.portAt(x, y, scroll, editor.layer());
        if (port == null || !usable(port) || !visible(layout, port, scroll)) return;
        if (port.faces().size() == 1) hit = new Hit(port, port.faces().getFirst());
        else {
            picker = picker(layout.frame().graph(), port, scroll);
            hit = new Hit(port, -1);
        }
    }

    boolean press(DagLayout layout, int scroll, double x, double y, boolean ready, EdgeRole role) {
        if (captured) return true;
        update(layout, scroll, x, y, ready);
        if (hit == null) return false;
        var port = hit.port();
        editor.pickNode(port.node());
        int face = hit.face();
        if (face >= 0 && editor.canWire(port.node(), port.type(), role)) {
            wire = new Wire(editor.expectedLine(), editor.snapshot().revision(), editor.layer(), port.type(), role,
                    port.node(), face, editor.wireTargets(port.node(), port.type(), face, role));
            picker = null;
            hit = null;
            captured = true;
        }
        return true;
    }

    Request release(DagLayout layout, int scroll, double x, double y, boolean ready) {
        if (!captured) return null;
        update(layout, scroll, x, y, ready);
        var request = wire != null && hit != null && hit.face() >= 0
                ? new Request(wire.line(), Op.ADD_EDGE, wire.from(), hit.port().node(), wire.type(),
                        wire.face(), hit.face(), wire.role(), 0, ThresholdRule.NONE) : null;
        reset();
        return request;
    }

    List<Point> path(DagLayout layout, int scroll, double x, double y) {
        if (wire == null) return List.of();
        var port = layout.port(wire.from(), wire.type(), true);
        if (port == null) return List.of();
        var end = hit != null && hit.face() >= 0 ? hit.port().anchor(hit.face()) : new Point(x, y + scroll);
        return CanvasCable.curve(port.anchor(wire.face()), end, .4);
    }

    MediaType type() { return wire == null ? null : wire.type(); }

    void cancel() {
        wire = null;
        picker = null;
        hit = null;
    }

    void reset() {
        cancel();
        captured = false;
    }

    private boolean current(DagLayout layout) {
        if (editor.snapshot() == null || !wire.line().equals(editor.expectedLine()) || wire.layer() != editor.layer()
                || !Objects.equals(wire.revision(), editor.snapshot().revision()) || !editor.socketNode(wire.from())) return false;
        var port = layout.port(wire.from(), wire.type(), true);
        return port != null && port.faces().contains(wire.face());
    }

    private boolean usable(PortGroup port) {
        return wire == null ? port.output() && editor.socketNode(port.node()) : compatible(port);
    }

    private static boolean visible(DagLayout layout, PortGroup port, int scroll) {
        return layout.frame().graph().contains(port.center().x(), port.center().y() - scroll);
    }

    private Picker picker(Rect graph, PortGroup port, int scroll) {
        int count = port.faces().size();
        int columns = count <= 3 ? 1 : 2;
        int tileWidth = Math.max(1, Math.min(36, (graph.width() / 2 - 3) / columns));
        int rows = Math.ceilDiv(count, columns);
        int tileHeight = Math.max(1, Math.min(16, graph.height() / rows));
        int width = columns * tileWidth, height = rows * tileHeight;
        int cx = (int) port.center().x(), cy = (int) port.center().y() - scroll;
        int left = cx - 2 - width, right = cx + 2;
        // Stay next to the socket, flipping inward at a viewport edge without a gap to cross.
        boolean useRight = left < graph.x() || port.output() && right + width <= graph.right();
        int x = useRight ? right : left;
        x = Math.clamp(x, graph.x(), Math.max(graph.x(), graph.right() - width));
        int y = Math.clamp(cy - height / 2, graph.y(), Math.max(graph.y(), graph.bottom() - height));
        var cells = new ArrayList<Cell>(count);
        for (int i = 0; i < count; i++) {
            int face = port.faces().get(i);
            var box = new Rect(x + i % columns * tileWidth, y + i / columns * tileHeight, tileWidth, tileHeight);
            cells.add(new Cell(face, box, wire == null || wire.targets().get(port.node()).contains(face)));
        }
        return new Picker(port, new Rect(x, y, width, height), List.copyOf(cells));
    }
}
