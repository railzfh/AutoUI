package dev.autoui.canvas;

import java.util.List;
import static dev.autoui.canvas.CanvasModel.Kind.*;

/** Layout is local; only connected, bound endpoints produce cables. */
public final class LiveCanvas {
    private final CanvasModel graph = new CanvasModel();
    private final CanvasModel.Node source = graph.add(SOURCE, 0, 0);
    private final CanvasModel.Node target = graph.add(STORAGE, 470, 0);
    private CanvasModel.Node machine;
    private CanvasModel.Node relay;
    private int mask = -1;

    public CanvasModel graph() { return graph; }

    public boolean sync(boolean input, boolean output, boolean furnace, boolean stockRelay) {
        int next = (input ? 1 : 0) | (output ? 2 : 0) | (furnace ? 4 : 0) | (stockRelay ? 8 : 0);
        if (next == mask) return false;
        mask = next;
        for (var edge : List.copyOf(graph.edges())) graph.disconnect(edge);
        if (furnace && machine == null) machine = graph.add(FOUNDRY, 235, 0);
        if (!furnace && machine != null) {
            graph.remove(machine.id());
            machine = null;
        }
        if (stockRelay && relay == null) relay = graph.add(RULE, 470, 169);
        if (!stockRelay && relay != null) {
            graph.remove(relay.id());
            relay = null;
        }
        if (machine != null) {
            if (input) graph.connect(source.port("items_out"), machine.port("items_in"));
            if (output) graph.connect(machine.port("items_out"), target.port("items_in"));
        } else if (input && output) {
            graph.connect(source.port("items_out"), target.port("items_in"));
        }
        if (output && relay != null) graph.connect(target.port("level_out"), relay.port("level_in"));
        return true;
    }
}
