package dev.autoui.client.dag;

import dev.autoui.canvas.CanvasCable.Bounds;
import dev.autoui.canvas.Viewport.Point;
import dev.autoui.client.dag.DagLayout.Node;
import dev.autoui.client.dag.DagLayout.PortGroup;
import dev.autoui.client.dag.DagLayout.Rect;
import dev.autoui.client.dag.DagLayout.Wire;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Geometry in canvas coordinates; camera changes never rebuild curves or the topology. */
final class DagScene {
    final List<Node> nodes;
    final List<Wire> wires;
    final Map<Integer, Node> byNode = new HashMap<>();
    final Map<Integer, Wire> byWire = new HashMap<>();
    final EnumSet<DagLayer> populated = EnumSet.noneOf(DagLayer.class);
    private final List<Bounds> cards, cables;

    DagScene(List<Node> nodes, List<Wire> wires) {
        this.nodes = List.copyOf(nodes);
        this.wires = List.copyOf(wires);
        cards = new ArrayList<>(nodes.size());
        cables = new ArrayList<>(wires.size());
        for (var node : nodes) {
            byNode.put(node.id(), node);
            var box = node.box();
            int left = box.x() - 4, right = box.right() + 4, bottom = box.bottom();
            for (var badge : node.badges()) {
                left = Math.min(left, badge.box().x()); right = Math.max(right, badge.box().right());
                bottom = Math.max(bottom, badge.box().bottom());
            }
            cards.add(new Bounds(left, box.y(), right, bottom));
            for (var layer : DagLayer.values()) if (layer.includes(node.view())) populated.add(layer);
        }
        for (var wire : wires) {
            byWire.put(wire.id(), wire);
            double left = Double.POSITIVE_INFINITY, right = Double.NEGATIVE_INFINITY;
            double top = Double.POSITIVE_INFINITY, bottom = Double.NEGATIVE_INFINITY;
            for (var part : List.of(wire.path(), wire.arrow())) for (var p : part) {
                left = Math.min(left, p.x()); top = Math.min(top, p.y());
                right = Math.max(right, p.x()); bottom = Math.max(bottom, p.y());
            }
            cables.add(new Bounds(left, top, right, bottom));
        }
    }

    record Visible(List<Node> nodes, List<Wire> wires) {}

    Visible visible(Camera camera, int scroll) {
        var r = camera.area;
        double left = camera.worldX(r.x() - 5), top = camera.worldY(r.y() + scroll - 5);
        double right = camera.worldX(r.right() + 5), bottom = camera.worldY(r.bottom() + scroll + 5);
        var region = new Bounds(left, top, right, bottom);
        var n = new ArrayList<Node>();
        var w = new ArrayList<Wire>();
        for (int i = 0; i < nodes.size(); i++) {
            if (overlaps(cards.get(i), region)) n.add(camera.node(nodes.get(i)));
        }
        for (int i = 0; i < wires.size(); i++) {
            if (!overlaps(cables.get(i), region)) continue;
            var wire = wires.get(i);
            if (region.intersects(wire.path()) || region.intersects(wire.arrow())) w.add(camera.wire(wire));
        }
        return new Visible(List.copyOf(n), List.copyOf(w));
    }

    private static boolean overlaps(Bounds a, Bounds b) {
        return a.right() >= b.left() && a.left() <= b.right() && a.bottom() >= b.top() && a.top() <= b.bottom();
    }

    record Camera(Rect area, int pan, double zoom) {
        double x(double x) { return area.x() + (x - area.x()) * zoom + pan; }
        double y(double y) { return area.y() + (y - area.y()) * zoom; }
        double worldX(double x) { return area.x() + (x - area.x() - pan) / zoom; }
        double worldY(double y) { return area.y() + (y - area.y()) / zoom; }
        private Point point(Point p) { return new Point(x(p.x()), y(p.y())); }
        private Rect rect(Rect r) {
            int left = (int)Math.round(x(r.x())), top = (int)Math.round(y(r.y()));
            return new Rect(left, top, (int)Math.round(x(r.right())) - left, (int)Math.round(y(r.bottom())) - top);
        }
        Node node(Node n) {
            if (n == null || zoom == 1 && pan == 0) return n;
            return new Node(n.view(), n.layer(), rect(n.box()), n.ports().stream().map(p ->
                    new PortGroup(p.node(), p.type(), p.output(), p.faces(), point(p.center()))).toList(),
                    n.badges().stream().map(b -> new DagBadge(b.kind(), rect(b.box()), b.label(), b.tone())).toList());
        }
        Wire wire(Wire w) {
            if (zoom == 1 && pan == 0) return w;
            return new Wire(w.id(), w.type(), w.role(), w.path().stream().map(this::point).toList(),
                    w.arrow().stream().map(this::point).toList());
        }
    }
}
