package dev.autoui.client.dag;

import dev.autoui.canvas.CanvasCable;
import dev.autoui.canvas.Viewport.Point;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.stream.IntStream;

final class DagLayout {
    private final Frame frame;
    private final int layers, contentHeight, contentWidth, maxScroll;
    private final DagScene scene;
    private final DagScene.Camera camera;
    private int visibleScroll = -1;
    private DagScene.Visible visible;

    private DagLayout(Frame frame, int layers, int width, int height, DagScene scene, int pan, double zoom) {
        this.frame = frame;
        this.layers = layers;
        this.contentWidth = width;
        this.contentHeight = height;
        this.scene = scene;
        camera = new DagScene.Camera(frame.graph(), pan, zoom);
        maxScroll = Math.max(0, (int)Math.round(height * zoom) - frame.graph().height());
    }

    Frame frame() { return frame; }
    int layers() { return layers; }
    int maxScroll() { return maxScroll; }
    int panOffset() { return camera.pan(); }
    double zoom() { return camera.zoom(); }
    boolean hasNodes(DagLayer layer) { return scene.populated.contains(layer); }
    List<Node> nodes() { return zoom() == 1 && panOffset() == 0 ? scene.nodes : scene.nodes.stream().map(camera::node).toList(); }
    List<Wire> wires() { return zoom() == 1 && panOffset() == 0 ? scene.wires : scene.wires.stream().map(camera::wire).toList(); }
    DagScene.Visible visible(int scroll) {
        if (visible == null || scroll != visibleScroll) {
            visible = scene.visible(camera, scroll);
            visibleScroll = scroll;
        }
        return visible;
    }
    private static Rect content(Rect graph, int width) { return new Rect(graph.x(), graph.y(), width, graph.height()); }

    private static final int NODE_H = 24, ROW = 32, SIDE = 6;
    private static final int TOOL = 17, TOOL_GAP = 3, TITLE_TOOLS = 6;

    record Rect(int x, int y, int width, int height) {
        int right() { return x + width; }
        int bottom() { return y + height; }
        boolean contains(double px, double py) { return px >= x && px < right() && py >= y && py < bottom(); }
        Rect shiftX(int n) { return new Rect(x + n, y, width, height); }

        List<Rect> split(int... weights) { return splitWithGap(4, weights); }

        private List<Rect> splitWithGap(int gap, int... weights) {
            var result = new ArrayList<Rect>(weights.length);
            int free = width - gap * (weights.length - 1), sum = Arrays.stream(weights).sum(), used = 0;
            for (int i = 0; i < weights.length; i++) {
                int left = free * used / sum;
                used += weights[i];
                result.add(new Rect(x + left + gap * i, y, free * used / sum - left, height));
            }
            return result;
        }
    }

    record Frame(Rect toolbar, Rect layers, Rect layerAction, Rect board, Rect graph, Rect inspector, Rect footer) {
        List<Rect> toolbarControls() { return toolbar.split(62, 44, 62, 44); }
        List<Rect> layerControls() { return layers.splitWithGap(2, 28, 39, 34, 44, 39); }
        int canvasTitleLimit() { return toolbar.right() - TITLE_TOOLS * (TOOL + TOOL_GAP) - 2; }

        CanvasControls canvasControls() {
            var tools = IntStream.range(0, TITLE_TOOLS)
                    .mapToObj(i -> new Rect(canvasTitleLimit() + 5 + i * (TOOL + TOOL_GAP), 4, TOOL, TOOL)).toList();
            int y = layers.y(), right = layers.right();
            var locate = new Rect(right - TOOL, y, TOOL, TOOL);
            var next = new Rect(locate.x() - TOOL_GAP - TOOL, y, TOOL, TOOL);
            var count = new Rect(next.x() - TOOL_GAP - 29, y, 29, TOOL);
            var previous = new Rect(count.x() - TOOL_GAP - TOOL, y, TOOL, TOOL);
            var query = new Rect(layers.x(), y, previous.x() - layers.x() - TOOL_GAP, TOOL);
            return new CanvasControls(tools, query, previous, count, next, locate);
        }

        EdgeHeader edgeHeader() {
            int y = inspector.y() + 4, right = inspector.right();
            return new EdgeHeader(new Rect(inspector.x() + 6, y, inspector.width() - 58, 15),
                    new Rect(right - 46, y, 18, 15), new Rect(right - 24, y, 18, 15));
        }

        Rect inspectorControl(int y) {
            return new Rect(inspector.x() + 6, inspector.y() + y, inspector.width() - 12, 16);
        }
        List<Rect> inspectorRow(int y) { return inspectorControl(y).split(1, 1); }
        PolicyControls policyControls() {
            return new PolicyControls(inspectorControl(52).split(3, 2),
                    inspectorControl(69).split(3, 2), inspectorControl(86).split(1, 5, 1),
                    inspectorControl(103).split(1, 1, 1), inspectorControl(125));
        }

        NodeControls nodeControls() {
            var tabs = new Rect(inspector.x() + 2, inspector.y() + 21, inspector.width() - 4, 16);
            return new NodeControls(tabs.split(1, 1, 1), inspectorRow(38),
                    new PagedRows(inspectorControl(38).split(1, 4, 1),
                            List.of(nodeRow(55, 33, 1), nodeRow(89, 33, 1))),
                    new PagedRows(inspectorControl(55).split(1, 4, 1),
                            List.of(nodeRow(72, 24, 2), nodeRow(98, 24, 2))), inspectorControl(125));
        }

        private NodeRow nodeRow(int y, int height, int actions) {
            var bounds = inspectorControl(y);
            int actionX = bounds.right() - 20 * actions;
            var cells = new ArrayList<Rect>(actions);
            for (int i = 0; i < actions; i++) cells.add(new Rect(actionX + 20 * i, bounds.y() + (height - 16) / 2, 18, 16));
            return new NodeRow(new Rect(bounds.x() + 2, bounds.y(), actionX - bounds.x() - 6, height), List.copyOf(cells));
        }
    }
    record CanvasControls(List<Rect> tools, Rect query, Rect previous, Rect count, Rect next, Rect locate) {}
    record EdgeHeader(Rect policy, Rect previous, Rect next) {}
    record PolicyControls(List<Rect> role, List<Rect> mode, List<Rect> amount,
                          List<Rect> presets, Rect apply) {}
    record NodeControls(List<Rect> tabs, List<Rect> dispatch, PagedRows peers, PagedRows members, Rect action) {}
    record NodeRow(Rect text, List<Rect> actions) {}
    record PagedRows(List<Rect> pager, List<NodeRow> rows) {
        int pageCount(int size) { return Math.max(1, Math.ceilDiv(size, rows.size())); }

        <T> List<T> slice(List<T> entries, int page) {
            int first = Math.clamp(page, 0, pageCount(entries.size()) - 1) * rows.size();
            return entries.subList(first, Math.min(entries.size(), first + rows.size()));
        }
    }
    record Node(NodeView view, int layer, Rect box, List<PortGroup> ports, List<DagBadge> badges) {
        int id() { return view.id(); }
    }
    record PortGroup(int node, MediaType type, boolean output, List<Integer> faces, Point center) {
        Point anchor(int face) {
            return face < 0 ? center : new Point(center.x(), center.y() + (face - 2.5) * 0.72);
        }
    }
    record Wire(int id, MediaType type, EdgeRole role, List<Point> path, List<Point> arrow) {
        boolean dashed() { return role == EdgeRole.OVERFLOW; }
    }
    private record Parallel(int from, int to, MediaType type) {}

    static Frame frame(int width, int height) {
        int inspectorWidth = Math.clamp(width / 3, 116, 176);
        var toolbar = new Rect(8, 26, width - 16, 20);
        var board = new Rect(8, 73, width - 24 - inspectorWidth, height - 95);
        var graph = new Rect(board.x() + 1, board.y() + 19, board.width() - 2, board.height() - 20);
        var inspector = new Rect(board.right() + 8, board.y(), inspectorWidth, board.height());
        var footer = new Rect(8, height - 17, width - 16, 13);
        // In the compact canvas, let the five translated tabs use the gutter and part of the recording control.
        int extension = Math.clamp(192 - board.width(), 0, 12), recordingInset = Math.max(0, extension - 6);
        return new Frame(toolbar, new Rect(board.x(), 51, board.width() + extension, 17),
                new Rect(inspector.x() + recordingInset, 51, inspector.width() - recordingInset, 17),
                board, graph, inspector, footer);
    }

    static DagLayout create(Frame frame, Reply reply) {
        return create(frame, reply, -1, null);
    }

    static DagLayout create(Frame frame, Reply reply, int dragged, CanvasPosition preview) {
        if (reply == null || reply.nodes().isEmpty()) return new DagLayout(frame, 0, frame.graph().width(), frame.graph().height(), new DagScene(List.of(), List.of()), 0, 1);
        var edges = reply.edges().stream().sorted(Comparator.comparingInt(EdgeView::id)).toList();
        var groups = reply.graph().layers();
        int layers = groups.size();
        // Keep readable compact layouts; when even the sockets won't fit, give the canvas room to pan.
        int width = frame.graph().width();
        if ((width - 2 * SIDE) / layers < 16) width = Math.toIntExact(2 * SIDE + 84L * layers);
        var graph = content(frame.graph(), width);
        var layersById = new HashMap<Integer, Integer>();
        for (int layer = 0; layer < layers; layer++) for (int id : groups.get(layer)) layersById.put(id, layer);
        int rows = groups.stream().mapToInt(List::size).max().orElse(1);
        int rowHeight = ROW + DagBadge.STEP * reply.nodes().stream().mapToInt(DagBadge::rows).max().orElse(0);
        int bypassCount = (int) edges.stream().filter(e -> e.role() != EdgeRole.FEEDBACK
                && layersById.get(e.to()) - layersById.get(e.from()) > 1).count();
        int returns = (int) edges.stream().filter(e -> e.role() == EdgeRole.FEEDBACK).count();
        int upperBand = feedbackBand((returns + 1) / 2), lowerBand = feedbackBand(returns / 2);
        int topBand = upperBand + (bypassCount == 0 ? 0 : 16);
        int contentHeight = Math.max(graph.height(), topBand + rows * rowHeight + 8 + lowerBand);
        int columnWidth = (graph.width() - 2 * SIDE) / layers;
        int nodeWidth = Math.max(1, Math.min(88, columnWidth - Math.clamp(columnWidth / 3, 8, 16)));
        var nodes = new ArrayList<Node>(reply.nodes().size());
        var views = new HashMap<Integer, NodeView>();
        reply.nodes().forEach(node -> views.put(node.id(), node));
        var byId = new HashMap<Integer, Node>();
        for (int layer = 0; layer < layers; layer++) {
            var group = groups.get(layer);
            int center = columnX(graph, layers, layer);
            int top = graph.y() + topBand + (contentHeight - topBand - lowerBand - group.size() * rowHeight) / 2
                    + (ROW - NODE_H) / 2;
            for (int row = 0; row < group.size(); row++) {
                int id = group.get(row);
                var box = new Rect(center - nodeWidth / 2, top + row * rowHeight, nodeWidth, NODE_H);
                var position = id == dragged ? preview : views.get(id).layout();
                if (position != null) {
                    var area = placementArea(graph, contentHeight, box.width(), DagBadge.rows(views.get(id)));
                    box = new Rect(project(area.x(), area.width(), position.x()), project(area.y(), area.height(), position.y()),
                            nodeWidth, NODE_H);
                }
                var node = new Node(views.get(id), layer, box, ports(views.get(id), box), DagBadge.layout(views.get(id), box, columnWidth));
                byId.put(id, node);
                nodes.add(node);
            }
        }
        var totals = new HashMap<Parallel, Integer>();
        var used = new HashMap<Parallel, Integer>();
        edges.stream().filter(e -> e.role() != EdgeRole.FEEDBACK)
                .forEach(e -> totals.merge(new Parallel(e.from(), e.to(), e.type()), 1, Integer::sum));
        int bypass = 0, feedback = 0;
        double turn = Math.min(6, (columnWidth - nodeWidth) / 2.0 - 1);
        var wires = new ArrayList<Wire>(edges.size());
        for (var edge : edges) {
            int a = edge.from(), b = edge.to();
            var start = anchor(byId.get(a), edge.type(), true, edge.fromFace());
            var end = anchor(byId.get(b), edge.type(), false, edge.toFace());
            if (edge.role() == EdgeRole.FEEDBACK) {
                int offset = 5 + feedback / 2 * 6;
                double lane = graph.y() + (feedback++ % 2 == 0 ? offset : contentHeight - offset);
                wires.add(feedbackWire(edge, start, end, turn * .65, lane));
                continue;
            }
            List<Point> path;
            boolean manual = a == dragged || b == dragged || views.get(a).layout() != null || views.get(b).layout() != null;
            if (manual && end.x() <= start.x()) {
                int top = Math.min(byId.get(a).box().y(), byId.get(b).box().y());
                int bottom = Math.max(bottom(byId.get(a)), bottom(byId.get(b)));
                double lane = top - graph.y() >= graph.y() + contentHeight - bottom ? top - 4 : bottom + 4;
                path = CanvasCable.roundedPath(List.of(start, new Point(start.x() + 3, start.y()),
                        new Point(start.x() + 3, lane), new Point(end.x() - 3, lane), new Point(end.x() - 3, end.y()), end), 3);
            } else if (manual || layersById.get(b) - layersById.get(a) == 1) {
                var key = new Parallel(a, b, edge.type());
                int count = totals.get(key), index = used.merge(key, 1, Integer::sum) - 1;
                double spread = (index - (count - 1) / 2.0) * Math.min(4, 20.0 / Math.max(1, count - 1));
                path = curve(start, end, spread);
            } else {
                double lane = graph.y() + upperBand + 3 + 10.0 * bypass++ / Math.max(1, bypassCount - 1);
                // Long wires travel outside the node columns.
                double startX = start.x() + turn, endX = end.x() - turn;
                path = List.of(start, new Point(startX, start.y()), new Point(startX, lane),
                        new Point(endX, lane), new Point(endX, end.y()), end);
            }
            double arrowWidth = Math.clamp((end.x() - start.x()) / 2.0, 1, 5);
            wires.add(new Wire(edge.id(), edge.type(), edge.role(), path, arrow(end, arrowWidth)));
        }
        return new DagLayout(frame, layers, width, contentHeight, new DagScene(nodes, wires), 0, 1);
    }

    private static Rect placementArea(Rect graph, int contentHeight, int nodeWidth, int badgeRows) {
        int inset = SIDE + (badgeRows == 0 ? 0 : Math.max(0, (27 - nodeWidth + 1) / 2));
        int verticalInset = SIDE;
        return new Rect(graph.x() + inset, graph.y() + verticalInset,
                Math.max(0, graph.width() - 2 * inset - nodeWidth),
                Math.max(0, contentHeight - 2 * verticalInset - NODE_H - badgeRows * DagBadge.STEP));
    }

    private static int project(int start, int range, int position) {
        return start + (int) Math.round(range * (double) position / CanvasPosition.MAX);
    }

    private static int unproject(int start, int range, double cursor) {
        if (range == 0) return 0;
        return (int) Math.round(Math.clamp((cursor - start) / range, 0, 1) * CanvasPosition.MAX);
    }

    CanvasPosition canvasPosition(int id, double x, double y) {
        var node = scene.byNode.get(id);
        if (node == null) return null;
        var area = placementArea(content(frame.graph(), contentWidth), contentHeight, node.box().width(), DagBadge.rows(node.view()));
        return new CanvasPosition(unproject(area.x(), area.width(), camera.worldX(x)), unproject(area.y(), area.height(), camera.worldY(y)));
    }

    Node node(int id) { return camera.node(scene.byNode.get(id)); }

    PortGroup port(int id, MediaType media, boolean output) {
        var node = node(id);
        if (node == null) return null;
        return node.ports().stream().filter(port -> port.type() == media && port.output() == output).findFirst().orElse(null);
    }

    DagLayout panToNode(int id) {
        var node = node(id);
        var graph = frame.graph();
        return node == null ? this : pan(panOffset() + graph.x() + graph.width() / 2 - node.box().x() - node.box().width() / 2);
    }

    DagLayout pan(int offset) {
        return withCamera(offset, zoom());
    }

    DagLayout withCamera(int pan, double zoom) {
        return pan == panOffset() && zoom == zoom() ? this : new DagLayout(frame, layers, contentWidth, contentHeight, scene, pan, zoom);
    }

    private static int feedbackBand(int count) { return count == 0 ? 0 : 5 + 6 * count; }

    private static Wire feedbackWire(EdgeView edge, Point start, Point end, double turn, double lane) {
        double gap = end.x() - start.x();
        if (gap > 0) turn = Math.min(turn, gap / 3.0);
        double startX = start.x() + turn, endX = end.x() - turn;
        var path = CanvasCable.roundedPath(List.of(start, new Point(startX, start.y()), new Point(startX, lane),
                new Point(endX, lane), new Point(endX, end.y()), end), 9);
        double span = endX - startX;
        // On the return run, the arrow follows the upstream direction, not the final turn into the input.
        var marker = Math.abs(span) >= 26 ? arrow(new Point((startX + endX) / 2, lane), Math.copySign(5, span))
                : verticalArrow(new Point(startX, lane + Math.copySign(Math.min(6, Math.abs(start.y() - lane) / 2),
                        start.y() - lane)), Math.copySign(4, lane - start.y()));
        return new Wire(edge.id(), edge.type(), edge.role(), path, marker);
    }

    private static List<Point> arrow(Point tip, double reach) {
        return List.of(new Point(tip.x() - reach, tip.y() - 2), tip, new Point(tip.x() - reach, tip.y() + 2));
    }

    private static List<Point> verticalArrow(Point tip, double reach) {
        return List.of(new Point(tip.x() - 2, tip.y() - reach), tip, new Point(tip.x() + 2, tip.y() - reach));
    }

    int columnX(int layer) { return (int)Math.round(camera.x(columnX(content(frame.graph(), contentWidth), layers, layer))); }

    int firstColumnAt(int x) {
        int low = 0, high = layers;
        while (low < high) {
            int mid = low + (high - low) / 2;
            if (columnX(mid) < x) low = mid + 1; else high = mid;
        }
        return low;
    }

    private static int columnX(Rect graph, int layers, int layer) {
        return graph.x() + SIDE + (int)((2L * layer + 1) * (graph.width() - 2 * SIDE) / (2L * layers));
    }

    private static List<Point> curve(Point start, Point end, double spread) {
        var points = CanvasCable.curve(start, end, Math.min(0.35, (end.x() - start.x()) / 40));
        if (spread != 0) {
            for (int i = 1; i < points.size() - 1; i++) {
                var point = points.get(i);
                double offset = Math.sin(Math.PI * i / (points.size() - 1));
                points.set(i, new Point(point.x(), point.y() + spread * offset * offset));
            }
        }
        return List.copyOf(points);
    }

    private static List<PortGroup> ports(NodeView view, Rect box) {
        var groups = new ArrayList<PortGroup>();
        for (var type : MediaType.values()) {
            for (boolean output : new boolean[] {false, true}) {
                var faces = DagEditor.faces(view, type, output);
                if (faces.isEmpty()) continue;
                groups.add(new PortGroup(view.id(), type, output, faces, portCenter(box, type, output)));
            }
        }
        return List.copyOf(groups);
    }

    private static Point portCenter(Rect box, MediaType type, boolean output) {
        return new Point(output ? box.right() + 1 : box.x() - 1, box.y() + 3 + 6 * type.ordinal());
    }

    private static Point anchor(Node node, MediaType type, boolean output, int face) {
        for (var port : node.ports()) {
            if (port.type() == type && port.output() == output) return port.anchor(face);
        }
        return portCenter(node.box(), type, output);
    }

    int centerNode(int id, int scroll) {
        var node = node(id);
        if (node == null) return scroll;
        var graph = frame.graph();
        return Math.clamp(node.box().y() + node.box().height() / 2 - graph.y() - graph.height() / 2, 0, maxScroll);
    }

    private static int bottom(Node node) {
        return node.badges().isEmpty() ? node.box().bottom() : node.badges().getLast().box().bottom();
    }

    int revealEdge(int id, int scroll) {
        var wire = scene.byWire.get(id);
        if (wire == null) return scroll;
        double y = camera.y((wire.role() == EdgeRole.FEEDBACK ? wire.arrow().get(1) : CanvasCable.pointAt(wire.path(), .5)).y());
        return reveal(y, y + 1, scroll);
    }

    private int reveal(double top, double bottom, int scroll) {
        var graph = frame.graph();
        return top - scroll < graph.y() || bottom - scroll > graph.bottom()
                ? Math.clamp((int) Math.round((top + bottom - graph.height()) / 2 - graph.y()), 0, maxScroll)
                : scroll;
    }

    int nodeAt(double x, double y, int scroll, DagLayer layer) {
        if (frame.graph().contains(x, y)) {
            for (var node : visible(scroll).nodes().reversed()) if (layer.includes(node.view()) && node.box().contains(x, y + scroll)) return node.id();
        }
        return -1;
    }

    PortGroup portAt(double x, double y, int scroll, DagLayer layer) {
        if (!frame.graph().contains(x, y)) return null;
        for (var node : visible(scroll).nodes().reversed()) {
            if (!layer.includes(node.view())) continue;
            if (node.box().contains(x, y + scroll)) return null;
            for (var port : node.ports()) {
                if (layer.includes(port.type()) && Math.abs(x - port.center().x()) <= 2.5
                        && Math.abs(y + scroll - port.center().y()) < 3) return port;
            }
        }
        return null;
    }

    int edgeAt(double x, double y, int scroll, DagLayer layer) {
        if (!frame.graph().contains(x, y)) return -1;
        double best = 25;
        double nearestTip = 4;
        int marker = -1;
        int found = -1;
        for (var wire : visible(scroll).wires()) {
            if (!layer.includes(wire.type())) continue;
            var path = wire.path();
            for (int i = 1; i < path.size(); i++) {
                double score = distanceSquared(x, y + scroll, path.get(i - 1), path.get(i));
                if (score < best) {
                    best = score;
                    found = wire.id();
                }
            }
            var arrow = wire.arrow();
            // A narrow return can share a vertical segment; its painted marker identifies the individual route.
            if (wire.role() == EdgeRole.FEEDBACK) {
                var tip = arrow.get(1);
                double dx = x - tip.x(), dy = y + scroll - tip.y(), score = dx * dx + dy * dy;
                if (score < nearestTip) {
                    nearestTip = score;
                    marker = wire.id();
                }
            }
            double wing = Math.min(distanceSquared(x, y + scroll, arrow.get(0), arrow.get(1)),
                    distanceSquared(x, y + scroll, arrow.get(1), arrow.get(2)));
            if (wing < best) {
                best = wing;
                found = wire.id();
            }
        }
        return marker >= 0 ? marker : found;
    }

    private static double distanceSquared(double x, double y, Point a, Point b) {
        double dx = b.x() - a.x(), dy = b.y() - a.y(), length = dx * dx + dy * dy;
        double t = length == 0 ? 0 : Math.clamp(((x - a.x()) * dx + (y - a.y()) * dy) / length, 0, 1);
        double ox = x - (a.x() + t * dx), oy = y - (a.y() + t * dy);
        return ox * ox + oy * oy;
    }
}
