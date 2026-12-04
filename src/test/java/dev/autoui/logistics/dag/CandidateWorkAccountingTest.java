package dev.autoui.logistics.dag;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CandidateWorkAccountingTest {
    @Test
    void recordsPreparationAndActualCompilerWorkForProductionSizedGraph() {
        var small = CompileBudget.candidate();
        var large = CompileBudget.candidate();
        candidate(6, 2, small);
        var graph = candidate(500, 39, large);
        assertEquals(500, graph.nodes().size());
        assertEquals(1_000, graph.edges().size());
        assertEquals(39, graph.layers().size());
        assertTrue(large.used() > 20 * small.used(), "measured work must scale with graph size");
    }

    @Test
    void preparationConsumesTheSameGuardAsCompilation() {
        var budget = new CompileBudget(10, Long.MAX_VALUE, () -> 0);
        budget.reserve(10);
        assertThrows(DagGraph.CompileLimitExceeded.class, () -> DagGraph.compileCandidate(List.of(1), List.of(),
                List.of(), Map.of(), Map.of(), ExecutionProfile.DEFAULT, budget));
        assertEquals(10, budget.used(), "a refused reservation is not performed work");
    }

    private static DagGraph candidate(int count, int depth, CompileBudget budget) {
        var nodes = IntStream.range(0, count).boxed().toList();
        var edges = new ArrayList<DagGraph.Edge>();
        int limit = count == 500 ? 1_000 : count - 1;
        for (int offset = 1; edges.size() < limit; offset++) {
            for (int node = 0; node < count && edges.size() < limit; node++) {
                if (node % depth + offset >= depth || node + offset >= count) continue;
                edges.add(new DagGraph.Edge(edges.size(), node, node + offset, List.of(), true, -1));
            }
            if (count != 500 && offset == 1) break;
        }
        budget.reserve(nodes.size() + edges.size());
        return DagGraph.compileCandidate(nodes, edges, List.of(), Map.of(), Map.of(), ExecutionProfile.DEFAULT, budget);
    }
}
