package dev.autoui.canvas;

import dev.autoui.logistics.LiveLineNetwork.ControlSource;
import dev.autoui.logistics.LiveLineNetwork.Route;
import dev.autoui.logistics.LiveLineNetwork.Status;
import dev.autoui.logistics.media.MediaSnapshot;
import java.util.EnumMap;
import java.util.List;
import dev.autoui.canvas.CanvasModel.Kind;
import dev.autoui.canvas.CanvasModel.PortRef;
import static dev.autoui.canvas.CanvasModel.Kind.*;

/** Layout is local. Each device group shares one node; relay control reads its primary container. */
public final class LiveCanvas {
    public static final int NODE_WIDTH = 168, NODE_HEIGHT = 152;
    private static final int ROW_PITCH = NODE_HEIGHT + 44;
    private enum MediaNodes {
        ENERGY(ENERGY_SOURCE, ENERGY_TARGET, ROW_PITCH), FLUID(FLUID_SOURCE, FLUID_TARGET, 2 * ROW_PITCH);

        final Kind source, target;
        final int row;
        MediaNodes(Kind source, Kind target, int row) {
            this.source = source;
            this.target = target;
            this.row = row;
        }
    }

    private final CanvasModel graph = new CanvasModel();
    private final CanvasLayout layout;
    private final EnumMap<Kind, CanvasModel.Node> mediaNodes = new EnumMap<>(Kind.class);
    private final CanvasModel.Node source;
    private final CanvasModel.Node target;
    private CanvasModel.Node machine;
    private CanvasModel.Node relay;
    private int mask = -1;
    private Route route;
    private ControlSource controlSource;

    public LiveCanvas() { this(new CanvasLayout()); }

    public LiveCanvas(CanvasLayout layout) {
        this.layout = layout;
        source = add(SOURCE, 0, 0);
        target = add(STORAGE, 470, 0);
    }

    public CanvasModel graph() { return graph; }

    public static boolean isFlowing(boolean running, Status status, double perMinute) {
        return running && (status == Status.MOVED
                || perMinute > 0 && (status == Status.WAITING || status == Status.SEARCHING));
    }

    private CanvasModel.Node add(Kind kind, int defaultX, int defaultY) {
        var pos = layout.position(kind, defaultX, defaultY);
        return graph.add(kind, pos.x(), pos.y());
    }

    private CanvasModel.Node mediaNode(Kind kind, boolean bound, int x, int y) {
        var node = mediaNodes.get(kind);
        if (!bound && node != null) {
            layout.move(kind, node.x(), node.y());
            graph.remove(node.id());
            mediaNodes.remove(kind);
        }
        if (!bound || node != null) return bound ? node : null;
        var preferred = layout.position(kind, x, y);
        double row = preferred.y();
        // A previously arranged lane may use the default row of a newly bound kind.
        while (overlap(preferred.x(), row)) row += ROW_PITCH;
        var added = graph.add(kind, preferred.x(), row);
        mediaNodes.put(kind, added);
        return added;
    }

    private boolean overlap(double x, double y) {
        for (var node : graph.nodes()) {
            if (Math.abs(node.x() - x) < NODE_WIDTH && Math.abs(node.y() - y) < NODE_HEIGHT) return true;
        }
        return false;
    }

    public void rememberPositions() {
        for (var node : graph.nodes()) layout.move(node.kind(), node.x(), node.y());
    }

    public boolean sync(boolean input, boolean output, boolean furnace, boolean stockRelay,
                        Route route, ControlSource controlSource) {
        return sync(input, output, furnace, stockRelay, route, controlSource, MediaSnapshot.EMPTY);
    }

    public boolean sync(boolean input, boolean output, boolean furnace, boolean stockRelay,
                        Route route, ControlSource controlSource, MediaSnapshot media) {
        var nextControl = stockRelay && controlSource != null ? controlSource : ControlSource.NONE;
        int next = (input ? 1 : 0) | (output ? 2 : 0) | (furnace ? 4 : 0) | (stockRelay ? 8 : 0)
                | (media.energy().source().bound() ? 16 : 0) | (media.energy().target().bound() ? 32 : 0)
                | (media.fluid().source().bound() ? 64 : 0) | (media.fluid().target().bound() ? 128 : 0);
        if (next == mask && route == this.route && nextControl == this.controlSource) return false;
        mask = next;
        this.route = route;
        this.controlSource = nextControl;
        for (var edge : List.copyOf(graph.edges())) graph.disconnect(edge);
        if (furnace && machine == null) machine = add(FOUNDRY, 235, 0);
        if (!furnace && machine != null) {
            layout.move(machine.kind(), machine.x(), machine.y());
            graph.remove(machine.id());
            machine = null;
        }
        if (stockRelay && relay == null) relay = add(RULE, 470, 196);
        if (!stockRelay && relay != null) {
            layout.move(relay.kind(), relay.x(), relay.y());
            graph.remove(relay.id());
            relay = null;
        }
        if (route == Route.FURNACE && machine != null) {
            if (input) graph.connect(source.port("items_out"), machine.port("items_in"));
            if (output) graph.connect(machine.port("items_out"), target.port("items_in"));
        } else if (route == Route.DIRECT && input && output) {
            graph.connect(source.port("items_out"), target.port("items_in"));
        }
        if (relay != null) {
            if (nextControl == ControlSource.TARGET && output) {
                graph.connect(target.port("level_out"), relay.port("level_in"));
            } else if (nextControl == ControlSource.SOURCE && input) {
                graph.connect(source.port("level_out"), relay.port("level_in"));
            }
        }
        for (var nodes : MediaNodes.values()) {
            var link = media.link(nodes.source.mediaKind());
            var from = mediaNode(nodes.source, link.source().bound(), 0, nodes.row);
            var to = mediaNode(nodes.target, link.target().bound(), 235, nodes.row);
            if (from != null && to != null) {
                graph.connect(from.port(from.kind().ports().getFirst().id()), to.port(to.kind().ports().getFirst().id()));
            }
        }
        return true;
    }

    public boolean editable(PortRef port) {
        if (port == null || mask < 0) return false;
        if ((mask & 3) == 3 && (port.equals(source.port("items_out"))
                || port.equals(target.port("items_in")) || (machine != null
                && (port.equals(machine.port("items_in")) || port.equals(machine.port("items_out")))))) {
            return true;
        }
        if (relay != null) {
            if (port.equals(relay.port("level_in")) && (mask & 3) != 0) return true;
            if (port.equals(source.port("level_out")) && (mask & 1) != 0) return true;
            if (port.equals(target.port("level_out")) && (mask & 2) != 0) return true;
        }
        return false;
    }

    public Route routeFor(PortRef first, PortRef second) {
        if (!editable(first) || !editable(second)) return null;
        var firstPort = graph.resolve(first);
        var secondPort = graph.resolve(second);
        if (firstPort == null || secondPort == null
                || firstPort.type() != CanvasModel.Type.ITEM || secondPort.type() != CanvasModel.Type.ITEM
                || firstPort.output() == secondPort.output()) return null;
        var from = firstPort.output() ? first : second;
        var to = from.equals(first) ? second : first;
        if (from.equals(source.port("items_out")) && to.equals(target.port("items_in"))) return Route.DIRECT;
        if (machine != null && ((from.equals(source.port("items_out")) && to.equals(machine.port("items_in")))
                || (from.equals(machine.port("items_out")) && to.equals(target.port("items_in"))))) return Route.FURNACE;
        return null;
    }

    public ControlSource controlSourceFor(PortRef first, PortRef second) {
        if (relay == null || !editable(first) || !editable(second)) return null;
        var firstPort = graph.resolve(first);
        var secondPort = graph.resolve(second);
        if (firstPort == null || secondPort == null
                || firstPort.type() != CanvasModel.Type.NUMBER || secondPort.type() != CanvasModel.Type.NUMBER
                || firstPort.output() == secondPort.output()) return null;
        var from = firstPort.output() ? first : second;
        var to = from.equals(first) ? second : first;
        if (!to.equals(relay.port("level_in"))) return null;
        if (from.equals(target.port("level_out"))) return ControlSource.TARGET;
        if (from.equals(source.port("level_out"))) return ControlSource.SOURCE;
        return null;
    }
}
