package dev.autoui.canvas;

import dev.autoui.logistics.media.MediaKind;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class CanvasModel {
    public enum Type { ITEM, NUMBER, SIGNAL, ENERGY, FLUID }
    public enum Status { READY, WORKING, BLOCKED, IDLE }
    public enum ConnectResult { CONNECTED, INVALID_PORT, WRONG_DIRECTION, SAME_NODE, TYPE_MISMATCH, INPUT_OCCUPIED }

    public record Port(String id, Type type, boolean output) {}
    public record PortRef(int nodeId, String portId) {}
    public record Edge(PortRef from, PortRef to) {}

    public enum Kind {
        SOURCE(new Port("items_out", Type.ITEM, true), new Port("level_out", Type.NUMBER, true)),
        MACHINE(new Port("items_in", Type.ITEM, false), new Port("items_out", Type.ITEM, true),
                new Port("enable_in", Type.SIGNAL, false)),
        STORAGE(new Port("items_in", Type.ITEM, false), new Port("level_out", Type.NUMBER, true)),
        WATCH(new Port("level_out", Type.NUMBER, true)),
        RULE(new Port("level_in", Type.NUMBER, false), new Port("enable_out", Type.SIGNAL, true)),
        FOUNDRY(new Port("items_in", Type.ITEM, false), new Port("items_out", Type.ITEM, true)),
        ENERGY_SOURCE(MediaKind.ENERGY, new Port("energy_out", Type.ENERGY, true)),
        ENERGY_TARGET(MediaKind.ENERGY, new Port("energy_in", Type.ENERGY, false)),
        FLUID_SOURCE(MediaKind.FLUID, new Port("fluid_out", Type.FLUID, true)),
        FLUID_TARGET(MediaKind.FLUID, new Port("fluid_in", Type.FLUID, false));

        private final List<Port> ports;
        private final MediaKind mediaKind;

        Kind(Port... ports) {
            this(null, ports);
        }

        Kind(MediaKind mediaKind, Port... ports) {
            this.mediaKind = mediaKind;
            this.ports = List.of(ports);
        }

        public List<Port> ports() { return ports; }
        public MediaKind mediaKind() { return mediaKind; }
        public boolean mediaSource() { return mediaKind != null && ports.getFirst().output(); }
    }

    public static final class Node {
        private final int id;
        private final Kind kind;
        private final Status status;
        private final int level;
        private final boolean sample;
        private double x;
        private double y;

        private Node(int id, Kind kind, Status status, int level, boolean sample, double x, double y) {
            this.id = id;
            this.kind = kind;
            this.status = status;
            this.level = level;
            this.sample = sample;
            move(x, y);
        }

        public int id() { return id; }
        public Kind kind() { return kind; }
        public Status status() { return status; }
        public int level() { return level; }
        public boolean sample() { return sample; }
        public double x() { return x; }
        public double y() { return y; }

        public void move(double x, double y) {
            this.x = x;
            this.y = y;
        }

        public PortRef port(String portId) {
            return new PortRef(id, portId);
        }
    }

    private final Map<Integer, Node> nodes = new LinkedHashMap<>();
    private final List<Edge> edges = new ArrayList<>();
    private final Collection<Node> nodeView = Collections.unmodifiableCollection(nodes.values());
    private final List<Edge> edgeView = Collections.unmodifiableList(edges);
    private int nextId = 1;

    public static CanvasModel demo() {
        var graph = new CanvasModel();
        var source = graph.add(Kind.SOURCE, Status.READY, 68, 0, 0);
        var machine = graph.add(Kind.MACHINE, Status.WORKING, 64, 224, 0);
        var storage = graph.add(Kind.STORAGE, Status.BLOCKED, 100, 448, 0);
        var watch = graph.add(Kind.WATCH, Status.READY, 100, 0, 169);
        var rule = graph.add(Kind.RULE, Status.IDLE, 0, 224, 169);
        graph.connect(source.port("items_out"), machine.port("items_in"));
        graph.connect(machine.port("items_out"), storage.port("items_in"));
        graph.connect(watch.port("level_out"), rule.port("level_in"));
        graph.connect(rule.port("enable_out"), machine.port("enable_in"));
        return graph;
    }

    public Collection<Node> nodes() { return nodeView; }
    public List<Edge> edges() { return edgeView; }
    public Node node(int id) { return nodes.get(id); }

    public Node add(Kind kind, double x, double y) {
        return add(kind, Status.IDLE, 0, x, y, false);
    }

    private Node add(Kind kind, Status status, int level, double x, double y) {
        return add(kind, status, level, x, y, true);
    }

    private Node add(Kind kind, Status status, int level, double x, double y, boolean sample) {
        var node = new Node(nextId++, kind, status, level, sample, x, y);
        nodes.put(node.id(), node);
        return node;
    }

    public void remove(int id) {
        nodes.remove(id);
        edges.removeIf(edge -> edge.from().nodeId() == id || edge.to().nodeId() == id);
    }

    public Port resolve(PortRef ref) {
        var node = ref == null ? null : nodes.get(ref.nodeId());
        if (node != null) {
            for (Port port : node.kind().ports()) {
                if (port.id().equals(ref.portId())) return port;
            }
        }
        return null;
    }

    public Type type(PortRef ref) {
        var port = resolve(ref);
        return port == null ? null : port.type();
    }

    public ConnectResult canConnect(PortRef from, PortRef to) {
        var source = resolve(from);
        var receiver = resolve(to);
        if (source == null || receiver == null) return ConnectResult.INVALID_PORT;
        if (!source.output() || receiver.output()) return ConnectResult.WRONG_DIRECTION;
        if (from.nodeId() == to.nodeId()) return ConnectResult.SAME_NODE;
        if (source.type() != receiver.type()) return ConnectResult.TYPE_MISMATCH;
        if (edges.stream().anyMatch(edge -> edge.to().equals(to))) return ConnectResult.INPUT_OCCUPIED;
        return ConnectResult.CONNECTED;
    }

    public ConnectResult connect(PortRef from, PortRef to) {
        var result = canConnect(from, to);
        if (result == ConnectResult.CONNECTED) edges.add(new Edge(from, to));
        return result;
    }

    public void disconnect(Edge edge) {
        edges.remove(edge);
    }
}
