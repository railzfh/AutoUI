package dev.autoui.logistics.dag;

import dev.autoui.logistics.chemical.ChemicalStack;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.fluids.FluidStack;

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
    // Fixed v26/v10 limits. The node and edge counts are also exclusive stable ID bounds.
    public static final int MAX_NODES = 32;
    public static final int MAX_EDGES = 48;
    public static final int MAX_DEPTH = 8;
    public static final int FACE_COUNT = 6;
    public static final int MAX_PORTS_PER_NODE = 4 * FACE_COUNT; // One declaration per face for each of the four media.
    public static final int MAX_ALLOW = 16;
    public static final int MAX_ITEM_ID_LENGTH = 128;
    public static final int MAX_FLUID_RULE_LENGTH = MAX_ITEM_ID_LENGTH + 1 + 64;
    public static final int NO_RELAY = -1;
    public static final int DEFAULT_FACE = -1;
    public static final int MAX_PRIORITY = 3;
    public static final int SCHEDULE_BUCKETS = 3 * (MAX_PRIORITY + 1);

    private static final int ROUTES_PER_NODE = MAX_PORTS_PER_NODE + 1;
    private static final Pattern ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9/._-]+");
    private static final Pattern COMPONENT_HASH = Pattern.compile("[a-f0-9]{64}");

    private final List<Integer> nodes;
    private final List<Edge> edges;
    private final List<Port> ports;
    private final Map<Integer, NodePolicy> policies;
    private final Map<Integer, CanvasPosition> layout;
    private final Topology topology;
    private final int nodeIds;
    private final Edge[] edgesById;
    private final List<Edge> orderedEdges;
    private final int[] bucketStarts = new int[SCHEDULE_BUCKETS + 1];
    private final long[] higherCompetitorScheduleMasks;
    private final Routing[] routes = new Routing[MAX_NODES * ROUTES_PER_NODE];

    public DagGraph(List<Integer> nodes, List<Edge> edges) {
        this(nodes, edges, List.of());
    }

    public DagGraph(List<Integer> nodes, List<Edge> edges, List<Port> ports) {
        this(nodes, edges, ports, ExecutionProfile.DEFAULT);
    }

    public DagGraph(List<Integer> nodes, List<Edge> edges, List<Port> ports, ExecutionProfile profile) {
        this(nodes, edges, ports, Map.of(), profile);
    }

    public DagGraph(List<Integer> nodes, List<Edge> edges, List<Port> ports, Map<Integer, NodePolicy> policies,
                    ExecutionProfile profile) {
        this(nodes, edges, ports, policies, Map.of(), profile);
    }

    public DagGraph(List<Integer> nodes, List<Edge> edges, List<Port> ports, Map<Integer, NodePolicy> policies,
                    Map<Integer, CanvasPosition> layout, ExecutionProfile profile) {
        this.nodes = boundedCopy(nodes, MAX_NODES, "Node");
        this.edges = boundedCopy(edges, MAX_EDGES, "Edge");
        this.ports = boundedCopy(ports, portLimit(this.nodes.size()), "Port");

        var structure = inspect(this.nodes, this.edges, this.ports, profile);
        topology = structure.topology();
        nodeIds = structure.nodeIds();
        validatePolicies(nodeIds, policies, profile);
        var overrides = new HashMap<>(policies);
        overrides.values().removeIf(NodePolicy.DEFAULT::equals);
        this.policies = Map.copyOf(overrides);
        if (layout == null || layout.size() > this.nodes.size() || layout.entrySet().stream().anyMatch(entry ->
                entry.getKey() == null || !containsNode(entry.getKey()) || entry.getValue() == null)) {
            throw new IllegalArgumentException("Invalid canvas layout");
        }
        this.layout = Map.copyOf(layout);

        edgesById = new Edge[Long.SIZE - Long.numberOfLeadingZeros(structure.edgeIds())];
        var outgoingIds = new long[MAX_NODES];
        for (var edge : this.edges) {
            edgesById[edge.id()] = edge;
            outgoingIds[edge.from()] |= 1L << edge.id();
            bucketStarts[bucket(edge) + 1]++;
        }
        for (int i = 1; i < bucketStarts.length; i++) bucketStarts[i] += bucketStarts[i - 1];
        var positions = bucketStarts.clone();
        var schedule = new Edge[this.edges.size()];
        for (int from : order()) {
            for (long ids = outgoingIds[from]; ids != 0; ids &= ids - 1) {
                var edge = edgesById[Long.numberOfTrailingZeros(ids)];
                schedule[positions[bucket(edge)]++] = edge;
            }
        }
        orderedEdges = List.of(schedule);
        higherCompetitorScheduleMasks = new long[schedule.length];
        long[] fromNode = new long[MediaType.values().length * MAX_NODES], toNode = new long[fromNode.length];
        for (int i = 0; i < schedule.length; i++) {
            var edge = schedule[i];
            int mediaBase = edge.type().ordinal() * MAX_NODES;
            int from = mediaBase + edge.from(), to = mediaBase + edge.to();
            // Separate source stock from target headroom, but treat all faces of either as shared.
            long higherBuckets = (1L << bucketStarts[bucket(edge)]) - 1;
            higherCompetitorScheduleMasks[i] = (fromNode[from] | toNode[to]) & higherBuckets;
            fromNode[from] |= 1L << i;
            toNode[to] |= 1L << i;
            if (edge.type() == MediaType.ENERGY) continue; // FE has no material to classify.
            int index = routeIndex(edge.from(), edge.type(), edge.fromFace());
            if (routes[index] == null) routes[index] = new Routing();
            routes[index].add(edge, i);
        }
    }

    /** Validate an immutable wire view without compiling execution schedules and component lookup tables. */
    public static void validateTopology(List<Integer> nodes, List<Edge> edges, List<Port> ports, ExecutionProfile profile) {
        inspect(nodes, edges, ports, profile);
    }

    public static void validateTopology(List<Integer> nodes, List<Edge> edges, List<Port> ports,
                                        Map<Integer, NodePolicy> policies, ExecutionProfile profile) {
        var structure = inspect(nodes, edges, ports, profile);
        validatePolicies(structure.nodeIds(), policies, profile);
    }

    private record Structure(Topology topology, int nodeIds, long edgeIds) {}

    private static Structure inspect(List<Integer> nodes, List<Edge> edges, List<Port> ports, ExecutionProfile profile) {
        if (nodes.size() > MAX_NODES || edges.size() > MAX_EDGES || ports.size() > portLimit(nodes.size())) {
            throw new IllegalArgumentException("Graph exceeds size limits");
        }
        int nodeIds = 0;
        for (int id : nodes) {
            if (!validNodeId(id)) throw new IllegalArgumentException("Invalid node ID: " + id);
            int bit = 1 << id;
            if ((nodeIds & bit) != 0) throw new IllegalArgumentException("Duplicate node ID: " + id);
            nodeIds |= bit;
        }
        int[] inputs = new int[MAX_NODES], outputs = new int[MAX_NODES];
        int directedItems = 0;
        for (var port : ports) {
            if (!hasNode(nodeIds, port.node())) throw new IllegalArgumentException("Missing port node " + port.node());
            int bit = portBit(port.type(), port.face());
            int node = port.node();
            if (((inputs[node] | outputs[node]) & bit) != 0) throw new IllegalArgumentException("Duplicate port " + port);
            if (port.allows(false)) inputs[node] |= bit;
            if (port.allows(true)) outputs[node] |= bit;
            if (port.type() == MediaType.ITEM && port.mode() != Port.BOTH) directedItems |= 1 << node;
        }

        long edgeIds = 0;
        var successors = new int[MAX_NODES];
        var incoming = new int[MAX_NODES];
        var connections = new HashSet<Integer>();
        int implicitItemSources = 0, explicitItemSources = 0;
        for (var edge : edges) {
            int id = edge.id(), from = edge.from(), to = edge.to();
            if (id < 0 || id >= MAX_EDGES) throw new IllegalArgumentException("Invalid edge ID: " + id);
            long edgeBit = 1L << id;
            if ((edgeIds & edgeBit) != 0) throw new IllegalArgumentException("Duplicate edge ID: " + id);
            if (!hasNode(nodeIds, from) || !hasNode(nodeIds, to)) {
                throw new IllegalArgumentException("Missing endpoint for edge " + id);
            }
            if (from == to) throw new IllegalArgumentException("Cycle rejected: self-loop on edge " + id);
            if (edge.type() == MediaType.ITEM) {
                if (edge.fromFace() == DEFAULT_FACE) {
                    if ((directedItems & (1 << from | 1 << to)) != 0) {
                        throw new IllegalArgumentException("Directional item ports require explicit edge faces");
                    }
                    implicitItemSources |= 1 << from;
                } else explicitItemSources |= 1 << from;
                if ((implicitItemSources & explicitItemSources) != 0) {
                    throw new IllegalArgumentException("Ambiguous default item output on node " + from);
                }
            }
            if (edge.relay() != NO_RELAY && !hasNode(nodeIds, edge.relay())) {
                throw new IllegalArgumentException("Missing relay node for edge " + id);
            }
            if (edge.fromFace() != DEFAULT_FACE && ((outputs[from] & portBit(edge.type(), edge.fromFace())) == 0
                    || (inputs[to] & portBit(edge.type(), edge.toFace())) == 0)) {
                throw new IllegalArgumentException("Missing port direction on edge " + id);
            }
            int source = routeIndex(from, edge.type(), edge.fromFace());
            int target = to * (FACE_COUNT + 1) + edge.toFace() + 1;
            if (!connections.add(source * MAX_NODES * (FACE_COUNT + 1) + target)) {
                throw new IllegalArgumentException("Duplicate connection on edge " + id);
            }
            edgeIds |= edgeBit;
            if (edge.role() == EdgeRole.FEEDBACK) continue;
            // Parallel edges are separate transfers, but form one dependency for Kahn's algorithm.
            int bit = 1 << to;
            if ((successors[from] & bit) == 0) {
                successors[from] |= bit;
                incoming[to]++;
            }
        }
        var topology = compileTopology(nodes, nodeIds, successors, incoming);
        validate(profile, nodes, edges, ports, topology.layers().size());
        return new Structure(topology, nodeIds, edgeIds);
    }

    public record Port(int node, MediaType type, int face, int mode) {
        public static final int INPUT = 1, OUTPUT = 2, BOTH = INPUT | OUTPUT;

        public Port(int node, MediaType type, int face) { this(node, type, face, BOTH); }

        public Port {
            if (!validNodeId(node) || type == null || !explicitFace(face) || mode < INPUT || mode > BOTH) {
                throw new IllegalArgumentException("Invalid graph port");
            }
        }

        public boolean allows(boolean output) { return (mode & (output ? OUTPUT : INPUT)) != 0; }
    }

    public record Edge(int id, int from, int to, List<String> allow, boolean enabled, int relay,
                       MediaType type, int fromFace, int toFace, EdgeRole role, int priority, ThresholdRule threshold,
                       EdgeFilter filter) {
        public Edge(int id, int from, int to, List<String> allow, boolean enabled, int relay,
                    MediaType type, int fromFace, int toFace, EdgeRole role, int priority, ThresholdRule threshold) {
            this(id, from, to, allow, enabled, relay, type, fromFace, toFace, role, priority, threshold, EdgeFilter.NONE);
        }
        public Edge(int id, int from, int to, List<String> allow, boolean enabled, int relay,
                    MediaType type, int fromFace, int toFace) {
            this(id, from, to, allow, enabled, relay, type, fromFace, toFace, EdgeRole.NORMAL, 0, ThresholdRule.NONE);
        }

        public Edge(int id, int from, int to, List<String> allow, boolean enabled, int relay) {
            this(id, from, to, allow, enabled, relay, MediaType.ITEM, DEFAULT_FACE, DEFAULT_FACE);
        }

        public Edge {
            if (role == null || threshold == null || priority < 0 || priority > MAX_PRIORITY) {
                throw new IllegalArgumentException("Invalid edge policy");
            }
            if (type == null || !(explicitFace(fromFace) && explicitFace(toFace)
                    || type == MediaType.ITEM && fromFace == DEFAULT_FACE && toFace == DEFAULT_FACE)) {
                throw new IllegalArgumentException("Invalid edge ports");
            }
            allow = boundedCopy(allow, type == MediaType.ENERGY ? 0 : MAX_ALLOW, "Allowlist");
            for (var legacy : allow) validateFilter(type, legacy);
            if (filter == null || !filter.supports(type) || !filter.isEmpty() && !allow.isEmpty()) {
                throw new IllegalArgumentException("Invalid advanced filter for edge");
            }
        }

        /** Checks only the winning edge; the caller owns relay availability and signal state. */
        public boolean isOpen(boolean lineRunning, IntPredicate relayOpen) {
            return lineRunning && enabled && (relay == NO_RELAY || relayOpen != null && relayOpen.test(relay));
        }
    }

    public List<Integer> nodes() { return nodes; }
    public List<Edge> edges() { return edges; }
    public List<Port> ports() { return ports; }
    public Map<Integer, NodePolicy> policies() { return policies; }
    public NodePolicy policy(int node) { return policies.getOrDefault(node, NodePolicy.DEFAULT); }
    public Map<Integer, CanvasPosition> layout() { return layout; }
    public CanvasPosition position(int node) { return layout.get(node); }

    public boolean containsNode(int id) { return hasNode(nodeIds, id); }

    /** Stable ID lookup. A hole in the graph, including an out-of-range ID, has no edge. */
    public Edge edgeById(int id) { return id >= 0 && id < edgesById.length ? edgesById[id] : null; }

    /** Exclusive bound for arrays keyed by this graph's edge IDs; holes do not reduce it. */
    public int edgeIdSlots() { return edgesById.length; }

    /** Topological order, choosing the smallest ID whenever more than one node is ready. */
    public List<Integer> order() { return topology.order(); }

    /** Node IDs grouped by longest-path depth, with roots first and each layer sorted by ID. */
    public List<List<Integer>> layers() { return topology.layers(); }

    /** Longest path measured in nodes, or zero for an empty graph. */
    public int depth() { return layers().size(); }

    /** Role and priority, then topological source and stable edge ID within each bucket. */
    public List<Edge> orderedEdges() { return orderedEdges; }

    /** The first schedule index in the given bucket, or the size for the end sentinel. */
    public int bucketStart(int bucket) { return bucketStarts[bucket]; }

    /** Schedule bits for strictly higher buckets competing for the same node and medium. */
    public long higherCompetitorScheduleMask(int index) { return higherCompetitorScheduleMasks[index]; }

    /** Translate positions in this graph's dispatch order to stable edge IDs. */
    public long edgeIdsForScheduleMask(long scheduleMask) {
        long ids = 0;
        for (; scheduleMask != 0; scheduleMask &= scheduleMask - 1) {
            ids |= 1L << orderedEdges.get(Long.numberOfTrailingZeros(scheduleMask)).id();
        }
        return ids;
    }

    private static int bucket(Edge edge) {
        int role = switch (edge.role()) {
            case FEEDBACK -> 0;
            case NORMAL -> 1;
            case OVERFLOW -> 2;
        };
        return role * (MAX_PRIORITY + 1) + MAX_PRIORITY - edge.priority();
    }

    /** Validates a host's additional restrictions without rebuilding the graph. */
    public void validate(ExecutionProfile profile) {
        validate(profile, nodes, edges, ports, depth());
        validatePolicies(nodeIds, policies, profile);
    }

    private static void validatePolicies(int nodeIds, Map<Integer, NodePolicy> policies, ExecutionProfile profile) {
        if (policies == null || policies.size() > Integer.bitCount(nodeIds)) throw new IllegalArgumentException("Invalid node policies");
        for (var entry : policies.entrySet()) {
            var policy = entry.getValue();
            if (entry.getKey() == null || !hasNode(nodeIds, entry.getKey()) || policy == null) {
                throw new IllegalArgumentException("Missing node or node policy");
            }
            if (policy.members().size() >= profile.maxParallelMembersPerNode()) {
                throw new IllegalArgumentException("Parallel member count exceeds limit " + profile.maxParallelMembersPerNode());
            }
            if (policy.handoff() && (!profile.allowCrossCanvasHandoff() || profile.maxHandoffPeersPerBuffer() == 0)) {
                throw new IllegalArgumentException("Handoff not allowed by the execution profile");
            }
        }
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
            if (edge.role() == EdgeRole.FEEDBACK && !profile.allowFeedbackEdges()) {
                throw new IllegalArgumentException("Feedback not allowed by the execution profile");
            }
        }
    }

    public int route(int from, String item) {
        return route(from, MediaType.ITEM, DEFAULT_FACE, item, null);
    }

    /** Compatibility lookup for legacy ID and digest allowlists; live routing uses stack overloads. */
    public boolean routesTo(Edge edge, String id, String componentHash) {
        if (!validNodeId(edge.from()) || id == null || id.isBlank()) return false;
        var routing = routes[routeIndex(edge.from(), edge.type(), edge.fromFace())];
        return routing != null && owns(routing, edge, routing.explicit(legacyId(id), edge.type() == MediaType.FLUID ? componentHash : null));
    }

    public boolean routesTo(Edge edge, ItemStack sample) {
        return includes(routedEdges(edge, sample), edge.id());
    }

    /** Stable edge-ID bits for this material on the given logical output, before live admission. */
    public long routedEdges(Edge edge, ItemStack sample) {
        if (edge.type() != MediaType.ITEM || !validNodeId(edge.from()) || sample.isEmpty()) return 0;
        var routing = routes[routeIndex(edge.from(), edge.type(), edge.fromFace())];
        if (routing == null) return 0;
        var item = sample.getItem();
        var match = routing.explicit(BuiltInRegistries.ITEM.getKey(item), null);
        DataComponentPatch patch = null;
        for (long bits = routing.advancedScheduleMask; bits != 0; bits &= bits - 1) {
            var candidate = orderedEdges.get(Long.numberOfTrailingZeros(bits));
            if (!precedes(candidate, match)) break;
            var filter = candidate.filter();
            boolean selected = filter.selects(item);
            if (selected && filter.selection().isExact()) {
                if (filter.expectsEmptyPatch()) selected = sample.isComponentsPatchEmpty();
                else {
                    // Vanilla may wrap the patch. Reuse that view across all matching rules in this lookup.
                    if (patch == null) patch = sample.getComponentsPatch();
                    selected = filter.matchesPatch(patch);
                }
            }
            if (filter.accept(selected)) return edgeBit(candidate.id());
        }
        return owners(routing, match);
    }

    /** A competing legacy rule on this output may reserve this ID, regardless of its edge's enabled state. */
    public boolean needsLegacyFluidHash(Edge edge, FluidStack sample) {
        if (edge.type() != MediaType.FLUID || !validNodeId(edge.from()) || sample.isEmpty()) return false;
        var routing = routes[routeIndex(edge.from(), MediaType.FLUID, edge.fromFace())];
        return routing != null && routing.byComponent.containsKey(BuiltInRegistries.FLUID.getKey(sample.getFluid()));
    }

    public boolean routesTo(Edge edge, FluidStack sample, String legacyHash) {
        return includes(routedEdges(edge, sample, legacyHash), edge.id());
    }

    public long routedEdges(Edge edge, FluidStack sample, String legacyHash) {
        if (edge.type() != MediaType.FLUID || !validNodeId(edge.from()) || sample.isEmpty()) return 0;
        var routing = routes[routeIndex(edge.from(), edge.type(), edge.fromFace())];
        if (routing == null) return 0;
        var fluid = sample.getFluid();
        var match = routing.explicit(BuiltInRegistries.FLUID.getKey(fluid), legacyHash);
        DataComponentPatch patch = null;
        for (long bits = routing.advancedScheduleMask; bits != 0; bits &= bits - 1) {
            var candidate = orderedEdges.get(Long.numberOfTrailingZeros(bits));
            if (!precedes(candidate, match)) break;
            var filter = candidate.filter();
            boolean selected = filter.selects(fluid);
            if (selected && filter.selection().isExact()) {
                if (filter.expectsEmptyPatch()) selected = sample.isComponentsPatchEmpty();
                else {
                    if (patch == null) patch = sample.getComponentsPatch();
                    selected = filter.matchesPatch(patch);
                }
            }
            if (filter.accept(selected)) return edgeBit(candidate.id());
        }
        return owners(routing, match);
    }

    public boolean routesTo(Edge edge, ChemicalStack sample) {
        return includes(routedEdges(edge, sample), edge.id());
    }

    public long routedEdges(Edge edge, ChemicalStack sample) {
        if (edge.type() != MediaType.CHEMICAL || !validNodeId(edge.from()) || sample.isEmpty()) return 0;
        var routing = routes[routeIndex(edge.from(), MediaType.CHEMICAL, edge.fromFace())];
        if (routing == null) return 0;
        var match = routing.explicit(sample.id(), null);
        for (long bits = routing.advancedScheduleMask; bits != 0; bits &= bits - 1) {
            var candidate = orderedEdges.get(Long.numberOfTrailingZeros(bits));
            if (!precedes(candidate, match)) break;
            if (candidate.filter().matches(sample)) return edgeBit(candidate.id());
        }
        return owners(routing, match);
    }

    private static long owners(Routing routing, Edge match) {
        return match != null ? edgeBit(match.id()) : edgeBit(routing.primary) | edgeBit(routing.overflow);
    }

    private static boolean includes(long routes, int id) {
        return id >= 0 && id < MAX_EDGES && (routes & edgeBit(id)) != 0;
    }

    private static long edgeBit(int id) { return id < 0 ? 0 : 1L << id; }

    private static boolean owns(Routing routing, Edge edge, Edge match) {
        return match != null ? match.id() == edge.id()
                : routing.fallback(edge.role() == EdgeRole.OVERFLOW) == edge.id();
    }

    private static boolean precedes(Edge edge, Edge other) {
        return other == null || bucket(edge) < bucket(other) || bucket(edge) == bucket(other) && edge.id() < other.id();
    }

    /**
     * Selects the explicit owner, or the primary default followed by the overflow default.
     * Edge pause, relay and destination state never change ownership.
     */
    public int route(int from, MediaType type, int face, String id, String componentHash) {
        if (!validNodeId(from) || type == null || !(explicitFace(face) || type == MediaType.ITEM && face == DEFAULT_FACE)) {
            return -1;
        }
        var routing = routes[routeIndex(from, type, face)];
        if (routing == null) return -1;
        if (id == null || id.isBlank()) return -1;
        var match = routing.explicit(legacyId(id), type == MediaType.FLUID ? componentHash : null);
        if (match != null) return match.id();
        int primary = routing.fallback(false);
        return primary >= 0 ? primary : routing.fallback(true);
    }

    public static boolean explicitFace(int face) { return face >= 0 && face < FACE_COUNT; }

    public static boolean validNodeId(int id) { return id >= 0 && id < MAX_NODES; }

    static int portLimit(int nodeCount) { return nodeCount * MAX_PORTS_PER_NODE; }

    public static int maxFilterLength(MediaType type) {
        return switch (type) {
            case ITEM, CHEMICAL -> MAX_ITEM_ID_LENGTH;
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

    private static ResourceLocation legacyId(String id) { return id.indexOf(':') >= 0 ? ResourceLocation.tryParse(id) : null; }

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

    /** Built in policy order; each source port retains its own explicit and default owners. */
    private static final class Routing {
        private final Map<ResourceLocation, Edge> byId = new HashMap<>();
        private final Map<ResourceLocation, Map<String, Edge>> byComponent = new HashMap<>();
        private int primary = -1, overflow = -1;
        private long advancedScheduleMask;

        private void add(Edge edge, int index) {
            if (!edge.filter().isEmpty()) {
                advancedScheduleMask |= 1L << index;
                return;
            }
            if (edge.allow().isEmpty()) {
                if (edge.role() == EdgeRole.OVERFLOW) {
                    if (overflow == -1) overflow = edge.id();
                } else if (primary == -1) primary = edge.id();
                return;
            }
            for (var filter : edge.allow()) {
                int hash = filter.indexOf('#');
                if (hash == -1) byId.putIfAbsent(ResourceLocation.parse(filter), edge);
                else byComponent.computeIfAbsent(ResourceLocation.parse(filter.substring(0, hash)), ignored -> new HashMap<>())
                        .putIfAbsent(filter.substring(hash + 1), edge);
            }
        }

        private Edge explicit(ResourceLocation id, String componentHash) {
            var generic = byId.get(id);
            if (componentHash != null) {
                var components = byComponent.get(id);
                var exact = components == null ? null : components.get(componentHash);
                if (exact != null && precedes(exact, generic)) return exact;
            }
            return generic;
        }

        private int fallback(boolean spill) { return spill ? overflow : primary; }
    }

    private static int routeIndex(int node, MediaType type, int face) {
        return node * ROUTES_PER_NODE + (face == DEFAULT_FACE ? MAX_PORTS_PER_NODE : type.ordinal() * FACE_COUNT + face);
    }

    private static int portBit(MediaType type, int face) { return 1 << (type.ordinal() * FACE_COUNT + face); }
    private static boolean hasNode(int ids, int id) { return validNodeId(id) && (ids & (1 << id)) != 0; }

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
        return other instanceof DagGraph graph && nodes.equals(graph.nodes) && edges.equals(graph.edges)
                && ports.equals(graph.ports) && policies.equals(graph.policies) && layout.equals(graph.layout);
    }

    @Override public int hashCode() { return Objects.hash(nodes, edges, ports, policies, layout); }

    @Override public String toString() {
        return "DagGraph[nodes=" + nodes + ", edges=" + edges + ", ports=" + ports + ", policies=" + policies
                + ", layout=" + layout + "]";
    }
}
