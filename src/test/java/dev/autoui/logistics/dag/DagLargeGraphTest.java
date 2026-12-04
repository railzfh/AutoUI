package dev.autoui.logistics.dag;

import dev.autoui.logistics.chemical.ChemicalStack;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static dev.autoui.logistics.dag.EdgeRole.FEEDBACK;
import static dev.autoui.logistics.dag.EdgeRole.NORMAL;
import static dev.autoui.logistics.dag.EdgeRole.OVERFLOW;
import static dev.autoui.logistics.dag.MediaType.CHEMICAL;
import static dev.autoui.logistics.dag.MediaType.ENERGY;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static org.junit.jupiter.api.Assertions.*;

class DagLargeGraphTest {
    @Test
    void candidateRejectsInputGrowthAndOnlyLooksUpOverridesForKnownNodes() {
        var grows = new java.util.concurrent.CopyOnWriteArrayList<>(List.of(1)) {
            @Override public java.util.Iterator<Integer> iterator() {
                addIfAbsent(2);
                return super.iterator();
            }
        };
        assertThrows(IllegalArgumentException.class, () -> DagGraph.compileCandidate(grows, List.of(), List.of(),
                Map.of(), Map.of(), profile(1, 1, 1)));
        // A sparse provider may have a huge backing table despite containing just one override.
        var sparse = new java.util.HashMap<Integer, CanvasPosition>() {
            @Override public Set<Map.Entry<Integer, CanvasPosition>> entrySet() {
                throw new AssertionError("the compiler should probe known node IDs");
            }
        };
        sparse.put(99, new CanvasPosition(10, 20));
        assertDoesNotThrow(() -> DagGraph.compileCandidate(List.of(10, 99), List.of(), List.of(),
                Map.of(), sparse, ExecutionProfile.DEFAULT));
        sparse.put(123, new CanvasPosition(0, 0));
        assertThrows(IllegalArgumentException.class, () -> DagGraph.compileCandidate(List.of(10, 99),
                List.of(), List.of(), Map.of(), sparse, ExecutionProfile.DEFAULT));
    }
    private static final List<Integer> NODES = IntStream.range(0, 500).mapToObj(DagLargeGraphTest::node).toList();
    private static final List<DagGraph.Edge> EDGES = forwardEdges();

    @Test
    void acceptsFiveHundredSparseNodesAndOneThousandEdgesAcrossThirtyNineLayers() {
        var graph = new DagGraph(NODES, EDGES);

        assertEquals(NODES, graph.nodes());
        assertEquals(EDGES, graph.edges());
        assertEquals(1000, graph.orderedEdges().size());
        assertEquals(39, graph.depth());
        assertEquals(13, graph.layers().getFirst().size());
        assertEquals(node(38), graph.layers().getLast().getLast());
        assertSame(EDGES.getFirst(), graph.edgeById(Integer.MAX_VALUE));
        assertNull(graph.edgeById(Integer.MAX_VALUE - 1));
        assertEquals(0, graph.nodeIndex(Integer.MAX_VALUE));
        assertEquals(499, graph.nodeIndex(NODES.getLast()));
        assertEquals(-1, graph.nodeIndex(Integer.MAX_VALUE - 1));
        assertEquals(0, graph.edgeIndex(Integer.MAX_VALUE));
        assertEquals(-1, graph.edgeIndex(Integer.MAX_VALUE - 1));
        var reordered = new DagGraph(NODES.reversed(), EDGES.reversed());
        assertEquals(499, reordered.nodeIndex(Integer.MAX_VALUE));
        assertEquals(999, reordered.edgeIndex(Integer.MAX_VALUE));
        assertEquals(-1, reordered.scheduleIndex(Integer.MAX_VALUE - 1));
        assertEquals(graph.scheduleIndex(Integer.MAX_VALUE), reordered.scheduleIndex(Integer.MAX_VALUE));
        assertSame(EDGES.getFirst(), reordered.orderedEdges().get(reordered.scheduleIndex(Integer.MAX_VALUE)));
        assertEquals(graph.order(), reordered.order());
        assertEquals(graph.layers(), reordered.layers());
        assertEquals(graph.orderedEdges(), reordered.orderedEdges());
    }

    @Test
    void onlyFeedbackMayCloseTheSparseGraphsForwardPath() {
        var edges = new ArrayList<>(EDGES);
        edges.add(edge(1000, 38, 0, OVERFLOW));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new DagGraph(NODES, edges))
                .getMessage().contains("Cycle"));

        edges.set(1000, edge(1000, 38, 0, FEEDBACK));
        var graph = new DagGraph(NODES, edges);
        assertEquals(39, graph.depth());
        assertEquals(edges.getLast(), graph.orderedEdges().getFirst());
    }

    @Test
    void explicitGraphLimitsStillApplyAboveTheFormerDefaults() {
        var accepted = new DagGraph(NODES, EDGES, List.of(), profile(500, 1000, 39));
        assertDoesNotThrow(() -> accepted.validate(profile(500, 1000, 39)));
        assertAll(
                () -> assertThrows(IllegalArgumentException.class, () -> accepted.validate(profile(499, 1000, 39))),
                () -> assertThrows(IllegalArgumentException.class, () -> accepted.validate(profile(500, 999, 39))),
                () -> assertThrows(IllegalArgumentException.class, () -> accepted.validate(profile(500, 1000, 38))));
    }

    @Test
    void classifiesAdvancedAndFallbackOwnersBeyondTheFirstScheduleWord() {
        var ports = new ArrayList<DagGraph.Port>();
        var edges = new ArrayList<DagGraph.Edge>();
        int from = node(0);
        ports.add(new DagGraph.Port(from, CHEMICAL, 2, DagGraph.Port.OUTPUT));
        for (int i = 1; i <= 70; i++) {
            ports.add(new DagGraph.Port(node(i), CHEMICAL, 2, DagGraph.Port.INPUT));
            edges.add(chemical(i, from, node(i), NORMAL, filter("other:absent")));
        }
        var explicit = chemical(0, from, node(71), NORMAL, filter("#c:oxidizers"));
        var primary = chemical(72, from, node(72), NORMAL, EdgeFilter.NONE);
        var overflow = chemical(73, from, node(73), OVERFLOW, EdgeFilter.NONE);
        for (var edge : List.of(explicit, primary, overflow)) {
            ports.add(new DagGraph.Port(edge.to(), CHEMICAL, 2, DagGraph.Port.INPUT));
            edges.add(edge);
        }
        var graph = new DagGraph(NODES.subList(0, 74), edges, ports);
        var oxygen = new ChemicalStack(ResourceLocation.parse("test:oxygen"), 1,
                ResourceLocation.parse("c:oxidizers")::equals);
        var hydrogen = new ChemicalStack(ResourceLocation.parse("test:hydrogen"), 1);

        assertEquals(explicit, graph.orderedEdges().get(71));
        assertEquals(new DagGraph.RouteOwners(explicit.id(), -1), graph.routeOwners(primary, oxygen));
        assertEquals(new DagGraph.RouteOwners(primary.id(), overflow.id()), graph.routeOwners(overflow, hydrogen));
        assertEquals(DagGraph.RouteOwners.NONE, graph.routeOwners(primary, ChemicalStack.EMPTY));
        assertTrue(graph.routesTo(explicit, oxygen));
        assertFalse(graph.routesTo(primary, oxygen));
        assertFalse(graph.routesTo(overflow, oxygen));
        assertFalse(graph.routesTo(explicit, hydrogen));
        assertTrue(graph.routesTo(primary, hydrogen));
        assertTrue(graph.routesTo(overflow, hydrogen));
    }

    @Test
    void considersOnlyHigherBucketEdgesSharingTheSameMediumAndEndpointRole() {
        int source = node(155), target = node(156);
        var edges = new ArrayList<DagGraph.Edge>();
        for (int i = 0; i < 70; i++) edges.add(edge(i, i * 2, i * 2 + 1, FEEDBACK));
        var lower = edge(70, 155, 156, OVERFLOW);
        var sameBucket = edge(71, 155, 157, OVERFLOW);
        var sameSource = edge(72, 155, 158, NORMAL);
        var sameTarget = edge(73, 159, 156, NORMAL);
        var reverseEndpoint = edge(74, 160, 155, NORMAL);
        var otherMedium = new DagGraph.Edge(edgeId(75), source, target, List.of(), true, -1, ENERGY, 2, 2);
        edges.addAll(List.of(lower, sameBucket, sameSource, sameTarget, reverseEndpoint, otherMedium));
        var graph = new DagGraph(NODES.subList(0, 161), edges,
                List.of(new DagGraph.Port(source, ENERGY, 2), new DagGraph.Port(target, ENERGY, 2)));
        int at = graph.scheduleIndex(lower.id());
        int sourceIndex = graph.scheduleIndex(sameSource.id()), targetIndex = graph.scheduleIndex(sameTarget.id());
        var eligible = new BitSet();
        eligible.set(graph.scheduleIndex(sameBucket.id()));
        eligible.set(graph.scheduleIndex(otherMedium.id()));
        eligible.set(graph.scheduleIndex(reverseEndpoint.id()));

        assertTrue(sourceIndex >= 70 && targetIndex >= 70);
        var index = graph.newContention();
        int bucket = graph.bucketStart(DagSchedule.bucket(lower));
        index.refresh(eligible, ignored -> false);
        assertFalse(index.hasHigher(at, bucket));
        eligible.set(sourceIndex);
        index.refresh(eligible, ignored -> false);
        assertTrue(index.hasHigher(at, bucket));
        index.refresh(eligible, i -> i == sourceIndex);
        assertFalse(index.hasHigher(at, bucket));
        eligible.set(targetIndex);
        index.refresh(eligible, i -> i == sourceIndex);
        assertTrue(index.hasHigher(at, bucket));
    }

    @Test
    void rejectsOverBudgetCandidatesWithoutChangingTheAcceptedGraph() {
        var accepted = new DagGraph(NODES, EDGES);
        var updated = new ArrayList<>(EDGES);
        updated.add(edge(1000, 38, 0, FEEDBACK));
        var workLimit = assertThrows(DagGraph.CompileLimitExceeded.class, () ->
                DagGraph.compileCandidate(NODES, updated, List.of(), Map.of(), Map.of(), ExecutionProfile.DEFAULT,
                        2000, Long.MAX_VALUE));
        assertTrue(workLimit.getMessage().contains("work"));
        assertThrows(DagGraph.CompileLimitExceeded.class, () ->
                DagGraph.compileCandidate(NODES, updated, List.of(), Map.of(), Map.of(), ExecutionProfile.DEFAULT,
                        Long.MAX_VALUE, 0));
        assertEquals(1000, accepted.edges().size());
        assertNull(accepted.edgeById(updated.getLast().id()));

        var candidate = DagGraph.compileCandidate(NODES, updated, List.of(), Map.of(), Map.of(), ExecutionProfile.DEFAULT,
                2_000_000, Long.MAX_VALUE);
        assertEquals(updated.getLast(), candidate.orderedEdges().getFirst());
        updated.clear();
        assertEquals(1001, candidate.edges().size());
        assertEquals(1000, accepted.edges().size());
    }

    @Test
    void compileDeadlineStopsTraversalAfterStartingAnInputSnapshot() {
        var nanos = new AtomicLong();
        var reads = new AtomicInteger();
        var input = new AbstractList<Integer>() {
            @Override public int size() { return NODES.size(); }
            @Override public Integer get(int index) {
                if (reads.incrementAndGet() == 20) nanos.set(110);
                return NODES.get(index);
            }
        };
        var budget = new CompileBudget(Long.MAX_VALUE, 100, nanos::get);
        assertThrows(DagGraph.CompileLimitExceeded.class, () -> DagGraphCompiler.compile(
                input, EDGES, List.of(), Map.of(), Map.of(), ExecutionProfile.DEFAULT, budget));
        assertTrue(reads.get() >= 20 && reads.get() < input.size());
    }

    private static List<DagGraph.Edge> forwardEdges() {
        var edges = new ArrayList<DagGraph.Edge>();
        for (int to = 1; to < 500; to++) {
            if (to % 39 == 0) continue;
            edges.add(edge(edges.size(), to - 1, to, to % 2 == 0 ? OVERFLOW : NORMAL));
            int previousRow = (to / 39 + 11) % 12;
            edges.add(edge(edges.size(), previousRow * 39 + to % 39 - 1, to, NORMAL));
        }
        for (int to = 1; to <= 26; to++) edges.add(edge(edges.size(), 39 + to - 1, to, NORMAL));
        return List.copyOf(edges);
    }

    private static int node(int index) { return Integer.MAX_VALUE - 104_729 * index; }

    private static int edgeId(int index) { return Integer.MAX_VALUE - 65_537 * index; }

    private static DagGraph.Edge edge(int id, int from, int to, EdgeRole role) {
        return new DagGraph.Edge(edgeId(id), node(from), node(to), List.of(), true, DagGraph.NO_RELAY,
                ITEM, DagGraph.DEFAULT_FACE, DagGraph.DEFAULT_FACE, role, 0, ThresholdRule.NONE);
    }

    private static DagGraph.Edge chemical(int id, int from, int to, EdgeRole role, EdgeFilter filter) {
        return new DagGraph.Edge(edgeId(id), from, to, List.of(), filter.isEmpty(), DagGraph.NO_RELAY,
                CHEMICAL, 2, 2, role, 0, ThresholdRule.NONE, filter);
    }

    private static EdgeFilter filter(String selector) {
        return EdgeFilter.create(CHEMICAL, new EdgeFilter.Selection(EdgeFilter.Mode.ALLOWLIST,
                EdgeFilter.ComponentMode.IGNORE_COMPONENTS, List.of(selector)), DataComponentPatch.EMPTY, null);
    }

    private static ExecutionProfile profile(int nodes, int edges, int depth) {
        return new ExecutionProfile(nodes, edges, depth, Set.of(ITEM), true, true, 8, 256, 0, 0, 20, 64, 128);
    }
}
