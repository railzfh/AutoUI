package dev.autoui.logistics.dag;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Read-only grouped projection; it does not replace the legacy transfer or storage model. */
public final class DagLegacyAdapter {
    public static final int SOURCE_NODE = 0;
    public static final int MACHINE_NODE = 1;
    public static final int TARGET_NODE = 2;

    public enum Route { DISCONNECTED, DIRECT, VIA_MACHINE }

    private DagLegacyAdapter() {}

    public static DagGraph project(boolean source, boolean machine, boolean target, Route route) {
        Objects.requireNonNull(route, "route");
        var nodes = new ArrayList<Integer>(3);
        if (source) nodes.add(SOURCE_NODE);
        if (machine) nodes.add(MACHINE_NODE);
        if (target) nodes.add(TARGET_NODE);

        var edges = new ArrayList<DagGraph.Edge>(2);
        if (route == Route.DIRECT && source && target) {
            edges.add(link(0, SOURCE_NODE, TARGET_NODE));
        } else if (route == Route.VIA_MACHINE && machine) {
            if (source) edges.add(link(1, SOURCE_NODE, MACHINE_NODE));
            if (target) edges.add(link(2, MACHINE_NODE, TARGET_NODE));
        }
        return new DagGraph(nodes, edges);
    }

    /**
     * Keeps the caller's full legacy snapshot, including fields outside the graph model.
     * The caller owns snapshot immutability and decides how to persist it and handle run intent.
     */
    public static <T> Projection<T> project(boolean source, boolean machine, boolean target, Route route, T payload) {
        return new Projection<>(project(source, machine, target, route), Objects.requireNonNull(payload, "payload"));
    }

    public static final class Projection<T> {
        private final DagGraph graph;
        private final T payload;

        private Projection(DagGraph graph, T payload) {
            this.graph = graph;
            this.payload = payload;
        }

        public DagGraph graph() {
            return graph;
        }

        /** Restores the original snapshot only when no logical graph information would be lost. */
        public Optional<T> restore(DagGraph candidate) {
            if (candidate == null || candidate.nodes().size() != graph.nodes().size()
                    || candidate.edges().size() != graph.edges().size()
                    || !graph.nodes().containsAll(candidate.nodes())
                    || !graph.edges().containsAll(candidate.edges())) {
                return Optional.empty();
            }
            return Optional.of(payload);
        }
    }

    private static DagGraph.Edge link(int id, int from, int to) {
        return new DagGraph.Edge(id, from, to, List.of(), true, DagGraph.NO_RELAY);
    }
}
