package dev.autoui.logistics.dag;

import dev.autoui.logistics.dag.DagGraph.Edge;

import java.util.List;

import static dev.autoui.logistics.dag.DagGraph.MAX_PRIORITY;
import static dev.autoui.logistics.dag.DagGraph.SCHEDULE_BUCKETS;

/** Policy-ordered execution, with linear-size source and destination contention indexes. */
record DagSchedule(List<Edge> ordered, int[] scheduleIndices, int[] buckets,
                   int[] sourceRows, int[] targetRows, int rowCount) {
    private static final int MEDIA_COUNT = MediaType.values().length;

    static DagSchedule compile(int nodes, List<Edge> edges, int[] from, int[] to, DagAdjacency outgoing,
                               int[] orderedNodes, CompileBudget budget) {
        budget.checkpoint();
        var buckets = budget.ints(SCHEDULE_BUCKETS + 1);
        for (var edge : edges) {
            budget.work(1);
            buckets[bucket(edge) + 1]++;
        }
        for (int i = 1; i < buckets.length; i++) buckets[i] += buckets[i - 1];
        var cursor = buckets.clone();
        budget.reserve(edges.size());
        var schedule = new Edge[edges.size()];
        var scheduleIndices = budget.ints(edges.size());
        var sourceRows = budget.ints(edges.size());
        var targetRows = budget.ints(edges.size());
        for (int node : orderedNodes) {
            budget.work(1);
            for (int at = outgoing.start(node); at < outgoing.end(node); at++) {
                budget.work(1);
                int edgeIndex = outgoing.at(at);
                var edge = edges.get(edgeIndex);
                int index = cursor[bucket(edge)]++;
                schedule[index] = edge;
                scheduleIndices[edgeIndex] = index;
                int media = edge.type().ordinal();
                sourceRows[index] = row(from[edgeIndex], media);
                targetRows[index] = row(to[edgeIndex], media);
            }
        }
        int rows = edges.isEmpty() ? 0 : Math.multiplyExact(nodes, MEDIA_COUNT);
        budget.checkpoint();
        return new DagSchedule(DagGraphCompiler.arrayView(schedule), scheduleIndices, buckets, sourceRows, targetRows, rows);
    }

    private static int row(int nodeIndex, int media) { return nodeIndex * MEDIA_COUNT + media; }

    static int bucket(Edge edge) {
        int role = switch (edge.role()) {
            case FEEDBACK -> 0;
            case NORMAL -> 1;
            case OVERFLOW -> 2;
        };
        return role * (MAX_PRIORITY + 1) + MAX_PRIORITY - edge.priority();
    }

    DagContention newContention() { return new DagContention(ordered, sourceRows, targetRows, rowCount); }
}
