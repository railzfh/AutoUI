package dev.autoui.logistics.dag;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class DagGraphTest {
    @Test
    void usesStableIdsForTopologicalTiesAndLongestPathsForLayers() {
        var nodes = List.of(12, 9, 7, 5, 3, 1);
        var edges = List.of(edge(8, 9, 7), edge(4, 7, 3), edge(5, 1, 3),
                edge(2, 1, 5), edge(1, 3, 12));
        var graph = new DagGraph(nodes, edges);
        var reordered = new DagGraph(nodes.reversed(), edges.reversed());

        assertEquals(List.of(1, 5, 9, 7, 3, 12), graph.order());
        assertEquals(graph.order(), reordered.order());
        assertEquals(List.of(List.of(1, 9), List.of(5, 7), List.of(3), List.of(12)), graph.layers());
        assertEquals(graph.layers(), reordered.layers());
        assertEquals(4, graph.depth());
    }

    @Test
    void supportsEmptyGraphsAndTreatsAnIsolatedNodeAsDepthOne() {
        var empty = new DagGraph(List.of(), List.of());
        assertEquals(List.of(), empty.order());
        assertEquals(List.of(), empty.layers());
        assertEquals(0, empty.depth());
        assertEquals(-1, empty.route(0, "minecraft:stone"));

        var singleton = new DagGraph(List.of(15), List.of());
        assertEquals(List.of(List.of(15)), singleton.layers());
        assertEquals(1, singleton.depth());
    }

    @Test
    void acceptsTheMaximumNodeEdgeAndDepthBudgets() {
        var nodes = IntStream.range(0, 16).boxed().toList();
        var edges = new ArrayList<DagGraph.Edge>();
        for (int from = 0; from < 6; from++) {
            for (int to = 6; to < 10; to++) {
                edges.add(edge(edges.size(), from, to));
            }
        }
        assertEquals(nodes, new DagGraph(nodes, edges).order());
        assertEquals(23, new DagGraph(nodes, edges).edges().getLast().id());
        assertEquals(6, new DagGraph(nodes, chain(6)).depth());
    }

    @Test
    void rejectsCyclesEvenInDisconnectedOrPausedPartsOfTheGraph() {
        var paused = new DagGraph.Edge(3, 7, 9, List.of(), false, -1);
        var error = assertThrows(IllegalArgumentException.class, () -> new DagGraph(List.of(0, 1, 7, 9, 11),
                List.of(edge(0, 0, 1), paused, edge(4, 9, 11), edge(5, 11, 7))));

        assertTrue(error.getMessage().contains("Cycle"));
    }

    @Test
    void rejectsAnOverDepthPathEvenWhenAShorterPathExists() {
        var edges = new ArrayList<>(chain(7));
        edges.add(edge(8, 0, 6));

        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph(List.of(0, 1, 2, 3, 4, 5, 6), edges));
    }

    @Test
    void rejectsMalformedNodeSets() {
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(null, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(Arrays.asList(0, null), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(List.of(1, 1), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(List.of(-1), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(List.of(16), List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph(IntStream.range(0, 17).boxed().toList(), List.of()));
    }

    @Test
    void rejectsMalformedEdgeSets() {
        var nodes = List.of(0, 1, 2);
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, null));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, Arrays.asList(edge(0, 0, 1), null)));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, List.of(edge(-1, 0, 1))));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, List.of(edge(24, 0, 1))));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, List.of(edge(0, 0, 3))));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, List.of(edge(0, 3, 1))));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, List.of(edge(0, 1, 1))));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, List.of(edge(0, 0, 1), edge(0, 1, 2))));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes,
                List.of(edge(0, 0, 1), new DagGraph.Edge(1, 0, 1, List.of("minecraft:stone"), false, -1))));
        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph(nodes, Collections.nCopies(25, edge(0, 0, 1))));
    }

    @Test
    void validatesRelayReferencesButDoesNotTreatThemAsTransferEdges() {
        var nodes = List.of(0, 1, 2);
        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph(nodes, List.of(new DagGraph.Edge(0, 0, 1, List.of(), true, -2))));
        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph(nodes, List.of(new DagGraph.Edge(0, 0, 1, List.of(), true, 3))));

        var graph = new DagGraph(nodes, List.of(new DagGraph.Edge(0, 0, 1, List.of(), true, 2)));
        assertEquals(List.of(List.of(0, 2), List.of(1)), graph.layers());
    }

    @Test
    void validatesAllowlistSizesAndRejectsMissingItemIds() {
        var allowed = IntStream.range(0, 16).mapToObj(i -> "test:" + i).toList();
        assertEquals(16, new DagGraph.Edge(0, 0, 1, allowed, true, -1).allow().size());
        var maxItem = "test:" + "a".repeat(123);
        assertEquals(0, new DagGraph(List.of(0, 1), List.of(
                new DagGraph.Edge(0, 0, 1, List.of(maxItem), true, -1))).route(0, maxItem));

        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph.Edge(0, 0, 1, Collections.nCopies(17, "test:item"), true, -1));
        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph.Edge(0, 0, 1, List.of(maxItem + "a"), true, -1));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph.Edge(0, 0, 1, null, true, -1));
        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph.Edge(0, 0, 1, Arrays.asList("test:item", null), true, -1));
        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph.Edge(0, 0, 1, List.of(" "), true, -1));
    }

    @Test
    void snapshotsTheGraphAndKeepsItUnchangedWhenAnEditIsRejected() {
        var filters = new ArrayList<>(List.of("minecraft:stone"));
        var nodes = new ArrayList<>(List.of(0, 1));
        var edges = new ArrayList<>(List.of(new DagGraph.Edge(9, 0, 1, filters, true, -1)));
        var graph = new DagGraph(nodes, edges);

        filters.clear();
        edges.add(edge(3, 1, 0));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, edges));
        nodes.clear();
        assertEquals(List.of(0, 1), graph.nodes());
        assertEquals(1, graph.edges().size());
        assertEquals(9, graph.route(0, "minecraft:stone"));
        assertEquals(-1, graph.route(0, "minecraft:dirt"));
        assertThrows(UnsupportedOperationException.class, () -> graph.nodes().clear());
        assertThrows(UnsupportedOperationException.class, () -> graph.edges().clear());
        assertThrows(UnsupportedOperationException.class, () -> graph.edges().getFirst().allow().clear());
        assertThrows(UnsupportedOperationException.class, () -> graph.order().clear());
        assertThrows(UnsupportedOperationException.class, () -> graph.layers().getFirst().clear());
    }

    @Test
    void explicitMatchesWinRegardlessOfEdgeStateOrStorageOrder() {
        var stone = List.of("minecraft:stone");
        var paused = new DagGraph.Edge(3, 0, 2, stone, false, 5);
        var nodes = List.of(0, 1, 2, 3, 4, 5);
        var edges = List.of(edge(10, 0, 4), new DagGraph.Edge(7, 0, 3, stone, true, -1),
                paused, edge(1, 0, 1));
        var graph = new DagGraph(nodes, edges);

        assertEquals(3, graph.route(0, "minecraft:stone"));
        assertEquals(3, new DagGraph(nodes, edges.reversed()).route(0, "minecraft:stone"));
        assertFalse(paused.isOpen(true, relay -> true));
        assertEquals(1, graph.route(0, "minecraft:dirt"));
        assertEquals(-1, graph.route(4, "minecraft:stone"));
        assertEquals(-1, graph.route(0, null));
    }

    @Test
    void gatesOnlyTheWinningEdgeAndDoesNotProbeRelaysForAlreadyClosedEdges() {
        var gated = new DagGraph.Edge(7, 0, 1, List.of("minecraft:stone"), true, 3);
        var fallback = edge(2, 0, 2);
        var graph = new DagGraph(List.of(0, 1, 2, 3), List.of(fallback, gated));

        assertEquals(7, graph.route(0, "minecraft:stone"));
        assertFalse(gated.isOpen(true, relay -> false));
        assertFalse(gated.isOpen(true, null));
        assertTrue(gated.isOpen(true, relay -> relay == 3));
        assertFalse(gated.isOpen(false, relay -> fail("A paused line must not probe relays")));
        assertTrue(fallback.isOpen(true, relay -> fail("An unbound edge must not probe relays")));
        assertEquals(2, graph.route(0, "minecraft:dirt"));
    }

    private static List<DagGraph.Edge> chain(int nodes) {
        return IntStream.range(0, nodes - 1).mapToObj(i -> edge(i, i, i + 1)).toList();
    }

    private static DagGraph.Edge edge(int id, int from, int to) {
        return new DagGraph.Edge(id, from, to, List.of(), true, -1);
    }
}
