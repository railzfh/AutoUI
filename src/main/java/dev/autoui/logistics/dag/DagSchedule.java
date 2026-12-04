package dev.autoui.logistics.dag;

import dev.autoui.logistics.dag.DagGraph.Edge;

import java.util.BitSet;
import java.util.List;
import java.util.function.IntPredicate;

import static dev.autoui.logistics.dag.DagGraph.MAX_PRIORITY;
import static dev.autoui.logistics.dag.DagGraph.SCHEDULE_BUCKETS;

/** Policy-ordered execution, with linear-size source and destination contention indexes. */
record DagSchedule(List<Edge> ordered, int[] scheduleIndices, int[] buckets,
                   int[] sourceRows, int[] targetRows, DagAdjacency sources, DagAdjacency targets) {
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
        var sources = DagAdjacency.group(rows, sourceRows, null, budget);
        var targets = DagAdjacency.group(rows, targetRows, null, budget);
        budget.checkpoint();
        return new DagSchedule(DagGraphCompiler.arrayView(schedule), scheduleIndices, buckets, sourceRows, targetRows,
                sources, targets);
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

    /** Merge the two endpoint ranges in schedule order, testing a parallel edge only once. */
    boolean hasHigherCompetitor(int index, BitSet eligible, IntPredicate allowed) {
        int before = buckets[bucket(ordered.get(index))];
        int first = eligible.nextSetBit(0);
        if (first < 0 || first >= before) return false;
        int source = sourceRows[index], target = targetRows[index];
        int from = sources.start(source), fromEnd = sources.end(source);
        int to = targets.start(target), toEnd = targets.end(target);
        while (from < fromEnd || to < toEnd) {
            int fromIndex = from < fromEnd ? sources.at(from) : Integer.MAX_VALUE;
            int toIndex = to < toEnd ? targets.at(to) : Integer.MAX_VALUE;
            int candidate = Math.min(fromIndex, toIndex);
            if (candidate >= before) break;
            if (fromIndex == candidate) from++;
            if (toIndex == candidate) to++;
            if (candidate >= first && eligible.get(candidate) && (allowed == null || allowed.test(candidate))) return true;
        }
        return false;
    }
}
