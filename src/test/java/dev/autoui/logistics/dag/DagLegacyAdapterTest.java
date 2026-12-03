package dev.autoui.logistics.dag;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static dev.autoui.logistics.dag.DagLegacyAdapter.Route.*;
import static org.junit.jupiter.api.Assertions.*;

class DagLegacyAdapterTest {
    @Test
    void groupedMachineProjectionRoundTripsTheEntireOpaqueLegacySnapshot() {
        var legacy = new LegacySnapshot(members("source", "up"), members("machine", "north/south"),
                members("target", "west"), "ROUND_ROBIN:7", "BLACKLIST:#c:ores", "stock:21",
                List.of("feed:iron_ore:3", "output:iron_ingot:1"), Map.of("FE", 190, "fluid", 750));

        var projection = DagLegacyAdapter.project(true, true, true, VIA_MACHINE, legacy);
        assertEquals(List.of(0, 1, 2), projection.graph().nodes());
        assertEquals(List.of(edge(1, 0, 1), edge(2, 1, 2)), projection.graph().edges());

        var decoded = DagGraphCodec.decode(DagGraphCodec.encode(projection.graph()));
        assertSame(legacy, projection.restore(decoded).orElseThrow());
    }

    @Test
    void keepsDirectAndDisconnectedRoutesDistinctEvenWithTheSameGroups() {
        var direct = DagLegacyAdapter.project(true, true, true, DIRECT);
        var disconnected = DagLegacyAdapter.project(true, true, true, DISCONNECTED);

        assertEquals(List.of(0, 1, 2), direct.nodes());
        assertEquals(List.of(edge(0, 0, 2)), direct.edges());
        assertEquals(direct.nodes(), disconnected.nodes());
        assertEquals(List.of(), disconnected.edges());
    }

    @Test
    void projectsOnlyPresentGroupsAndDoesNotInventABypassAroundAnUnboundMachine() {
        var noMachine = DagLegacyAdapter.project(true, false, true, VIA_MACHINE);
        assertEquals(List.of(0, 2), noMachine.nodes());
        assertEquals(List.of(), noMachine.edges());

        var noSource = DagLegacyAdapter.project(false, true, true, VIA_MACHINE);
        assertEquals(List.of(1, 2), noSource.nodes());
        assertEquals(List.of(edge(2, 1, 2)), noSource.edges());

        var empty = DagLegacyAdapter.project(false, false, false, DIRECT);
        assertEquals(List.of(), empty.nodes());
    }

    @Test
    void restoresWhenOnlyStorageOrderChangesButNotWhenLogicalIdsOrSettingsChange() {
        var legacy = new Object();
        var projection = DagLegacyAdapter.project(true, true, true, VIA_MACHINE, legacy);
        var graph = projection.graph();
        var permuted = new DagGraph(graph.nodes().reversed(), graph.edges().reversed());
        assertSame(legacy, projection.restore(permuted).orElseThrow());

        var changedId = new DagGraph(graph.nodes(), List.of(edge(3, 0, 1), edge(2, 1, 2)));
        assertTrue(projection.restore(changedId).isEmpty());

        var paused = new DagGraph(graph.nodes(), List.of(
                new DagGraph.Edge(1, 0, 1, List.of(), false, -1), edge(2, 1, 2)));
        assertTrue(projection.restore(paused).isEmpty());

        var filtered = new DagGraph(graph.nodes(), List.of(
                new DagGraph.Edge(1, 0, 1, List.of("minecraft:stone"), true, -1), edge(2, 1, 2)));
        assertTrue(projection.restore(filtered).isEmpty());
    }

    @Test
    void refusesToTruncateAnExplicitBranchOrRelayToFitTheOldFormat() {
        var projection = DagLegacyAdapter.project(true, true, true, VIA_MACHINE, new Object());
        var nodes = projection.graph().nodes();
        var branched = new DagGraph(nodes, List.of(edge(0, 0, 2), edge(1, 0, 1), edge(2, 1, 2)));
        assertTrue(projection.restore(branched).isEmpty());

        var gated = new DagGraph(List.of(0, 1, 2, 3), List.of(
                new DagGraph.Edge(1, 0, 1, List.of(), true, 3), edge(2, 1, 2)));
        assertTrue(projection.restore(gated).isEmpty());
    }

    private static DagGraph.Edge edge(int id, int from, int to) {
        return new DagGraph.Edge(id, from, to, List.of(), true, -1);
    }

    private static List<String> members(String group, String faces) {
        return IntStream.range(0, 10).mapToObj(i -> group + ":" + i + ":" + faces).toList().reversed();
    }

    private record LegacySnapshot(List<String> sources, List<String> machines, List<String> targets,
                                  String rotation, String filter, String relay, List<String> pending,
                                  Map<String, Integer> media) {}
}
