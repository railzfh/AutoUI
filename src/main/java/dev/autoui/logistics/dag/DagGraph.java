package dev.autoui.logistics.dag;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;

/** Immutable logical transfer graph. World bindings and run state are owned by the caller. */
public record DagGraph(List<Integer> nodes, List<DagGraph.Edge> edges) {
    public static final int MAX_NODES = 16;
    public static final int MAX_EDGES = 24;
    public static final int MAX_DEPTH = 6;
    public static final int MAX_ALLOW = 16;
    public static final int MAX_ITEM_ID_LENGTH = 128;
    public static final int NO_RELAY = -1;

    public DagGraph {
        nodes = boundedCopy(nodes, MAX_NODES, "Node");
        edges = boundedCopy(edges, MAX_EDGES, "Edge");

        int nodeIds = 0;
        for (int id : nodes) {
            if (id < 0 || id >= MAX_NODES) throw new IllegalArgumentException("Invalid node ID: " + id);
            if (hasNode(nodeIds, id)) throw new IllegalArgumentException("Duplicate node ID: " + id);
            nodeIds |= 1 << id;
        }
        int edgeIds = 0;
        for (var edge : edges) {
            int id = edge.id();
            if (id < 0 || id >= MAX_EDGES) throw new IllegalArgumentException("Invalid edge ID: " + id);
            int bit = 1 << id;
            if ((edgeIds & bit) != 0) throw new IllegalArgumentException("Duplicate edge ID: " + id);
            edgeIds |= bit;
            if (!hasNode(nodeIds, edge.from()) || !hasNode(nodeIds, edge.to())) {
                throw new IllegalArgumentException("Missing endpoint for edge " + id);
            }
            if (edge.from() == edge.to()) throw new IllegalArgumentException("Cycle rejected: self-loop on edge " + id);
            if (edge.relay() != NO_RELAY && !hasNode(nodeIds, edge.relay())) {
                throw new IllegalArgumentException("Missing relay node for edge " + id);
            }
        }
        if (topology(nodes, edges).depth() > MAX_DEPTH) {
            throw new IllegalArgumentException("Graph depth exceeds limit " + MAX_DEPTH);
        }
    }

    public record Edge(int id, int from, int to, List<String> allow, boolean enabled, int relay) {
        public Edge {
            allow = boundedCopy(allow, MAX_ALLOW, "Allowlist");
            for (var item : allow) {
                if (item.length() > MAX_ITEM_ID_LENGTH) {
                    throw new IllegalArgumentException("Item ID length exceeds limit " + MAX_ITEM_ID_LENGTH);
                }
                if (item.isBlank()) throw new IllegalArgumentException("Blank item ID");
            }
        }

        /**
         * Checks only this edge, after routing has chosen it. A relay is open only when the caller
         * confirms it is present, loaded, permitted and satisfies its signal condition.
         */
        public boolean isOpen(boolean lineRunning, IntPredicate relayOpen) {
            return lineRunning && enabled && (relay == NO_RELAY || relayOpen != null && relayOpen.test(relay));
        }
    }

    /** Topological order, choosing the smallest ID whenever more than one node is ready. */
    public List<Integer> order() {
        return topology(nodes, edges).order();
    }

    /** Node IDs grouped by longest-path depth, with roots first and each layer sorted by ID. */
    public List<List<Integer>> layers() {
        var topology = topology(nodes, edges);
        var layers = new ArrayList<List<Integer>>(topology.depth());
        for (int i = 0; i < topology.depth(); i++) layers.add(new ArrayList<>());
        for (int id = 0; id < MAX_NODES; id++) {
            int level = topology.levels()[id];
            if (level > 0) layers.get(level - 1).add(id);
        }
        return layers.stream().map(List::copyOf).toList();
    }

    /** Longest path measured in nodes, or zero for an empty graph. */
    public int depth() {
        return topology(nodes, edges).depth();
    }

    /**
     * Selects the lowest edge ID matching exactly, then the lowest fallback ID, or {@code -1}.
     * Edge pause, relay and destination state never change the selected route.
     */
    public int route(int from, String item) {
        if (item == null || item.isBlank()) return -1;
        int exact = -1;
        int fallback = -1;
        for (var edge : edges) {
            if (edge.from() != from) continue;
            int id = edge.id();
            if (edge.allow().isEmpty()) {
                if (fallback == -1 || id < fallback) fallback = id;
            } else if ((exact == -1 || id < exact) && edge.allow().contains(item)) {
                exact = id;
            }
        }
        return exact == -1 ? fallback : exact;
    }

    private record Topology(List<Integer> order, int[] levels, int depth) {}

    private static Topology topology(List<Integer> nodes, List<Edge> edges) {
        // Bounded node IDs fit in bit sets for both successors and ready nodes.
        int[] successors = new int[MAX_NODES];
        int[] incoming = new int[MAX_NODES];
        int[] levels = new int[MAX_NODES];
        for (var edge : edges) {
            int to = 1 << edge.to();
            if ((successors[edge.from()] & to) != 0) {
                throw new IllegalArgumentException("Duplicate edge from " + edge.from() + " to " + edge.to());
            }
            successors[edge.from()] |= to;
            incoming[edge.to()]++;
        }
        int ready = 0;
        for (int id : nodes) {
            if (incoming[id] == 0) {
                ready |= 1 << id;
                levels[id] = 1;
            }
        }
        int depth = 0;
        var order = new ArrayList<Integer>(nodes.size());
        while (ready != 0) {
            int from = Integer.numberOfTrailingZeros(ready);
            ready &= ready - 1;
            order.add(from);
            depth = Math.max(depth, levels[from]);
            for (int targets = successors[from]; targets != 0; targets &= targets - 1) {
                int to = Integer.numberOfTrailingZeros(targets);
                levels[to] = Math.max(levels[to], levels[from] + 1);
                if (--incoming[to] == 0) ready |= 1 << to;
            }
        }
        if (order.size() != nodes.size()) throw new IllegalArgumentException("Cycle rejected");
        return new Topology(List.copyOf(order), levels, depth);
    }

    private static boolean hasNode(int ids, int id) {
        return id >= 0 && id < MAX_NODES && (ids & (1 << id)) != 0;
    }

    private static <T> List<T> boundedCopy(List<T> values, int maximum, String name) {
        if (values == null) throw new IllegalArgumentException("Missing " + name + " list");
        if (values.size() > maximum) throw new IllegalArgumentException(name + " count exceeds limit " + maximum);
        try {
            return List.copyOf(values);
        } catch (NullPointerException error) {
            throw new IllegalArgumentException(name + " list contains null", error);
        }
    }
}
