package dev.autoui.logistics.dag;

import dev.autoui.logistics.chemical.ChemicalStack;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.fluids.FluidStack;

import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.IntPredicate;
import java.util.regex.Pattern;

/** Immutable logical transfer graph. World bindings and run state are owned by the caller. */
public final class DagGraph {
    // Wave 23 integration bridge for callers still using the v26/v10 format. Not domain limits.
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

    private static final long EDIT_WORK_LIMIT = 2_000_000;
    private static final long EDIT_TIMEOUT_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    private static final Pattern ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9/._-]+");
    private static final Pattern COMPONENT_HASH = Pattern.compile("[a-f0-9]{64}");

    private final DagGraphCompiler.Compiled compiled;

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

    /** For already bounded inputs such as decoded graphs. Live edit paths use compileCandidate. */
    public DagGraph(List<Integer> nodes, List<Edge> edges, List<Port> ports, Map<Integer, NodePolicy> policies,
                    Map<Integer, CanvasPosition> layout, ExecutionProfile profile) {
        this(DagGraphCompiler.compile(nodes, edges, ports, policies, layout, profile, CompileBudget.UNMETERED));
    }

    private DagGraph(DagGraphCompiler.Compiled compiled) { this.compiled = compiled; }

    /** Builds an isolated edit candidate; the owner must still check revision and authorization before publication. */
    public static DagGraph compileCandidate(List<Integer> nodes, List<Edge> edges, List<Port> ports,
                                            Map<Integer, NodePolicy> policies, Map<Integer, CanvasPosition> layout,
                                            ExecutionProfile profile) {
        return compileCandidate(nodes, edges, ports, policies, layout, profile, EDIT_WORK_LIMIT);
    }

    public static DagGraph compileCandidate(List<Integer> nodes, List<Edge> edges, List<Port> ports,
                                            Map<Integer, NodePolicy> policies, Map<Integer, CanvasPosition> layout,
                                            ExecutionProfile profile, long workLimit) {
        return compileCandidate(nodes, edges, ports, policies, layout, profile, workLimit, EDIT_TIMEOUT_NANOS);
    }

    /** Limits size-dependent work and checks a monotonic deadline cooperatively, not by preempting allocations. */
    public static DagGraph compileCandidate(List<Integer> nodes, List<Edge> edges, List<Port> ports,
                                            Map<Integer, NodePolicy> policies, Map<Integer, CanvasPosition> layout,
                                            ExecutionProfile profile, long workLimit, long timeoutNanos) {
        var budget = new CompileBudget(workLimit, timeoutNanos, System::nanoTime);
        return new DagGraph(DagGraphCompiler.compile(nodes, edges, ports, policies, layout, profile, budget));
    }

    public static final class CompileLimitExceeded extends IllegalArgumentException {
        CompileLimitExceeded(String message) { super(message); }
    }

    /** Validate an immutable wire view without compiling execution schedules and component lookup tables. */
    public static void validateTopology(List<Integer> nodes, List<Edge> edges, List<Port> ports, ExecutionProfile profile) {
        validateTopology(nodes, edges, ports, Map.of(), profile);
    }

    public static void validateTopology(List<Integer> nodes, List<Edge> edges, List<Port> ports,
                                        Map<Integer, NodePolicy> policies, ExecutionProfile profile) {
        DagGraphCompiler.validateTopology(nodes, edges, ports, policies, profile);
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
            allow = copyAllowlist(allow, type == MediaType.ENERGY ? 0 : MAX_ALLOW);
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

    /** An explicit owner, or the primary and overflow defaults. IDs are stable; -1 means no owner. */
    public record RouteOwners(int primary, int overflow) {
        public static final RouteOwners NONE = new RouteOwners(-1, -1);

        public boolean contains(int stableEdgeId) {
            return stableEdgeId >= 0 && (stableEdgeId == primary || stableEdgeId == overflow);
        }
    }

    public List<Integer> nodes() { return compiled.nodes(); }
    public List<Edge> edges() { return compiled.edges(); }
    public List<Port> ports() { return compiled.ports(); }
    public Map<Integer, NodePolicy> policies() { return compiled.policies(); }
    public NodePolicy policy(int node) { return policies().getOrDefault(node, NodePolicy.DEFAULT); }
    public Map<Integer, CanvasPosition> layout() { return compiled.layout(); }
    public CanvasPosition position(int node) { return layout().get(node); }

    /** Position in nodes(), or -1 when this stable ID is absent. */
    public int nodeIndex(int stableId) { return compiled.nodeIndices().getOrDefault(stableId, -1); }

    /** Position in edges(), or -1 when this stable ID is absent. */
    public int edgeIndex(int stableId) { return compiled.edgeIndices().getOrDefault(stableId, -1); }

    /** Position in orderedEdges(), or -1 when this stable ID is absent. */
    public int scheduleIndex(int stableEdgeId) {
        int index = edgeIndex(stableEdgeId);
        return index < 0 ? -1 : compiled.schedule().scheduleIndices()[index];
    }

    public boolean containsNode(int id) { return nodeIndex(id) >= 0; }

    public Edge edgeById(int id) {
        int index = edgeIndex(id);
        return index < 0 ? null : edges().get(index);
    }

    /** Topological order, choosing the smallest ID whenever more than one node is ready. */
    public List<Integer> order() { return compiled.topology().order(); }

    /** Node IDs grouped by longest-path depth, with roots first and each layer sorted by ID. */
    public List<List<Integer>> layers() { return compiled.topology().layers(); }

    /** Longest path measured in nodes, or zero for an empty graph. */
    public int depth() { return layers().size(); }

    /** Role and priority, then topological source and stable edge ID within each bucket. */
    public List<Edge> orderedEdges() { return compiled.schedule().ordered(); }

    /** The first schedule index in the given bucket, or the size for the end sentinel. */
    public int bucketStart(int bucket) { return compiled.schedule().buckets()[bucket]; }

    /** Checks eligible higher-bucket edges sharing this edge's source or destination and medium. A null predicate allows all. */
    public boolean hasHigherCompetitor(int scheduleIndex, BitSet eligibleScheduleIndices, IntPredicate allowedScheduleIndex) {
        return compiled.schedule().hasHigherCompetitor(scheduleIndex, eligibleScheduleIndices, allowedScheduleIndex);
    }

    /** Validates a host's additional restrictions without rebuilding the graph. */
    public void validate(ExecutionProfile profile) {
        if (!compiled.profile().equals(profile)) {
            DagGraphCompiler.validateProfile(nodes(), edges(), ports(), depth(), policies(), compiled.nodeIndices(), profile);
        }
    }

    public int route(int from, String item) {
        return route(from, MediaType.ITEM, DEFAULT_FACE, item, null);
    }

    /** Compatibility lookup for legacy ID and digest allowlists; live routing uses stack overloads. */
    public boolean routesTo(Edge edge, String id, String componentHash) {
        return compiled.routing().legacyOwners(nodeIndex(edge.from()), edge.type(), edge.fromFace(), id, componentHash)
                .contains(edge.id());
    }

    public boolean routesTo(Edge edge, ItemStack sample) { return routeOwners(edge, sample).contains(edge.id()); }

    public boolean routesTo(Edge edge, FluidStack sample, String legacyHash) {
        return routeOwners(edge, sample, legacyHash).contains(edge.id());
    }

    public boolean routesTo(Edge edge, ChemicalStack sample) { return routeOwners(edge, sample).contains(edge.id()); }

    public RouteOwners routeOwners(Edge edge, ItemStack sample) {
        return compiled.routing().owners(nodeIndex(edge.from()), edge, sample);
    }

    public RouteOwners routeOwners(Edge edge, FluidStack sample, String legacyHash) {
        return compiled.routing().owners(nodeIndex(edge.from()), edge, sample, legacyHash);
    }

    public RouteOwners routeOwners(Edge edge, ChemicalStack sample) {
        return compiled.routing().owners(nodeIndex(edge.from()), edge, sample);
    }

    /** A competing legacy rule on this output may reserve this ID, regardless of its edge's enabled state. */
    public boolean needsLegacyFluidHash(Edge edge, FluidStack sample) {
        return compiled.routing().needsLegacyFluidHash(nodeIndex(edge.from()), edge, sample);
    }

    /** Selects the explicit owner or the primary then overflow default, regardless of live admission. */
    public int route(int from, MediaType type, int face, String id, String componentHash) {
        var owners = compiled.routing().legacyOwners(nodeIndex(from), type, face, id, componentHash);
        return owners.primary() >= 0 ? owners.primary() : owners.overflow();
    }

    public static boolean explicitFace(int face) { return face >= 0 && face < FACE_COUNT; }

    public static boolean validNodeId(int id) { return id >= 0; }

    static int portLimit(int nodeCount) { return (int) Math.min(Integer.MAX_VALUE, (long) nodeCount * MAX_PORTS_PER_NODE); }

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

    private static List<String> copyAllowlist(List<String> values, int maximum) {
        if (values == null) throw new IllegalArgumentException("Missing Allowlist list");
        if (values.size() > maximum) throw new IllegalArgumentException("Allowlist count exceeds limit " + maximum);
        try {
            return List.copyOf(values);
        } catch (NullPointerException error) {
            throw new IllegalArgumentException("Allowlist list contains null", error);
        }
    }

    // Temporary v26 runtime bridge. New runtime callers must use the dense APIs above.
    public int edgeIdSlots() {
        int slots = 0;
        for (var edge : edges()) {
            legacyBit(edge.id());
            slots = Math.max(slots, edge.id() + 1);
        }
        return slots;
    }

    public long higherCompetitorScheduleMask(int index) {
        var legacySchedule = new BitSet(MAX_EDGES);
        legacySchedule.set(0, MAX_EDGES);
        long[] mask = {0L};
        hasHigherCompetitor(index, legacySchedule, candidate -> {
            mask[0] |= legacyBit(candidate);
            return false;
        });
        return mask[0];
    }

    public long edgeIdsForScheduleMask(long scheduleMask) {
        long ids = 0;
        for (; scheduleMask != 0; scheduleMask &= scheduleMask - 1) {
            ids |= legacyBit(orderedEdges().get(Long.numberOfTrailingZeros(scheduleMask)).id());
        }
        return ids;
    }

    public long routedEdges(Edge edge, ItemStack sample) { return legacyBits(routeOwners(edge, sample)); }

    public long routedEdges(Edge edge, FluidStack sample, String legacyHash) {
        return legacyBits(routeOwners(edge, sample, legacyHash));
    }

    public long routedEdges(Edge edge, ChemicalStack sample) { return legacyBits(routeOwners(edge, sample)); }

    private static long legacyBits(RouteOwners owners) { return legacyBit(owners.primary()) | legacyBit(owners.overflow()); }

    private static long legacyBit(int id) {
        if (id >= MAX_EDGES) throw new UnsupportedOperationException("Use a dense edge index or a stable edge lookup");
        return id < 0 ? 0L : 1L << id;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof DagGraph graph && nodes().equals(graph.nodes()) && edges().equals(graph.edges())
                && ports().equals(graph.ports()) && policies().equals(graph.policies()) && layout().equals(graph.layout());
    }

    @Override public int hashCode() { return Objects.hash(nodes(), edges(), ports(), policies(), layout()); }

    @Override public String toString() {
        return "DagGraph[nodes=" + nodes() + ", edges=" + edges() + ", ports=" + ports() + ", policies=" + policies()
                + ", layout=" + layout() + "]";
    }
}
