package dev.autoui.client.dag;

import dev.autoui.canvas.CanvasCable;
import dev.autoui.canvas.Viewport.Point;
import dev.autoui.logistics.DagNetwork;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.Reply;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

record DagLayout(Frame frame, int layers, List<DagLayout.Node> nodes, List<DagLayout.Wire> wires, int maxScroll) {
    private static final int NODE_H = 24, ROW = 32, SIDE = 6;

    record Rect(int x, int y, int width, int height) {
        int right() { return x + width; }
        int bottom() { return y + height; }
        boolean contains(double px, double py) { return px >= x && px < right() && py >= y && py < bottom(); }

        List<Rect> split(int... weights) {
            var result = new ArrayList<Rect>(weights.length);
            int gap = 4, free = width - gap * (weights.length - 1), sum = Arrays.stream(weights).sum(), used = 0;
            for (int i = 0; i < weights.length; i++) {
                int left = free * used / sum;
                used += weights[i];
                result.add(new Rect(x + left + gap * i, y, free * used / sum - left, height));
            }
            return result;
        }
    }

    record Frame(Rect toolbar, Rect board, Rect graph, Rect inspector, Rect footer) {
        List<Rect> toolbarControls() { return toolbar.split(21, 32, 32, 64, 36, 62, 33); }
        List<Rect> inspectorRow(int y) {
            return new Rect(inspector.x() + 6, inspector.y() + y, inspector.width() - 12, 17).split(1, 1);
        }
    }
    record Node(int id, int layer, Rect box) {}
    record Wire(int id, List<Point> path, List<Point> arrow) {}

    static Frame frame(int width, int height) {
        int inspectorWidth = Math.clamp(width / 3, 116, 176);
        var toolbar = new Rect(8, 26, width - 16, 20);
        var board = new Rect(8, 51, width - 24 - inspectorWidth, height - 73);
        var graph = new Rect(board.x() + 1, board.y() + 19, board.width() - 2, board.height() - 20);
        var inspector = new Rect(board.right() + 8, board.y(), inspectorWidth, board.height());
        var footer = new Rect(8, height - 17, width - 16, 13);
        return new Frame(toolbar, board, graph, inspector, footer);
    }

    static DagLayout create(Frame frame, Reply reply) {
        if (reply == null || reply.nodes().isEmpty()) return new DagLayout(frame, 0, List.of(), List.of(), 0);
        var graph = frame.graph();
        var edges = reply.edges().stream().sorted(Comparator.comparingInt(EdgeView::id)).toList();
        var groups = reply.graph().layers();
        int layers = groups.size();
        var layersById = new int[DagNetwork.MAX_NODES];
        for (int layer = 0; layer < layers; layer++) for (int id : groups.get(layer)) layersById[id] = layer;
        int rows = groups.stream().mapToInt(List::size).max().orElse(1);
        int bypassCount = (int) edges.stream().filter(e -> layersById[e.to()] - layersById[e.from()] > 1).count();
        int topBand = bypassCount == 0 ? 0 : 16;
        int contentHeight = Math.max(graph.height(), topBand + rows * ROW + 8);
        int columnWidth = (graph.width() - 2 * SIDE) / layers;
        int nodeWidth = Math.min(88, columnWidth - Math.min(16, columnWidth / 3));
        var nodes = new ArrayList<Node>(reply.nodes().size());
        var boxes = new Rect[DagNetwork.MAX_NODES];
        for (int layer = 0; layer < layers; layer++) {
            var group = groups.get(layer);
            int center = columnX(graph, layers, layer);
            int top = graph.y() + topBand + (contentHeight - topBand - group.size() * ROW) / 2 + (ROW - NODE_H) / 2;
            for (int row = 0; row < group.size(); row++) {
                int id = group.get(row);
                var box = new Rect(center - nodeWidth / 2, top + row * ROW, nodeWidth, NODE_H);
                boxes[id] = box;
                nodes.add(new Node(id, layer, box));
            }
        }
        var in = new int[DagNetwork.MAX_NODES];
        var out = new int[DagNetwork.MAX_NODES];
        for (var edge : edges) {
            in[edge.to()]++;
            out[edge.from()]++;
        }
        var usedIn = new int[DagNetwork.MAX_NODES];
        var usedOut = new int[DagNetwork.MAX_NODES];
        int bypass = 0;
        var wires = new ArrayList<Wire>(edges.size());
        for (var edge : edges) {
            int a = edge.from(), b = edge.to();
            var start = port(boxes[a], true, ++usedOut[a], out[a]);
            var end = port(boxes[b], false, ++usedIn[b], in[b]);
            List<Point> path;
            if (layersById[b] - layersById[a] == 1) {
                path = CanvasCable.curve(start, end, Math.min(0.35, (end.x() - start.x()) / 40));
            } else {
                // Reserve a band above the cards so long edges do not lead through unrelated devices.
                double lane = graph.y() + 3 + 10.0 * bypass++ / Math.max(1, bypassCount - 1);
                double startX = start.x() + 6, endX = end.x() - 6;
                path = List.of(start, new Point(startX, start.y()), new Point(startX, lane),
                        new Point(endX, lane), new Point(endX, end.y()), end);
            }
            var arrow = List.of(new Point(end.x() - 5, end.y() - 3), end, new Point(end.x() - 5, end.y() + 3));
            wires.add(new Wire(edge.id(), path, arrow));
        }
        return new DagLayout(frame, layers, List.copyOf(nodes), List.copyOf(wires), contentHeight - graph.height());
    }

    int columnX(int layer) { return columnX(frame.graph(), layers, layer); }

    private static int columnX(Rect graph, int layers, int layer) {
        return graph.x() + SIDE + (2 * layer + 1) * (graph.width() - 2 * SIDE) / (2 * layers);
    }

    private static Point port(Rect box, boolean output, int index, int count) {
        return new Point(output ? box.right() + 1 : box.x() - 1, box.y() + 3 + (box.height() - 6.0) * index / (count + 1));
    }

    int nodeAt(double x, double y, int scroll) {
        if (frame.graph().contains(x, y)) {
            for (var node : nodes) if (node.box().contains(x, y + scroll)) return node.id();
        }
        return -1;
    }

    int edgeAt(double x, double y, int scroll) {
        if (!frame.graph().contains(x, y)) return -1;
        double best = 25;
        int found = -1;
        for (var wire : wires) {
            var path = wire.path();
            for (int i = 1; i < path.size(); i++) {
                double score = distanceSquared(x, y + scroll, path.get(i - 1), path.get(i));
                if (score < best) {
                    best = score;
                    found = wire.id();
                }
            }
        }
        return found;
    }

    private static double distanceSquared(double x, double y, Point a, Point b) {
        double dx = b.x() - a.x(), dy = b.y() - a.y(), length = dx * dx + dy * dy;
        double t = length == 0 ? 0 : Math.clamp(((x - a.x()) * dx + (y - a.y()) * dy) / length, 0, 1);
        double ox = x - (a.x() + t * dx), oy = y - (a.y() + t * dy);
        return ox * ox + oy * oy;
    }
}
