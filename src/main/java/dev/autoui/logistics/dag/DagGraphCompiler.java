package dev.autoui.logistics.dag;

import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.DagGraph.Port;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static dev.autoui.logistics.dag.DagGraph.DEFAULT_FACE;
import static dev.autoui.logistics.dag.DagGraph.FACE_COUNT;
import static dev.autoui.logistics.dag.DagGraph.NO_RELAY;

/** Builds an isolated immutable generation. Its mutable arrays and lookup tables never escape to callers. */
final class DagGraphCompiler {
    record Compiled(List<Integer> nodes, List<Edge> edges, List<Port> ports, Map<Integer, NodePolicy> policies,
                    Map<Integer, CanvasPosition> layout, Map<Integer, Integer> nodeIndices,
                    Map<Integer, Integer> edgeIndices, Topology topology, DagSchedule schedule, DagRouting routing,
                    ExecutionProfile profile, long materialRuleWork) {}

    record Topology(List<Integer> order, List<List<Integer>> layers) {}

    private record Structure(Map<Integer, Integer> nodeIndices, Map<Integer, Integer> edgeIndices, int[] sources,
                             int[] targets, DagAdjacency outgoing, int[] orderedNodes, Topology topology,
                             long materialRuleWork) {}

    private static final byte DIRECTIONAL_ITEM = 1, IMPLICIT_ITEM = 2, EXPLICIT_ITEM = 4;
    private static final int IMPLICIT_CONNECTION = MediaType.values().length * FACE_COUNT * FACE_COUNT;

    private DagGraphCompiler() {}

    static Compiled compile(List<Integer> nodes, List<Edge> edges, List<Port> ports, Map<Integer, NodePolicy> policies,
                            Map<Integer, CanvasPosition> layout, ExecutionProfile profile, CompileBudget budget) {
        budget.checkpoint();
        validateSizes(nodes, edges, ports, profile);
        nodes = snapshot(nodes, "Node", profile.maxNodes(), budget);
        edges = snapshot(edges, "Edge", profile.maxEdges(), budget);
        ports = snapshot(ports, "Port", DagGraph.portLimit(nodes.size()), budget);
        var structure = inspect(nodes, edges, ports, profile, budget);
        var policyOverrides = policies(policies, structure.nodeIndices(), profile, true, budget);
        var positions = positions(layout, structure.nodeIndices(), budget);
        var schedule = DagSchedule.compile(nodes.size(), edges, structure.sources(), structure.targets(),
                structure.outgoing(), structure.orderedNodes(), budget);
        var routing = DagRouting.compile(nodes.size(), schedule.ordered(), structure.nodeIndices(), budget);
        budget.checkpoint();
        return new Compiled(nodes, edges, ports, policyOverrides, positions, Collections.unmodifiableMap(structure.nodeIndices()),
                Collections.unmodifiableMap(structure.edgeIndices()), structure.topology(), schedule, routing, profile,
                structure.materialRuleWork());
    }

    static void validateTopology(List<Integer> nodes, List<Edge> edges, List<Port> ports,
                                 Map<Integer, NodePolicy> policies, ExecutionProfile profile) {
        var budget = CompileBudget.UNMETERED;
        validateSizes(nodes, edges, ports, profile);
        var structure = inspect(snapshot(nodes, "Node", profile.maxNodes(), budget), snapshot(edges, "Edge", profile.maxEdges(), budget),
                snapshot(ports, "Port", DagGraph.portLimit(nodes.size()), budget), profile, budget);
        policies(policies, structure.nodeIndices(), profile, false, budget);
    }

    private static Structure inspect(List<Integer> nodes, List<Edge> edges, List<Port> ports,
                                     ExecutionProfile profile, CompileBudget budget) {
        validateSizes(nodes, edges, ports, profile); // Validate what this generation actually captured.
        int size = nodes.size();
        var nodeIndices = newIndex(size, budget);
        var nodeIds = budget.ints(size);
        for (int i = 0; i < size; i++) {
            budget.work(1);
            int id = nodes.get(i);
            if (!DagGraph.validNodeId(id)) throw new IllegalArgumentException("Invalid node ID: " + id);
            if (nodeIndices.putIfAbsent(id, i) != null) throw new IllegalArgumentException("Duplicate node ID: " + id);
            nodeIds[i] = id;
        }

        var inputs = budget.ints(size);
        var outputs = budget.ints(size);
        var itemModes = budget.ints(size);
        for (var port : ports) {
            budget.work(1);
            validatePortProfile(port, profile);
            int node = nodeIndices.getOrDefault(port.node(), -1);
            if (node < 0) throw new IllegalArgumentException("Missing port node " + port.node());
            int bit = portBit(port.type(), port.face());
            if (((inputs[node] | outputs[node]) & bit) != 0) throw new IllegalArgumentException("Duplicate port " + port);
            if (port.allows(false)) inputs[node] |= bit;
            if (port.allows(true)) outputs[node] |= bit;
            if (port.type() == MediaType.ITEM && port.mode() != Port.BOTH) itemModes[node] |= DIRECTIONAL_ITEM;
        }

        var edgeIndices = newIndex(edges.size(), budget);
        var edgeIds = budget.ints(edges.size());
        var sources = budget.ints(edges.size());
        var targets = budget.ints(edges.size());
        var incoming = budget.ints(size);
        long materialRuleWork = 0;
        for (int i = 0; i < edges.size(); i++) {
            budget.work(1);
            var edge = edges.get(i);
            validateEdgeProfile(edge, profile);
            int id = edge.id();
            if (id < 0) throw new IllegalArgumentException("Invalid edge ID: " + id);
            if (edgeIndices.putIfAbsent(id, i) != null) throw new IllegalArgumentException("Duplicate edge ID: " + id);
            int from = nodeIndices.getOrDefault(edge.from(), -1);
            int to = nodeIndices.getOrDefault(edge.to(), -1);
            validateEndpoints(edge, from, to, nodeIndices, inputs, outputs, itemModes);
            edgeIds[i] = id;
            sources[i] = from;
            targets[i] = to;
            if (edge.role() != EdgeRole.FEEDBACK) incoming[to]++;
            var selectors = edge.allow().isEmpty() ? edge.filter().selection().selectors() : edge.allow();
            budget.work(selectors.size());
            for (var selector : selectors) materialRuleWork += 1L + selector.length();
            materialRuleWork += Math.ceilDiv(edge.filter().patchBytes(), 16);
        }
        var outgoing = DagAdjacency.group(size, sources, stableOrder(edgeIds, budget), budget);
        validateConnections(edges, targets, size, outgoing, budget);
        var orderedNodes = budget.ints(size);
        var topology = topology(nodes, edges, outgoing, targets, incoming, stableOrder(nodeIds, budget),
                orderedNodes, profile.maxDepth(), budget);
        budget.checkpoint();
        return new Structure(nodeIndices, edgeIndices, sources, targets, outgoing, orderedNodes, topology, materialRuleWork);
    }

    private static void validateEndpoints(Edge edge, int from, int to, Map<Integer, Integer> nodeIndices,
                                          int[] inputs, int[] outputs, int[] itemModes) {
        int id = edge.id();
        if (from < 0 || to < 0) throw new IllegalArgumentException("Missing endpoint for edge " + id);
        if (from == to) throw new IllegalArgumentException("Cycle rejected: self-loop on edge " + id);
        if (edge.type() == MediaType.ITEM) {
            if (edge.fromFace() == DEFAULT_FACE) {
                if (((itemModes[from] | itemModes[to]) & DIRECTIONAL_ITEM) != 0) {
                    throw new IllegalArgumentException("Directional item ports require explicit edge faces");
                }
                itemModes[from] |= IMPLICIT_ITEM;
            } else itemModes[from] |= EXPLICIT_ITEM;
            if ((itemModes[from] & (IMPLICIT_ITEM | EXPLICIT_ITEM)) == (IMPLICIT_ITEM | EXPLICIT_ITEM)) {
                throw new IllegalArgumentException("Ambiguous default item output on node " + edge.from());
            }
        }
        if (edge.relay() != NO_RELAY && !nodeIndices.containsKey(edge.relay())) {
            throw new IllegalArgumentException("Missing relay node for edge " + id);
        }
        if (edge.fromFace() != DEFAULT_FACE && ((outputs[from] & portBit(edge.type(), edge.fromFace())) == 0
                || (inputs[to] & portBit(edge.type(), edge.toFace())) == 0)) {
            throw new IllegalArgumentException("Missing port direction on edge " + id);
        }
    }

    private static void validateConnections(List<Edge> edges, int[] targets, int nodes, DagAdjacency outgoing,
                                            CompileBudget budget) {
        if (edges.isEmpty()) return;
        // A row fixes the source. Stamped per-target face pairs avoid retaining a set of all connections.
        int words = IMPLICIT_CONNECTION / Long.SIZE + 1;
        budget.reserve((long) words * nodes);
        var seen = new long[words][nodes];
        var lastSource = new int[words][];
        for (int word = 0; word < words; word++) lastSource[word] = budget.ints(nodes);
        for (int from = 0; from < nodes; from++) {
            budget.work(1);
            int stamp = from + 1;
            for (int at = outgoing.start(from); at < outgoing.end(from); at++) {
                budget.work(1);
                int index = outgoing.at(at), to = targets[index];
                var edge = edges.get(index);
                int pair = edge.fromFace() == DEFAULT_FACE ? IMPLICIT_CONNECTION
                        : (edge.type().ordinal() * FACE_COUNT + edge.fromFace()) * FACE_COUNT + edge.toFace();
                int word = pair / Long.SIZE;
                long facePair = 1L << (pair % Long.SIZE);
                if (lastSource[word][to] != stamp) {
                    seen[word][to] = 0;
                    lastSource[word][to] = stamp;
                }
                if ((seen[word][to] & facePair) != 0) {
                    throw new IllegalArgumentException("Duplicate connection on edge " + edge.id());
                }
                seen[word][to] |= facePair;
            }
        }
    }

    private static Topology topology(List<Integer> nodes, List<Edge> edges, DagAdjacency outgoing, int[] targets,
                                     int[] incoming, int[] nodesById, int[] orderedNodes, int maxDepth,
                                     CompileBudget budget) {
        var rank = budget.ints(nodes.size());
        var level = budget.ints(nodes.size());
        var ready = new ReadyRanks(nodes.size(), budget);
        for (int i = 0; i < nodesById.length; i++) {
            budget.work(1);
            int node = nodesById[i];
            rank[node] = i;
            if (incoming[node] == 0) {
                ready.add(i);
                level[node] = 1;
            }
        }
        budget.reserve(nodes.size());
        var order = new ArrayList<Integer>(nodes.size());
        int depth = 0;
        for (int next; (next = ready.removeFirst()) >= 0; ) {
            budget.work(1);
            int from = nodesById[next];
            orderedNodes[order.size()] = from;
            order.add(nodes.get(from));
            depth = Math.max(depth, level[from]);
            for (int at = outgoing.start(from); at < outgoing.end(from); at++) {
                budget.work(1);
                int index = outgoing.at(at);
                if (edges.get(index).role() == EdgeRole.FEEDBACK) continue;
                int to = targets[index];
                level[to] = Math.max(level[to], level[from] + 1);
                if (--incoming[to] == 0) ready.add(rank[to]);
            }
        }
        if (order.size() != nodes.size()) throw new IllegalArgumentException("Cycle rejected");
        if (depth > maxDepth) throw new IllegalArgumentException("Graph depth exceeds limit " + maxDepth);

        for (int i = 0; i < level.length; i++) {
            budget.work(1);
            level[i]--;
        }
        var byLayer = DagAdjacency.group(depth, level, nodesById, budget);
        budget.reserve(nodes.size());
        var layeredNodes = new Integer[nodes.size()];
        for (int i = 0; i < layeredNodes.length; i++) {
            budget.work(1);
            layeredNodes[i] = nodes.get(byLayer.at(i));
        }
        var layerView = arrayView(layeredNodes);
        budget.reserve(depth);
        var layers = new ArrayList<List<Integer>>(depth);
        for (int i = 0; i < depth; i++) {
            budget.work(1);
            layers.add(layerView.subList(byLayer.start(i), byLayer.end(i)));
        }
        budget.checkpoint();
        return new Topology(Collections.unmodifiableList(order), Collections.unmodifiableList(layers));
    }

    // Four byte-wide passes at most, with no comparison sort or assumptions about stable ID density.
    private static int[] stableOrder(int[] ids, CompileBudget budget) {
        var order = budget.ints(ids.length);
        if (ids.length < 2) return order;
        int max = 0;
        for (int i = 0; i < ids.length; i++) {
            budget.work(1);
            order[i] = i;
            max = Math.max(max, ids[i]);
        }
        var scratch = budget.ints(ids.length);
        var counts = budget.ints(256);
        for (int shift = 0; shift < Integer.SIZE && (max >>> shift) != 0; shift += Byte.SIZE) {
            budget.reserve(counts.length);
            Arrays.fill(counts, 0);
            for (int i : order) {
                budget.work(1);
                counts[(ids[i] >>> shift) & 255]++;
            }
            int sum = 0;
            for (int i = 0; i < counts.length; i++) {
                budget.work(1);
                int count = counts[i];
                counts[i] = sum;
                sum += count;
            }
            for (int i : order) {
                budget.work(1);
                scratch[counts[(ids[i] >>> shift) & 255]++] = i;
            }
            var previous = order;
            order = scratch;
            scratch = previous;
        }
        budget.checkpoint();
        return order;
    }

    /** A hierarchy of words finds the lowest ready dense rank without scanning empty words. */
    private static final class ReadyRanks {
        private final long[][] levels = new long[6][];
        private final int top;

        ReadyRanks(int size, CompileBudget budget) {
            int i = 0;
            int words = wordsFor(size);
            while (true) {
                budget.reserve(words);
                levels[i] = new long[words];
                if (words <= 1) break;
                words = wordsFor(words);
                i++;
            }
            top = i;
        }

        private static int wordsFor(int bits) { return (int) ((bits + 63L) >>> 6); }

        void add(int rank) {
            for (int i = 0; i <= top; i++) {
                int word = rank >>> 6;
                long previous = levels[i][word];
                levels[i][word] = previous | (1L << (rank & 63));
                if (previous != 0) break;
                rank = word;
            }
        }

        int removeFirst() {
            if (levels[top].length == 0 || levels[top][0] == 0) return -1;
            int rank = 0;
            for (int i = top; i >= 0; i--) {
                rank = (rank << 6) + Long.numberOfTrailingZeros(levels[i][rank]);
            }
            int cleared = rank;
            for (int i = 0; i <= top; i++) {
                int word = cleared >>> 6;
                levels[i][word] &= ~(1L << (cleared & 63));
                if (levels[i][word] != 0) break;
                cleared = word;
            }
            return rank;
        }
    }

    static void validateProfile(List<Integer> nodes, List<Edge> edges, List<Port> ports, int depth,
                                Map<Integer, NodePolicy> policies, Map<Integer, Integer> nodeIndices,
                                ExecutionProfile profile) {
        validateSizes(nodes, edges, ports, profile);
        if (depth > profile.maxDepth()) throw new IllegalArgumentException("Graph depth exceeds limit " + profile.maxDepth());
        for (var port : ports) validatePortProfile(port, profile);
        for (var edge : edges) validateEdgeProfile(edge, profile);
        policies(policies, nodeIndices, profile, false, CompileBudget.UNMETERED);
    }

    private static void validateSizes(List<Integer> nodes, List<Edge> edges, List<Port> ports, ExecutionProfile profile) {
        if (profile == null) throw new IllegalArgumentException("Missing execution profile");
        if (nodes == null || edges == null || ports == null) throw new IllegalArgumentException("Missing graph lists");
        if (nodes.size() > profile.maxNodes()) throw new IllegalArgumentException("Node count exceeds limit " + profile.maxNodes());
        if (edges.size() > profile.maxEdges()) throw new IllegalArgumentException("Edge count exceeds limit " + profile.maxEdges());
        if (ports.size() > DagGraph.portLimit(nodes.size())) throw new IllegalArgumentException("Too many graph ports");
    }

    private static void validatePortProfile(Port port, ExecutionProfile profile) {
        if (!profile.allowedMedia().contains(port.type())) {
            throw new IllegalArgumentException("Port media not allowed: " + port.type());
        }
    }

    private static void validateEdgeProfile(Edge edge, ExecutionProfile profile) {
        if (!profile.allowedMedia().contains(edge.type())) {
            throw new IllegalArgumentException("Edge media not allowed: " + edge.type());
        }
        if (edge.role() == EdgeRole.FEEDBACK && !profile.allowFeedbackEdges()) {
            throw new IllegalArgumentException("Feedback not allowed by the execution profile");
        }
    }

    private static Map<Integer, NodePolicy> policies(Map<Integer, NodePolicy> policies, Map<Integer, Integer> nodeIndices,
                                                    ExecutionProfile profile, boolean snapshot, CompileBudget budget) {
        int count = policies == null ? -1 : policies.size();
        if (count < 0 || count > nodeIndices.size()) throw new IllegalArgumentException("Invalid node policies");
        if (count == 0) return Map.of();
        budget.reserve(snapshot ? 3L * count : 0);
        var overrides = snapshot ? HashMap.<Integer, NodePolicy>newHashMap(count) : null;
        int found = 0;
        for (var id : nodeIndices.keySet()) {
            budget.work(1);
            var policy = policies.get(id);
            if (policy == null) continue;
            found++;
            if (policy.members().size() >= profile.maxParallelMembersPerNode()) {
                throw new IllegalArgumentException("Parallel member count exceeds limit " + profile.maxParallelMembersPerNode());
            }
            if (policy.handoff() && (!profile.allowCrossCanvasHandoff() || profile.maxHandoffPeersPerBuffer() == 0)) {
                throw new IllegalArgumentException("Handoff not allowed by the execution profile");
            }
            if (snapshot && !NodePolicy.DEFAULT.equals(policy)) overrides.put(id, policy);
        }
        budget.checkpoint();
        if (found != count) throw new IllegalArgumentException("Missing node or node policy");
        return snapshot ? Collections.unmodifiableMap(overrides) : Map.of();
    }

    private static Map<Integer, CanvasPosition> positions(Map<Integer, CanvasPosition> positions,
                                                          Map<Integer, Integer> nodeIndices, CompileBudget budget) {
        int count = positions == null ? -1 : positions.size();
        if (count < 0 || count > nodeIndices.size()) throw new IllegalArgumentException("Invalid canvas layout");
        if (count == 0) return Map.of();
        budget.reserve(3L * count);
        var copy = HashMap.<Integer, CanvasPosition>newHashMap(count);
        for (var id : nodeIndices.keySet()) {
            budget.work(1);
            var value = positions.get(id);
            if (value != null) copy.put(id, value);
        }
        budget.checkpoint();
        if (copy.size() != count) throw new IllegalArgumentException("Invalid canvas layout");
        return Collections.unmodifiableMap(copy);
    }

    private static int portBit(MediaType type, int face) { return 1 << (type.ordinal() * FACE_COUNT + face); }

    private static Map<Integer, Integer> newIndex(int size, CompileBudget budget) {
        budget.reserve(3L * size);
        return HashMap.newHashMap(size);
    }

    private static <T> List<T> snapshot(List<T> values, String name, int limit, CompileBudget budget) {
        int size = values.size();
        if (size > limit) throw new IllegalArgumentException(name + " count exceeds limit " + limit);
        budget.reserve(size);
        if (size == 0) return List.of();
        var copy = new ArrayList<T>(size);
        budget.checkpoint();
        for (var value : values) {
            budget.work(1);
            if (value == null) throw new IllegalArgumentException(name + " list contains null");
            if (copy.size() == size) throw new IllegalArgumentException(name + " list grew while compiling");
            copy.add(value);
        }
        budget.checkpoint();
        if (copy.size() != size) throw new IllegalArgumentException(name + " list shrank while compiling");
        return Collections.unmodifiableList(copy);
    }

    static <T> List<T> arrayView(T[] values) { return Collections.unmodifiableList(Arrays.asList(values)); }
}
