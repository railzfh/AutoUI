package dev.autoui.canvas.blueprint;

import com.google.gson.JsonObject;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceLocation;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;

/** Portable native graph with block and array layout hints, but without absolute bindings or run state. */
public record WorkflowBlueprint(int schemaVersion, String name, List<NodeSpec> nodes,
                                List<DagGraph.Edge> edges) {
    public static final int SCHEMA_VERSION = 8;
    public static final int MAX_NODES = DagGraph.MAX_NODES;
    public static final int MAX_EDGES = DagGraph.MAX_EDGES;
    public static final int MAX_MEMBERS_PER_NODE = ExecutionProfile.MAX_PARALLEL_MEMBERS_PER_NODE;
    public static final int MAX_BINDINGS = MAX_NODES * MAX_MEMBERS_PER_NODE;
    public static final int MAX_JSON_LENGTH = 256 * 1024;
    public static final int MAX_NAME_LENGTH = 64;
    public static final int MAX_BLOCK_ID_LENGTH = 256;
    public static final ResourceLocation RELAY_BLOCK = ResourceLocation.fromNamespaceAndPath("autoui", "stock_relay");

    /** Extra members use a signed offset from the primary of this node, in world-axis order. */
    public record MemberSpec(int id, BlockPos offset) {
        public MemberSpec {
            int radius = ExecutionProfile.DEFAULT.directRadius();
            if (id <= 0 || id >= MAX_MEMBERS_PER_NODE || offset == null || BlockPos.ZERO.equals(offset)
                    || offset.distSqr(BlockPos.ZERO) > (double) radius * radius) {
                throw new IllegalArgumentException("Invalid member ID or relative offset");
            }
            offset = offset.immutable();
        }
    }

    /** Block IDs are preferences except for relays; relative port faces and the array's footprint are exact. */
    public record NodeSpec(int id, ResourceLocation block, List<DagGraph.Port> ports, boolean handoff,
                           ParallelDispatchMode mode, List<MemberSpec> members, CanvasPosition layout) {
        public NodeSpec(int id, ResourceLocation block, List<DagGraph.Port> ports, boolean handoff,
                        ParallelDispatchMode mode, List<MemberSpec> members) {
            this(id, block, ports, handoff, mode, members, null);
        }

        public NodeSpec(int id, ResourceLocation block, List<DagGraph.Port> ports) {
            this(id, block, ports, false, NodePolicy.DEFAULT.mode(), List.of());
        }

        public NodeSpec {
            ports = List.copyOf(ports);
            members = List.copyOf(members);
        }

        public boolean relay() { return RELAY_BLOCK.equals(block); }
        public NodePolicy policy() { return new NodePolicy(handoff, mode, members.stream().map(MemberSpec::id).toList()); }
    }

    public enum ErrorCode {
        INVALID_JSON, LEGACY_VERSION, UNSUPPORTED_VERSION, INVALID_NAME, TOO_MANY_NODES, TOO_MANY_EDGES,
        INVALID_NODE, INVALID_EDGE, INVALID_GRAPH, SENSITIVE_FIELD_FORBIDDEN, UNKNOWN_FIELD
    }

    public record ValidationError(ErrorCode code, String path, String message) {}

    public record DecodeResult(WorkflowBlueprint blueprint, List<ValidationError> errors) {
        public DecodeResult { errors = List.copyOf(errors); }

        public boolean isSuccess() { return blueprint != null && errors.isEmpty(); }
        public Optional<ValidationError> firstError() { return errors.stream().findFirst(); }

        static DecodeResult success(WorkflowBlueprint blueprint) { return new DecodeResult(blueprint, List.of()); }
        static DecodeResult failure(ErrorCode code, String path, String message) {
            return new DecodeResult(null, List.of(new ValidationError(code, path, message)));
        }
    }

    static final class InvalidBlueprint extends IllegalArgumentException {
        final ErrorCode code;
        final String path;

        InvalidBlueprint(ErrorCode code, String path, String message) {
            super(message);
            this.code = code;
            this.path = path;
        }
    }

    public WorkflowBlueprint {
        if (schemaVersion != SCHEMA_VERSION) throw new InvalidBlueprint(ErrorCode.UNSUPPORTED_VERSION, "$.schemaVersion",
                "Expected schema version " + SCHEMA_VERSION);
        if (name == null) name = "";
        if (name.length() > MAX_NAME_LENGTH || name.chars().anyMatch(Character::isISOControl)) {
            throw new InvalidBlueprint(ErrorCode.INVALID_NAME, "$.name", "Invalid blueprint name");
        }
        name = name.trim();
        if (nodes.size() > MAX_NODES) throw new InvalidBlueprint(ErrorCode.TOO_MANY_NODES, "$.nodes", "Too many nodes");
        if (edges.size() > MAX_EDGES) throw new InvalidBlueprint(ErrorCode.TOO_MANY_EDGES, "$.edges", "Too many edges");
        nodes = List.copyOf(nodes);
        edges = List.copyOf(edges);
        checkTopology(nodes, edges);
    }

    public DagGraph graph() { return graph(nodes, edges); }

    public DagGraph pausedGraph() {
        return graph(nodes, edges.stream().map(edge -> edge.enabled() ? new DagGraph.Edge(edge.id(), edge.from(), edge.to(),
                edge.allow(), false, edge.relay(), edge.type(), edge.fromFace(), edge.toFace(),
                edge.role(), edge.priority(), edge.threshold(), edge.filter()) : edge).toList());
    }

    private static DagGraph graph(List<NodeSpec> nodes, List<DagGraph.Edge> edges) {
        var policies = new HashMap<Integer, NodePolicy>();
        var layout = new HashMap<Integer, CanvasPosition>();
        for (var node : nodes) {
            var policy = node.policy();
            if (!policy.equals(NodePolicy.DEFAULT)) policies.put(node.id(), policy);
            if (node.layout() != null) layout.put(node.id(), node.layout());
        }
        return new DagGraph(nodes.stream().map(NodeSpec::id).toList(), edges,
                nodes.stream().flatMap(node -> node.ports().stream()).toList(), policies, layout, ExecutionProfile.DEFAULT);
    }

    private static void checkTopology(List<NodeSpec> nodes, List<DagGraph.Edge> edges) {
        var byId = new HashMap<Integer, NodeSpec>();
        for (int i = 0; i < nodes.size(); i++) {
            var node = nodes.get(i);
            String path = "$.nodes[" + i + "]";
            if (node.block() != null && !validBlockId(node.block())) {
                throw new InvalidBlueprint(ErrorCode.INVALID_NODE, path + ".block", "Invalid block ID");
            }
            var ports = node.ports();
            if (ports.size() > DagGraph.MAX_PORTS_PER_NODE || node.relay() && !ports.isEmpty()
                    || ports.isEmpty() && node.block() == null) {
                throw new InvalidBlueprint(ErrorCode.INVALID_NODE, path + ".ports",
                        "Expected device ports or a concrete block binding, and no ports for a relay");
            }
            var unique = new HashSet<DagGraph.Port>();
            for (var port : ports) {
                if (port.node() != node.id() || !unique.add(port)) {
                    throw new InvalidBlueprint(ErrorCode.INVALID_NODE, path + ".ports", "Duplicate or misassigned port");
                }
            }
            checkMembers(node, path);
            byId.put(node.id(), node);
        }
        for (int i = 0; i < edges.size(); i++) {
            var edge = edges.get(i);
            if (!DagGraph.explicitFace(edge.fromFace()) || !DagGraph.explicitFace(edge.toFace())) {
                throw new InvalidBlueprint(ErrorCode.INVALID_EDGE, "$.edges[" + i + "]", "Expected explicit edge faces");
            }
        }
        try {
            graph(nodes, edges);
        } catch (IllegalArgumentException error) {
            throw new InvalidBlueprint(ErrorCode.INVALID_GRAPH, "$", error.getMessage());
        }
        for (int i = 0; i < edges.size(); i++) {
            var edge = edges.get(i);
            if (byId.get(edge.from()).relay() || byId.get(edge.to()).relay()
                    || edge.relay() != DagGraph.NO_RELAY && !byId.get(edge.relay()).relay()) {
                throw new InvalidBlueprint(ErrorCode.INVALID_GRAPH, "$.edges[" + i + "]", "Invalid relay or device reference");
            }
        }
    }

    private static void checkMembers(NodeSpec node, String path) {
        if (node.mode() == null || node.relay() && (node.handoff() || node.mode() != NodePolicy.DEFAULT.mode()
                || !node.members().isEmpty()) || node.members().size() >= MAX_MEMBERS_PER_NODE) {
            throw new InvalidBlueprint(ErrorCode.INVALID_NODE, path, "Invalid array or handoff policy");
        }
        int ids = 0;
        var offsets = new HashSet<BlockPos>();
        for (var member : node.members()) {
            int bit = 1 << member.id();
            if ((ids & bit) != 0 || !offsets.add(member.offset())) {
                throw new InvalidBlueprint(ErrorCode.INVALID_NODE, path + ".members", "Duplicate member ID or offset");
            }
            ids |= bit;
        }
    }

    public static boolean validBlockId(ResourceLocation block) {
        return block.toString().length() <= MAX_BLOCK_ID_LENGTH && !block.getNamespace().isEmpty() && !block.getPath().isEmpty();
    }

    static ResourceLocation canonicalId(String value, int maximum) {
        if (value == null || value.length() > maximum) return null;
        var id = ResourceLocation.tryParse(value);
        return id != null && !id.getNamespace().isEmpty() && !id.getPath().isEmpty() && value.equals(id.toString()) ? id : null;
    }

    /** Export the actual execution topology, never a projection of the visual canvas. */
    public static WorkflowBlueprint fromSnapshot(String name, Snapshot snapshot) {
        return fromViews(name, snapshot.nodes(), snapshot.edges());
    }

    static WorkflowBlueprint fromViews(String name, List<NodeView> nodeViews, List<EdgeView> edgeViews) {
        var nodes = nodeViews.stream().map(node -> new NodeSpec(node.id(), portableBlock(node.block()), node.ports(),
                node.handoff(), node.mode(), node.members().stream().filter(member -> member.id() != 0)
                        .map(member -> new MemberSpec(member.id(), member.pos().subtract(node.pos()))).toList(), node.layout())).toList();
        var edges = edgeViews.stream().map(EdgeView::logicalEdge).toList();
        return new WorkflowBlueprint(SCHEMA_VERSION, exportName(name), nodes, edges);
    }

    private static ResourceLocation portableBlock(ResourceLocation block) {
        return block != null && validBlockId(block) ? block : null;
    }

    private static String exportName(String name) {
        if (name == null) return "";
        var clean = new StringBuilder(MAX_NAME_LENGTH);
        for (int offset = 0; offset < name.length();) {
            int codePoint = name.codePointAt(offset);
            int width = Character.charCount(codePoint);
            if (clean.length() + width > MAX_NAME_LENGTH) break;
            if (!Character.isISOControl(codePoint)) clean.appendCodePoint(codePoint);
            offset += width;
        }
        return clean.toString();
    }

    public String toJson() { return GsonBlueprintBackend.stringify(WorkflowBlueprintJson.write(this), true); }
    public String toCompactJson() { return GsonBlueprintBackend.stringify(WorkflowBlueprintJson.write(this), false); }
    public JsonObject toGsonObject() { return GsonBlueprintBackend.toJsonObject(WorkflowBlueprintJson.write(this)); }
    public static DecodeResult fromJson(String json) { return decode(json); }

    public static DecodeResult decode(String json) {
        return decode(json, RegistryAccess.EMPTY);
    }

    public static DecodeResult decode(String json, HolderLookup.Provider registries) {
        if (json == null || json.isBlank() || json.length() > MAX_JSON_LENGTH) {
            return DecodeResult.failure(ErrorCode.INVALID_JSON, "$", "Empty or oversized blueprint JSON");
        }
        try {
            return WorkflowBlueprintJson.read(BlueprintJson.parse(json), registries);
        } catch (BlueprintJson.JsonSyntaxException error) {
            return DecodeResult.failure(ErrorCode.INVALID_JSON, "$", error.getMessage());
        }
    }

    public static DecodeResult fromGsonObject(JsonObject root) {
        return fromGsonObject(root, RegistryAccess.EMPTY);
    }

    public static DecodeResult fromGsonObject(JsonObject root, HolderLookup.Provider registries) {
        try {
            return WorkflowBlueprintJson.read(GsonBlueprintBackend.fromJsonObject(root), registries);
        } catch (BlueprintJson.JsonSyntaxException error) {
            return DecodeResult.failure(ErrorCode.INVALID_JSON, "$", error.getMessage());
        }
    }
}
