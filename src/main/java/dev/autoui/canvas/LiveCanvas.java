package dev.autoui.canvas;

import dev.autoui.logistics.LiveLineNetwork.Route;
import java.util.List;
import dev.autoui.canvas.CanvasModel.Kind;
import dev.autoui.canvas.CanvasModel.PortRef;
import static dev.autoui.canvas.CanvasModel.Kind.*;

/** Layout is local; only connected, bound endpoints produce cables. */
public final class LiveCanvas {
    private final CanvasModel graph = new CanvasModel();
    private final CanvasLayout layout;
    private final CanvasModel.Node source;
    private final CanvasModel.Node target;
    private CanvasModel.Node machine;
    private CanvasModel.Node relay;
    private int mask = -1;
    private Route route;

    public LiveCanvas() { this(new CanvasLayout()); }

    public LiveCanvas(CanvasLayout layout) {
        this.layout = layout;
        source = add(SOURCE, 0, 0);
        target = add(STORAGE, 470, 0);
    }

    public CanvasModel graph() { return graph; }

    private CanvasModel.Node add(Kind kind, int defaultX, int defaultY) {
        var pos = layout.position(kind, defaultX, defaultY);
        return graph.add(kind, pos.x(), pos.y());
    }

    public void rememberPositions() {
        for (var node : graph.nodes()) layout.move(node.kind(), node.x(), node.y());
    }

    public boolean sync(boolean input, boolean output, boolean furnace, boolean stockRelay, Route route) {
        int next = (input ? 1 : 0) | (output ? 2 : 0) | (furnace ? 4 : 0) | (stockRelay ? 8 : 0);
        if (next == mask && route == this.route) return false;
        mask = next;
        this.route = route;
        for (var edge : List.copyOf(graph.edges())) graph.disconnect(edge);
        if (furnace && machine == null) machine = add(FOUNDRY, 235, 0);
        if (!furnace && machine != null) {
            layout.move(machine.kind(), machine.x(), machine.y());
            graph.remove(machine.id());
            machine = null;
        }
        if (stockRelay && relay == null) relay = add(RULE, 470, 169);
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
        if (output && relay != null) graph.connect(target.port("level_out"), relay.port("level_in"));
        return true;
    }

    public boolean editable(PortRef port) {
        return port != null && mask >= 0 && (mask & 3) == 3 && (port.equals(source.port("items_out"))
                || port.equals(target.port("items_in")) || (machine != null
                && (port.equals(machine.port("items_in")) || port.equals(machine.port("items_out")))));
    }

    public Route routeFor(PortRef first, PortRef second) {
        if (!editable(first) || !editable(second)) return null;
        var from = graph.resolve(first).output() ? first : second;
        var to = from.equals(first) ? second : first;
        if (from.equals(source.port("items_out")) && to.equals(target.port("items_in"))) return Route.DIRECT;
        if (machine != null && ((from.equals(source.port("items_out")) && to.equals(machine.port("items_in")))
                || (from.equals(machine.port("items_out")) && to.equals(target.port("items_in"))))) return Route.FURNACE;
        return null;
    }
}
