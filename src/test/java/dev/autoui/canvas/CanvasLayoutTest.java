package dev.autoui.canvas;

import org.junit.jupiter.api.Test;

import java.util.List;

import static dev.autoui.canvas.CanvasModel.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class CanvasLayoutTest {
    @Test
    void arrangesRepeatedDemoNodesWithoutOverlappingCardsOrChangingWires() {
        var graph = CanvasModel.demo();
        graph.add(SOURCE, 0, 0);
        graph.add(MACHINE, 0, 0);
        graph.add(RULE, 0, 0);
        var wiring = List.copyOf(graph.edges());
        CanvasLayout.arrange(graph, 168, 125);
        var nodes = List.copyOf(graph.nodes());
        for (int i = 0; i < nodes.size(); i++) {
            for (int j = i + 1; j < nodes.size(); j++) {
                var a = nodes.get(i);
                var b = nodes.get(j);
                assertTrue(Math.abs(a.x() - b.x()) >= 168 || Math.abs(a.y() - b.y()) >= 125,
                        () -> a.kind() + " overlaps " + b.kind());
            }
        }
        double lastItemRow = nodes.stream().filter(n -> n.kind() != RULE && n.kind() != WATCH)
                .mapToDouble(CanvasModel.Node::y).max().orElseThrow();
        assertTrue(nodes.stream().filter(n -> n.kind() == RULE || n.kind() == WATCH)
                .allMatch(n -> n.y() > lastItemRow + 125));
        assertEquals(wiring, graph.edges());
    }
}
