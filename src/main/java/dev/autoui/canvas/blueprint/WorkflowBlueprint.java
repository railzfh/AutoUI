package dev.autoui.canvas.blueprint;

import com.google.gson.JsonObject;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.media.MediaLinkSpec.FluidFilter;
import dev.autoui.logistics.media.MediaSnapshot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** A portable item DAG and its optional fluid and FE links. Device IDs are local to the blueprint. */
public record WorkflowBlueprint(int schemaVersion, String name, List<NodeSpec> nodes,
                                List<DagGraph.Edge> edges, List<MediaSpec> media) {
    public static final int SCHEMA_VERSION = 2;
    public static final int MAX_NODES = DagGraph.MAX_NODES;
    public static final int MAX_EDGES = DagGraph.MAX_EDGES;
    public static final int MAX_JSON_LENGTH = 256 * 1024;
    public static final int MAX_NAME_LENGTH = 64;
    public static final int MAX_BLOCK_ID_LENGTH = 256;
    public static final int MAX_MEDIA_LINKS = MediaKind.values().length;
    public static final int MAX_BINDINGS = MAX_NODES + MAX_MEDIA_LINKS * 2;
    public static final ResourceLocation RELAY_BLOCK = ResourceLocation.fromNamespaceAndPath("autoui", "stock_relay");

    /** Block IDs are preferences except for relay nodes; a missing face asks the server to choose one. */
    public record NodeSpec(int id, ResourceLocation block, Direction input, Direction output) {
        public boolean relay() { return RELAY_BLOCK.equals(block); }
    }

    /** IDs below MAX_NODES reference an item-graph node; higher IDs are standalone media devices. */
    public record MediaPort(int device, ResourceLocation block, Direction side) {}

    public record MediaSpec(MediaKind kind, MediaPort source, MediaPort target, int budget, FluidFilter filter) {}

    public enum ErrorCode {
        INVALID_JSON, LEGACY_VERSION, UNSUPPORTED_VERSION, INVALID_NAME, TOO_MANY_NODES, TOO_MANY_EDGES,
        INVALID_NODE, INVALID_EDGE, INVALID_GRAPH, INVALID_MEDIA, SENSITIVE_FIELD_FORBIDDEN, UNKNOWN_FIELD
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
        if (media.size() > MAX_MEDIA_LINKS) throw new InvalidBlueprint(ErrorCode.INVALID_MEDIA, "$.media", "Too many media links");
        nodes = List.copyOf(nodes);
        edges = List.copyOf(edges);
        media = List.copyOf(media);
        checkTopology(nodes, edges, media);
    }

    public DagGraph graph() { return new DagGraph(nodes.stream().map(NodeSpec::id).toList(), edges); }

    private static void checkTopology(List<NodeSpec> nodes, List<DagGraph.Edge> edges, List<MediaSpec> media) {
        try {
            new DagGraph(nodes.stream().map(NodeSpec::id).toList(), edges);
        } catch (IllegalArgumentException error) {
            throw new InvalidBlueprint(ErrorCode.INVALID_GRAPH, "$", error.getMessage());
        }
        var byId = new HashMap<Integer, NodeSpec>();
        for (int i = 0; i < nodes.size(); i++) {
            var node = nodes.get(i);
            if (node.block() != null && !validBlockId(node.block())) {
                throw new InvalidBlueprint(ErrorCode.INVALID_NODE, "$.nodes[" + i + "].block", "Invalid block ID");
            }
            byId.put(node.id(), node);
        }
        for (int i = 0; i < edges.size(); i++) {
            var edge = edges.get(i);
            var path = "$.edges[" + i + "]";
            if (byId.get(edge.from()).relay() || byId.get(edge.to()).relay()
                    || edge.relay() != DagGraph.NO_RELAY && !byId.get(edge.relay()).relay()) {
                throw new InvalidBlueprint(ErrorCode.INVALID_GRAPH, path, "Invalid relay or item device reference");
            }
            for (var item : edge.allow()) {
                if (canonicalId(item, DagGraph.MAX_ITEM_ID_LENGTH) == null) {
                    throw new InvalidBlueprint(ErrorCode.INVALID_EDGE, path + ".allow", "Expected an exact item ID");
                }
            }
        }
        var kinds = EnumSet.noneOf(MediaKind.class);
        var hints = new HashMap<Integer, ResourceLocation>();
        for (int i = 0; i < media.size(); i++) {
            var link = media.get(i);
            var path = "$.media[" + i + "]";
            if (link.kind() == null || !kinds.add(link.kind()) || link.budget() != link.kind().clampBudget(link.budget())
                    || link.kind() == MediaKind.ENERGY && link.filter() != null) {
                throw new InvalidBlueprint(ErrorCode.INVALID_MEDIA, path, "Invalid or repeated media link");
            }
            checkMediaPort(link.source(), path + ".source", byId, hints);
            checkMediaPort(link.target(), path + ".target", byId, hints);
            if (link.source() != null && link.target() != null && link.source().device() == link.target().device()) {
                throw new InvalidBlueprint(ErrorCode.INVALID_MEDIA, path, "Media endpoints must use different devices");
            }
        }
    }

    private static void checkMediaPort(MediaPort port, String path, Map<Integer, NodeSpec> nodes,
                                       Map<Integer, ResourceLocation> hints) {
        if (port == null) return;
        int id = port.device();
        var n = nodes.get(id);
        if (id < 0 || id >= MAX_BINDINGS || id < MAX_NODES && (n == null || n.relay() || port.block() != null)) {
            throw new InvalidBlueprint(ErrorCode.INVALID_MEDIA, path + ".device", "Invalid media device reference");
        }
        var block = port.block();
        if (block != null) {
            var previous = hints.putIfAbsent(id, block);
            if (!validBlockId(block) || RELAY_BLOCK.equals(block) || previous != null && !block.equals(previous)) {
                throw new InvalidBlueprint(ErrorCode.INVALID_MEDIA, path + ".block", "Invalid or conflicting block ID");
            }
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
        return fromViews(name, snapshot.nodes(), snapshot.edges(), snapshot.media());
    }

    static WorkflowBlueprint fromViews(String name, List<NodeView> nodeViews, List<EdgeView> edgeViews, MediaSnapshot snapshot) {
        var devices = new HashMap<BlockPos, Integer>();
        var nodes = new ArrayList<NodeSpec>(nodeViews.size());
        for (var node : nodeViews) {
            if (node.pos() != null) devices.put(node.pos(), node.id());
            nodes.add(new NodeSpec(node.id(), portableBlock(node.block()), node.input(), node.output()));
        }
        var edges = edgeViews.stream().map(edge -> new DagGraph.Edge(edge.id(), edge.from(), edge.to(),
                edge.allow(), edge.enabled(), edge.relay())).toList();
        var media = new ArrayList<MediaSpec>(MAX_MEDIA_LINKS);
        var hints = new HashMap<Integer, ResourceLocation>();
        for (var kind : MediaKind.values()) {
            var link = snapshot.link(kind);
            if (!link.configured() && link.budget() == kind.defaultBudget()) continue;
            media.add(new MediaSpec(kind, exportPort(link.source(), devices, hints), exportPort(link.target(), devices, hints),
                    link.budget(), link.filter()));
        }
        return new WorkflowBlueprint(SCHEMA_VERSION, exportName(name), nodes, edges, media);
    }

    private static MediaPort exportPort(MediaSnapshot.Port port, Map<BlockPos, Integer> devices,
                                        Map<Integer, ResourceLocation> hints) {
        if (!port.bound()) return null;
        var endpoint = port.endpoint();
        int device = devices.computeIfAbsent(new BlockPos(endpoint.x(), endpoint.y(), endpoint.z()), ignored -> {
            for (int id = MAX_NODES; id < MAX_BINDINGS; id++) if (!devices.containsValue(id)) return id;
            throw new IllegalArgumentException("Too many media bindings");
        });
        if (device >= MAX_NODES && portableBlock(port.blockId()) != null) hints.putIfAbsent(device, port.blockId());
        return new MediaPort(device, hints.get(device), Direction.valueOf(endpoint.side().name()));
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
        if (json == null || json.isBlank() || json.length() > MAX_JSON_LENGTH) {
            return DecodeResult.failure(ErrorCode.INVALID_JSON, "$", "Empty or oversized blueprint JSON");
        }
        try {
            return WorkflowBlueprintJson.read(BlueprintJson.parse(json));
        } catch (BlueprintJson.JsonSyntaxException error) {
            return DecodeResult.failure(ErrorCode.INVALID_JSON, "$", error.getMessage());
        }
    }

    public static DecodeResult fromGsonObject(JsonObject root) {
        try {
            return WorkflowBlueprintJson.read(GsonBlueprintBackend.fromJsonObject(root));
        } catch (BlueprintJson.JsonSyntaxException error) {
            return DecodeResult.failure(ErrorCode.INVALID_JSON, "$", error.getMessage());
        }
    }
}
