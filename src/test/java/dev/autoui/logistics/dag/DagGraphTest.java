package dev.autoui.logistics.dag;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import static dev.autoui.logistics.dag.MediaType.ENERGY;
import static dev.autoui.logistics.dag.MediaType.FLUID;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static org.junit.jupiter.api.Assertions.*;

class DagGraphTest {
    @Test
    void nodePoliciesAreImmutableOrderedAndPartOfGraphIdentity() {
        var members = new ArrayList<>(List.of(15, 1));
        var policies = new HashMap<>(Map.of(31, new NodePolicy(true, ParallelDispatchMode.PRIORITY_FILL, members)));
        var graph = new DagGraph(List.of(0, 31), List.of(), List.of(), policies, ExecutionProfile.DEFAULT);
        members.clear();
        policies.clear();

        assertEquals(List.of(15, 1), graph.policy(31).members(), "declared priority is preserved");
        assertEquals(NodePolicy.DEFAULT, graph.policy(0));
        assertNotEquals(new DagGraph(graph.nodes(), List.of()), graph);
        assertThrows(UnsupportedOperationException.class, () -> graph.policies().clear());
        assertThrows(UnsupportedOperationException.class, () -> graph.policy(31).members().clear());
    }

    @Test
    void memberIdsCannotCollideWithThePrimaryOrBelongToUnknownNodes() {
        assertAll(
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new NodePolicy(false, ParallelDispatchMode.ROUND_ROBIN, List.of(0))),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new NodePolicy(false, ParallelDispatchMode.ROUND_ROBIN, List.of(16))),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new NodePolicy(false, ParallelDispatchMode.ROUND_ROBIN, List.of(1, 1))),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new DagGraph(List.of(0), List.of(), List.of(), Map.of(1, NodePolicy.DEFAULT), ExecutionProfile.DEFAULT)));
    }

    @Test
    void aPhysicalItemPortCannotOwnAnImplicitAndExplicitRouteTable() {
        var paused = new DagGraph.Edge(0, 0, 1, List.of("minecraft:stone"), false, -1, ITEM, 5, 0);
        var fallback = edge(1, 0, 2);
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(List.of(0, 1, 2),
                List.of(paused, fallback), List.of(port(0, ITEM, 5), port(1, ITEM, 0))));
    }

    @Test
    void implicitItemFacesCannotBypassDirectionalDeclarationsOnEitherEndpoint() {
        var implicit = List.of(edge(0, 0, 1));
        for (var directional : List.of(new DagGraph.Port(0, ITEM, 0, 1), new DagGraph.Port(1, ITEM, 0, 2))) {
            assertThrows(IllegalArgumentException.class, () -> new DagGraph(List.of(0, 1), implicit, List.of(directional)));
        }
    }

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

        var singleton = new DagGraph(List.of(31), List.of());
        assertEquals(List.of(List.of(31)), singleton.layers());
        assertEquals(1, singleton.depth());
    }

    @Test
    void acceptsTheMaximumNodeEdgeAndDepthBudgets() {
        var nodes = IntStream.range(0, 32).boxed().toList();
        var edges = new ArrayList<DagGraph.Edge>();
        for (int from = 0; from < 6; from++) {
            for (int to = 24; to < 32; to++) {
                edges.add(edge(edges.size(), from, to));
            }
        }
        assertEquals(nodes, new DagGraph(nodes, edges).order());
        assertEquals(47, new DagGraph(nodes, edges).edges().getLast().id());
        assertEquals(8, new DagGraph(nodes, chain(8)).depth());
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
        var edges = new ArrayList<>(chain(9));
        edges.add(edge(8, 0, 8));

        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph(IntStream.range(0, 9).boxed().toList(), edges));
    }

    @Test
    void rejectsMalformedNodeSets() {
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(null, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(Arrays.asList(0, null), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(List.of(1, 1), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(List.of(-1), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(List.of(32), List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph(IntStream.range(0, 33).boxed().toList(), List.of()));
    }

    @Test
    void rejectsMalformedEdgeSets() {
        var nodes = List.of(0, 1, 2);
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, null));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, Arrays.asList(edge(0, 0, 1), null)));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, List.of(edge(-1, 0, 1))));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, List.of(edge(48, 0, 1))));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, List.of(edge(0, 0, 3))));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, List.of(edge(0, 3, 1))));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, List.of(edge(0, 1, 1))));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, List.of(edge(0, 0, 1), edge(0, 1, 2))));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes,
                List.of(edge(0, 0, 1), new DagGraph.Edge(1, 0, 1, List.of("minecraft:stone"), false, -1))));
        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph(nodes, Collections.nCopies(49, edge(0, 0, 1))));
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

    @Test
    void parallelEdgesHaveOneTopologyAndAStablePrecompiledSchedule() {
        var ports = new ArrayList<>(List.of(port(3, FLUID, 0), port(3, FLUID, 2), port(7, FLUID, 1), port(7, FLUID, 4),
                port(3, ENERGY, 0), port(7, ENERGY, 1), port(7, ITEM, 3), port(31, ITEM, 5)));
        var edges = List.of(typedEdge(47, 3, 7, FLUID, 0, 1), typedEdge(20, 3, 7, FLUID, 2, 1),
                typedEdge(6, 3, 7, FLUID, 0, 4), typedEdge(14, 3, 7, ENERGY, 0, 1),
                typedEdge(0, 7, 31, ITEM, 3, 5));
        var graph = new DagGraph(List.of(31, 8, 7, 3), edges, ports);
        ports.clear();

        assertEquals(List.of(3, 7, 8, 31), graph.order());
        assertEquals(List.of(List.of(3, 8), List.of(7), List.of(31)), graph.layers());
        assertEquals(List.of(6, 14, 20, 47, 0), graph.orderedEdges().stream().map(DagGraph.Edge::id).toList());
        assertEquals(8, graph.ports().size());
        assertThrows(UnsupportedOperationException.class, () -> graph.ports().clear());
        assertSame(graph.order(), graph.order());
        assertSame(graph.layers(), graph.layers());
        assertSame(graph.orderedEdges(), graph.orderedEdges());
    }

    @Test
    void rejectsACycleInTheUnionOfDifferentMediaEvenIfTheClosingEdgeIsPaused() {
        var ports = List.of(port(0, ITEM, 0), port(1, ITEM, 1), port(1, FLUID, 2), port(31, FLUID, 3),
                port(31, ENERGY, 4), port(0, ENERGY, 5));
        var edges = List.of(typedEdge(0, 0, 1, ITEM, 0, 1), typedEdge(1, 1, 31, FLUID, 2, 3),
                new DagGraph.Edge(47, 31, 0, List.of(), false, -1, ENERGY, 4, 5));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new DagGraph(List.of(0, 1, 31), edges, ports)).getMessage().startsWith("Cycle rejected"));
    }

    @Test
    void onlyExplicitFeedbackCanCloseTheLoopWithoutAddingLayers() {
        var nodes = List.of(0, 1, 2);
        var forward = List.of(edge(0, 0, 1), policy(1, 1, 2, EdgeRole.OVERFLOW, 0));
        var feedback = policy(2, 2, 0, EdgeRole.FEEDBACK, 0);
        var edges = List.of(forward.get(0), forward.get(1), feedback);
        var graph = new DagGraph(nodes, edges);
        assertEquals(List.of(List.of(0), List.of(1), List.of(2)), graph.layers());
        assertEquals(List.of(2, 0, 1), graph.orderedEdges().stream().map(DagGraph.Edge::id).toList());
        var restricted = new ExecutionProfile(3, 3, 3, Set.of(ITEM), false, false,
                3, 8, 0, 0, 20, 64, 128);
        assertThrows(IllegalArgumentException.class, () -> graph.validate(restricted));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, edges, List.of(), restricted));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes,
                List.of(forward.get(0), forward.get(1), policy(2, 2, 0, EdgeRole.OVERFLOW, 0))));
        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph(nodes, List.of(policy(0, 1, 1, EdgeRole.FEEDBACK, 3))));
    }

    @Test
    void sortsEachPriorityInTopologicalSourceAndStableEdgeOrder() {
        var graph = new DagGraph(List.of(0, 1, 2, 3, 4, 5), List.of(
                policy(8, 1, 2, EdgeRole.NORMAL, 2), policy(3, 1, 3, EdgeRole.NORMAL, 3),
                policy(9, 0, 1, EdgeRole.NORMAL, 3), policy(5, 2, 0, EdgeRole.FEEDBACK, 0),
                policy(4, 3, 4, EdgeRole.OVERFLOW, 3), policy(6, 4, 5, EdgeRole.NORMAL, 0)));
        assertEquals(List.of(5, 9, 3, 8, 6, 4), graph.orderedEdges().stream().map(DagGraph.Edge::id).toList());
        assertThrows(IllegalArgumentException.class, () -> policy(0, 0, 1, EdgeRole.NORMAL, -1));
        assertThrows(IllegalArgumentException.class, () -> policy(0, 0, 1, EdgeRole.NORMAL, 4));
    }

    @Test
    void overflowCanCarryUnmatchedStockButCannotStealAnExplicitlyOwnedFluid() {
        var normal = typedEdge(10, 0, 1, FLUID, 0, 1);
        var overflow = new DagGraph.Edge(1, 0, 2, List.of(), true, -1, FLUID, 0, 1,
                EdgeRole.OVERFLOW, 3, ThresholdRule.NONE);
        var hash = "a".repeat(64);
        var exact = new DagGraph.Edge(47, 0, 3, List.of("minecraft:water#" + hash), false, -1, FLUID, 0, 1,
                EdgeRole.NORMAL, 0, new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.ABSOLUTE, 4));
        var graph = new DagGraph(List.of(0, 1, 2, 3), List.of(normal, overflow, exact),
                List.of(port(0, FLUID, 0), port(1, FLUID, 1), port(2, FLUID, 1), port(3, FLUID, 1)));

        assertEquals(10, graph.route(0, FLUID, 0, "minecraft:water", null));
        assertTrue(graph.routesTo(normal, "minecraft:water", null));
        assertTrue(graph.routesTo(overflow, "minecraft:water", null));
        assertTrue(graph.routesTo(exact, "minecraft:water", hash));
        assertFalse(graph.routesTo(normal, "minecraft:water", hash));
        assertFalse(graph.routesTo(overflow, "minecraft:water", hash));
    }

    @Test
    void anExplicitOwnerUsesRoleAndPriorityBeforeItsStableId() {
        var normal = new DagGraph.Edge(0, 0, 1, List.of("minecraft:stone"), true, -1, ITEM, -1, -1,
                EdgeRole.NORMAL, 3, ThresholdRule.NONE);
        var feedback = new DagGraph.Edge(3, 0, 2, normal.allow(), true, -1, ITEM, -1, -1,
                EdgeRole.FEEDBACK, 0, ThresholdRule.NONE);
        var stronger = new DagGraph.Edge(47, 0, 3, normal.allow(), false, -1, ITEM, -1, -1,
                EdgeRole.FEEDBACK, 1, ThresholdRule.NONE);
        var graph = new DagGraph(List.of(0, 1, 2, 3), List.of(normal, feedback, stronger));
        assertEquals(47, graph.route(0, "minecraft:stone"));
        assertFalse(graph.routesTo(normal, "minecraft:stone", null));
        assertFalse(graph.routesTo(feedback, "minecraft:stone", null));
    }

    @Test
    void cannotUseUndeclaredPortsOrRepeatAnIdenticalConnection() {
        var nodes = List.of(0, 31);
        var source = port(0, FLUID, 0);
        var target = port(31, FLUID, 5);
        var edge = typedEdge(47, 0, 31, FLUID, 0, 5);
        assertThrows(IllegalArgumentException.class, () -> port(0, FLUID, -1));
        assertThrows(IllegalArgumentException.class, () -> port(0, ITEM, 6));
        assertThrows(IllegalArgumentException.class, () -> port(0, null, 0));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, List.of(), List.of(port(1, ITEM, 0))));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, List.of(), List.of(source, source)));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes, List.of(edge), List.of(source)));
        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph(nodes, List.of(edge), List.of(source, port(31, ENERGY, 5))));
        assertThrows(IllegalArgumentException.class, () -> new DagGraph(nodes,
                List.of(edge, typedEdge(1, 0, 31, FLUID, 0, 5)), List.of(source, target)));
        assertThrows(IllegalArgumentException.class, () -> typedEdge(0, 0, 31, ITEM, -1, 5));
        assertThrows(IllegalArgumentException.class, () -> typedEdge(0, 0, 31, FLUID, -1, -1));
    }

    @Test
    void componentAndFluidIdRulesWinBeforeFallbackOnTheirOwnSourcePort() {
        var a = "a".repeat(64);
        var b = "b".repeat(64);
        var ports = List.of(port(0, FLUID, 0), port(0, FLUID, 2), port(0, ITEM, 2), port(0, ENERGY, 0),
                port(1, FLUID, 1), port(2, FLUID, 1), port(3, FLUID, 1), port(4, FLUID, 1), port(5, FLUID, 1),
                port(1, ITEM, 1), port(1, ENERGY, 1));
        var paused = new DagGraph.Edge(30, 0, 2, List.of("minecraft:water#" + a), false, -1, FLUID, 0, 1);
        var graph = new DagGraph(List.of(0, 1, 2, 3, 4, 5), List.of(
                new DagGraph.Edge(20, 0, 3, List.of("minecraft:water#" + b), true, -1, FLUID, 0, 1),
                new DagGraph.Edge(40, 0, 4, List.of("test:oil", "minecraft:water"), true, -1, FLUID, 0, 1),
                typedEdge(45, 0, 5, FLUID, 2, 1), typedEdge(2, 0, 1, ITEM, 2, 1),
                typedEdge(3, 0, 1, ENERGY, 0, 1), typedEdge(0, 0, 1, FLUID, 0, 1), paused), ports);

        assertEquals(30, graph.route(0, FLUID, 0, "minecraft:water", a));
        assertFalse(paused.isOpen(true, null));
        assertEquals(20, graph.route(0, FLUID, 0, "minecraft:water", b));
        assertEquals(40, graph.route(0, FLUID, 0, "minecraft:water", null));
        assertEquals(40, graph.route(0, FLUID, 0, "test:oil", b));
        assertEquals(0, graph.route(0, FLUID, 0, "minecraft:lava", a));
        assertEquals(45, graph.route(0, FLUID, 2, "minecraft:water", a));
        assertEquals(-1, graph.route(0, FLUID, 1, "minecraft:water", a));
        assertEquals(2, graph.route(0, ITEM, 2, "minecraft:stone", null));
        assertEquals(-1, graph.route(0, ENERGY, 0, null, null));
        assertEquals(-1, graph.route(32, ENERGY, 0, null, null));
    }

    @Test
    void componentRulesAreCanonicalAndOnlyFluidsCanUseThem() {
        var hash = "f".repeat(64);
        for (var rule : List.of("@minecraft", "water", "minecraft:", "minecraft:Water",
                "minecraft:water#" + "f".repeat(63), "minecraft:water#" + "F".repeat(64),
                "minecraft:water#" + hash + "#", "a:" + "x".repeat(127) + "#" + hash)) {
            assertThrows(IllegalArgumentException.class,
                    () -> new DagGraph.Edge(0, 0, 1, List.of(rule), true, -1, FLUID, 0, 1));
        }
        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph.Edge(0, 0, 1, List.of("minecraft:water#" + hash), true, -1));
        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph.Edge(0, 0, 1, List.of("minecraft:water"), true, -1, ENERGY, 0, 1));
    }

    @Test
    void energyEdgesShareAPortWithoutElectingAMaterialRoute() {
        var ports = List.of(port(0, ENERGY, 0), port(1, ENERGY, 1), port(1, ENERGY, 2));
        var paused = new DagGraph.Edge(5, 0, 1, List.of(), false, -1, ENERGY, 0, 2);
        var graph = new DagGraph(List.of(0, 1), List.of(typedEdge(12, 0, 1, ENERGY, 0, 1), paused), ports);
        assertFalse(paused.isOpen(true, null));
        assertEquals(-1, graph.route(0, ENERGY, 0, null, null));
        assertTrue(graph.orderedEdges().getLast().isOpen(true, null));
    }

    private static DagGraph.Port port(int node, MediaType type, int face) {
        return new DagGraph.Port(node, type, face);
    }

    private static DagGraph.Edge typedEdge(int id, int from, int to, MediaType type, int fromFace, int toFace) {
        return new DagGraph.Edge(id, from, to, List.of(), true, -1, type, fromFace, toFace);
    }

    private static DagGraph.Edge policy(int id, int from, int to, EdgeRole role, int priority) {
        return new DagGraph.Edge(id, from, to, List.of(), true, -1, ITEM, -1, -1,
                role, priority, ThresholdRule.NONE);
    }

    private static List<DagGraph.Edge> chain(int nodes) {
        return IntStream.range(0, nodes - 1).mapToObj(i -> edge(i, i, i + 1)).toList();
    }

    private static DagGraph.Edge edge(int id, int from, int to) {
        return new DagGraph.Edge(id, from, to, List.of(), true, -1);
    }
}
