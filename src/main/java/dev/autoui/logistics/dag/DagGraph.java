package dev.autoui.logistics.dag;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntPredicate;
import java.util.regex.Pattern;

/** Immutable logical transfer graph. World bindings and run state are owned by the caller. */
public final class DagGraph {
    public static final int MAX_NODES = 32;
    public static final int MAX_EDGES = 48;
    public static final int MAX_DEPTH = 8;
    public static final int FACE_COUNT = 6;
    public static final int MAX_PORTS_PER_NODE = 18;
    public static final int MAX_ALLOW = 16;
    public static final int MAX_ITEM_ID_LENGTH = 128;
    public static final int MAX_FLUID_RULE_LENGTH = MAX_ITEM_ID_LENGTH + 1 + 64;
    public static final int NO_RELAY = -1;
    public static final int DEFAULT_FACE = -1;

    private static final int ROUTES_PER_NODE = MAX_PORTS_PER_NODE + 1;
    private static final Pattern ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9/._-]+");
    private static final Pattern COMPONENT_HASH = Pattern.compile("[a-f0-9]{64}");

    private final List<Integer> nodes;
    private final List<Edge> edges;
    private final List<Port> ports;
    private final Topology topology;
    private final List<Edge> orderedEdges;
    private final Routing[] routes = new Routing[MAX_NODES * ROUTES_PER_NODE];

    public DagGraph(List<Integer> nodes, List<Edge> edges) {
        this(nodes, edges, List.of());
    }

    public DagGraph(List<Integer> nodes, List<Edge> edges, List<Port> ports) {
        this(nodes, edges, ports, ExecutionProfile.DEFAULT);
    }

    public DagGraph(List<Integer> nodes, List<Edge> edges, List<Port> ports, ExecutionProfile profile) {
        this.nodes = boundedCopy(nodes, MAX_NODES, "Node");
        this.edges = boundedCopy(edges, MAX_EDGES, "Edge");
        this.ports = boundedCopy(ports, this.nodes.size() * MAX_PORTS_PER_NODE, "Port");

        var structure = inspect(this.nodes, this.edges, this.ports, profile);
        topology = structure.topology();
        var schedule = new ArrayList<Edge>(this.edges.size());
        for (int from : order()) {
            for (long ids = structure.outgoing()[from]; ids != 0; ids &= ids - 1) {
                var edge = structure.byId()[Long.numberOfTrailingZeros(ids)];
                schedule.add(edge);
                if (edge.type() == MediaType.ENERGY) continue; // FE has no material to classify.
                int index = routeIndex(from, edge.type(), edge.fromFace());
                if (routes[index] == null) routes[index] = new Routing();
                routes[index].add(edge);
            }
        }
        orderedEdges = List.copyOf(schedule);
    }

    /** Validate an immutable wire view without compiling execution schedules and component lookup tables. */
    public static void validateTopology(List<Integer> nodes, List<Edge> edges, List<Port> ports, ExecutionProfile profile) {
        inspect(nodes, edges, ports, profile);
    }

    private record Structure(Topology topology, Edge[] byId, long[] outgoing) {}

    private static Structure inspect(List<Integer> nodes, List<Edge> edges, List<Port> ports, ExecutionProfile profile) {
        if (nodes.size() > MAX_NODES || edges.size() > MAX_EDGES || ports.size() > nodes.size() * MAX_PORTS_PER_NODE) {
            throw new IllegalArgumentException("Graph exceeds size limits");
        }
        int nodeIds = 0;
        for (int id : nodes) {
            if (!nodeIndex(id)) throw new IllegalArgumentException("Invalid node ID: " + id);
            if (hasNode(nodeIds, id)) throw new IllegalArgumentException("Duplicate node ID: " + id);
            nodeIds |= 1 << id;
        }
        int[] declaredPorts = new int[MAX_NODES];
        for (var port : ports) {
            if (!hasNode(nodeIds, port.node())) throw new IllegalArgumentException("Missing port node " + port.node());
            int bit = portBit(port.type(), port.face());
            if ((declaredPorts[port.node()] & bit) != 0) throw new IllegalArgumentException("Duplicate port " + port);
            declaredPorts[port.node()] |= bit;
        }

        var byId = new Edge[MAX_EDGES];
        var outgoingEdges = new long[MAX_NODES];
        var successors = new int[MAX_NODES];
        var incoming = new int[MAX_NODES];
        var connections = new HashSet<Integer>();
        int implicitItemSources = 0, explicitItemSources = 0;
        for (var edge : edges) {
            int id = edge.id(), from = edge.from(), to = edge.to();
            if (id < 0 || id >= MAX_EDGES) throw new IllegalArgumentException("Invalid edge ID: " + id);
            if (byId[id] != null) throw new IllegalArgumentException("Duplicate edge ID: " + id);
            if (!hasNode(nodeIds, from) || !hasNode(nodeIds, to)) {
                throw new IllegalArgumentException("Missing endpoint for edge " + id);
            }
            if (from == to) throw new IllegalArgumentException("Cycle rejected: self-loop on edge " + id);
            if (edge.type() == MediaType.ITEM) {
                if (edge.fromFace() == DEFAULT_FACE) implicitItemSources |= 1 << from;
                else explicitItemSources |= 1 << from;
                if ((implicitItemSources & explicitItemSources) != 0) {
                    throw new IllegalArgumentException("Ambiguous default item output on node " + from);
                }
            }
            if (edge.relay() != NO_RELAY && !hasNode(nodeIds, edge.relay())) {
                throw new IllegalArgumentException("Missing relay node for edge " + id);
            }
            if (edge.fromFace() != DEFAULT_FACE && ((declaredPorts[from] & portBit(edge.type(), edge.fromFace())) == 0
                    || (declaredPorts[to] & portBit(edge.type(), edge.toFace())) == 0)) {
                throw new IllegalArgumentException("Undeclared port on edge " + id);
            }
            int source = routeIndex(from, edge.type(), edge.fromFace());
            int target = to * (FACE_COUNT + 1) + edge.toFace() + 1;
            if (!connections.add(source * MAX_NODES * (FACE_COUNT + 1) + target)) {
                throw new IllegalArgumentException("Duplicate connection on edge " + id);
            }
            byId[id] = edge;
            outgoingEdges[from] |= 1L << id;
            // Parallel edges are separate transfers, but form one dependency for Kahn's algorithm.
            int bit = 1 << to;
            if ((successors[from] & bit) == 0) {
                successors[from] |= bit;
                incoming[to]++;
            }
        }
        var topology = compileTopology(nodes, nodeIds, successors, incoming);
        validate(profile, nodes, edges, ports, topology.layers().size());
        return new Structure(topology, byId, outgoingEdges);
    }

    public record Port(int node, MediaType type, int face) {
        public Port {
            if (!nodeIndex(node) || type == null || !explicitFace(face)) {
                throw new IllegalArgumentException("Invalid graph port");
            }
        }
    }

    public record Edge(int id, int from, int to, List<String> allow, boolean enabled, int relay,
                       MediaType type, int fromFace, int toFace) {
        public Edge(int id, int from, int to, List<String> allow, boolean enabled, int relay) {
            this(id, from, to, allow, enabled, relay, MediaType.ITEM, DEFAULT_FACE, DEFAULT_FACE);
        }

        public Edge {
            if (type == null || !(explicitFace(fromFace) && explicitFace(toFace)
                    || type == MediaType.ITEM && fromFace == DEFAULT_FACE && toFace == DEFAULT_FACE)) {
                throw new IllegalArgumentException("Invalid edge ports");
            }
            allow = boundedCopy(allow, type == MediaType.ENERGY ? 0 : MAX_ALLOW, "Allowlist");
            for (var filter : allow) validateFilter(type, filter);
        }

        /** Checks only the winning edge; the caller owns relay availability and signal state. */
        public boolean isOpen(boolean lineRunning, IntPredicate relayOpen) {
            return lineRunning && enabled && (relay == NO_RELAY || relayOpen != null && relayOpen.test(relay));
        }
    }

    public List<Integer> nodes() { return nodes; }
    public List<Edge> edges() { return edges; }
    public List<Port> ports() { return ports; }

    /** Topological order, choosing the smallest ID whenever more than one node is ready. */
    public List<Integer> order() { return topology.order(); }

    /** Node IDs grouped by longest-path depth, with roots first and each layer sorted by ID. */
    public List<List<Integer>> layers() { return topology.layers(); }

    /** Longest path measured in nodes, or zero for an empty graph. */
    public int depth() { return layers().size(); }

    /** Transfer order by topological source, then by stable edge ID. */
    public List<Edge> orderedEdges() { return orderedEdges; }

    /** Validates a host's additional restrictions without rebuilding the graph. */
    public void validate(ExecutionProfile profile) {
        validate(profile, nodes, edges, ports, depth());
    }

    private static void validate(ExecutionProfile profile, List<Integer> nodes, List<Edge> edges, List<Port> ports, int depth) {
        if (profile == null) throw new IllegalArgumentException("Missing execution profile");
        if (nodes.size() > profile.maxNodes()) throw new IllegalArgumentException("Node count exceeds limit " + profile.maxNodes());
        if (edges.size() > profile.maxEdges()) throw new IllegalArgumentException("Edge count exceeds limit " + profile.maxEdges());
        if (depth > profile.maxDepth()) throw new IllegalArgumentException("Graph depth exceeds limit " + profile.maxDepth());
        var allowed = profile.allowedMedia();
        for (var port : ports) {
            if (!allowed.contains(port.type())) throw new IllegalArgumentException("Port media not allowed: " + port.type());
        }
        for (var edge : edges) {
            if (!allowed.contains(edge.type())) throw new IllegalArgumentException("Edge media not allowed: " + edge.type());
        }
    }

    public int route(int from, String item) {
        return route(from, MediaType.ITEM, DEFAULT_FACE, item, null);
    }

    /**
     * Selects the lowest matching rule's edge ID, then the lowest fallback ID, or {@code -1}.
     * Edge pause, relay and destination state never change the selected route.
     */
    public int route(int from, MediaType type, int face, String id, String componentHash) {
        if (!nodeIndex(from) || type == null || !(explicitFace(face) || type == MediaType.ITEM && face == DEFAULT_FACE)) {
            return -1;
        }
        var routing = routes[routeIndex(from, type, face)];
        if (routing == null) return -1;
        if (id == null || id.isBlank()) return -1;
        return routing.select(id, type == MediaType.FLUID ? componentHash : null);
    }

    public static boolean explicitFace(int face) { return face >= 0 && face < FACE_COUNT; }

    public static int maxFilterLength(MediaType type) {
        return switch (type) {
            case ITEM -> MAX_ITEM_ID_LENGTH;
            case FLUID -> MAX_FLUID_RULE_LENGTH;
            case ENERGY -> 0;
        };
    }

    private static void validateFilter(MediaType type, String filter) {
        int hash = filter.indexOf('#');
        int idLength = hash == -1 ? filter.length() : hash;
        if (filter.length() > maxFilterLength(type) || idLength > MAX_ITEM_ID_LENGTH
                || !ID.matcher(filter).region(0, idLength).matches()
                || hash != -1 && (type != MediaType.FLUID
                || !COMPONENT_HASH.matcher(filter).region(hash + 1, filter.length()).matches())) {
            throw new IllegalArgumentException("Invalid " + type + " filter");
        }
    }

    private record Topology(List<Integer> order, List<List<Integer>> layers) {}

    private static Topology compileTopology(List<Integer> nodes, int nodeIds, int[] successors, int[] incoming) {
        int[] levels = new int[MAX_NODES];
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
        var layers = new ArrayList<List<Integer>>(depth);
        for (int i = 0; i < depth; i++) layers.add(new ArrayList<>());
        for (int ids = nodeIds; ids != 0; ids &= ids - 1) {
            int id = Integer.numberOfTrailingZeros(ids);
            layers.get(levels[id] - 1).add(id);
        }
        return new Topology(List.copyOf(order), layers.stream().map(List::copyOf).toList());
    }

    /** Built in ascending edge-ID order. Lookups reuse the caller's ID and component hash as keys. */
    private static final class Routing {
        private final Map<String, Integer> byId = new HashMap<>();
        private final Map<String, Map<String, Integer>> byComponent = new HashMap<>();
        private int fallback = -1;

        private void add(Edge edge) {
            if (edge.allow().isEmpty() && fallback == -1) fallback = edge.id();
            for (var filter : edge.allow()) {
                int hash = filter.indexOf('#');
                if (hash == -1) byId.putIfAbsent(filter, edge.id());
                else byComponent.computeIfAbsent(filter.substring(0, hash), ignored -> new HashMap<>())
                        .putIfAbsent(filter.substring(hash + 1), edge.id());
            }
        }

        private int select(String id, String componentHash) {
            var generic = byId.get(id);
            if (componentHash != null) {
                var components = byComponent.get(id);
                var exact = components == null ? null : components.get(componentHash);
                if (exact != null && (generic == null || exact < generic)) return exact;
            }
            return generic == null ? fallback : generic;
        }
    }

    private static int routeIndex(int node, MediaType type, int face) {
        return node * ROUTES_PER_NODE + (face == DEFAULT_FACE ? MAX_PORTS_PER_NODE : type.ordinal() * FACE_COUNT + face);
    }

    private static int portBit(MediaType type, int face) { return 1 << (type.ordinal() * FACE_COUNT + face); }
    private static boolean nodeIndex(int id) { return id >= 0 && id < MAX_NODES; }
    private static boolean hasNode(int ids, int id) { return nodeIndex(id) && (ids & (1 << id)) != 0; }

    private static <T> List<T> boundedCopy(List<T> values, int maximum, String name) {
        if (values == null) throw new IllegalArgumentException("Missing " + name + " list");
        if (values.size() > maximum) throw new IllegalArgumentException(name + " count exceeds limit " + maximum);
        try {
            return List.copyOf(values);
        } catch (NullPointerException error) {
            throw new IllegalArgumentException(name + " list contains null", error);
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof DagGraph graph && nodes.equals(graph.nodes) && edges.equals(graph.edges) && ports.equals(graph.ports);
    }

    @Override public int hashCode() { return Objects.hash(nodes, edges, ports); }

    @Override public String toString() { return "DagGraph[nodes=" + nodes + ", edges=" + edges + ", ports=" + ports + "]"; }
}
