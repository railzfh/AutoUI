package dev.autoui.canvas.blueprint;

import dev.autoui.canvas.blueprint.WorkflowBlueprint.DecodeResult;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.ErrorCode;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.InvalidBlueprint;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.MediaPort;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.MediaSpec;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.NodeSpec;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.media.MediaLinkSpec.FluidFilter;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class WorkflowBlueprintJson {
    private static final Set<String> ROOT = Set.of("schemaVersion", "name", "nodes", "edges", "media");
    private static final Set<String> NODE = Set.of("id", "block", "input", "output");
    private static final Set<String> EDGE = Set.of("id", "from", "to", "allow", "enabled", "relay");
    private static final Set<String> MEDIA = Set.of("kind", "source", "target", "budget", "filter");
    private static final Set<String> PORT = Set.of("device", "block", "side");
    private static final Set<String> SENSITIVE = Set.of(
            "pos", "position", "blockpos", "worldpos", "worldx", "worldy", "worldz", "x", "y", "z",
            "dimension", "dim", "world", "chunk", "chunkpos", "uuid", "owner", "owneruuid", "player", "playeruuid",
            "status", "state", "level", "running", "pending", "sample", "availability", "machinestate", "telemetry", "moved");

    private WorkflowBlueprintJson() {}

    static DecodeResult read(Object value) {
        try {
            var root = object(value, "$", ErrorCode.INVALID_JSON);
            int version = integer(root.get("schemaVersion"), "$.schemaVersion", ErrorCode.UNSUPPORTED_VERSION);
            if (version == 1) {
                return DecodeResult.failure(ErrorCode.LEGACY_VERSION, "$.schemaVersion", "Blueprint version 1 is not supported");
            }
            if (version != WorkflowBlueprint.SCHEMA_VERSION) {
                return DecodeResult.failure(ErrorCode.UNSUPPORTED_VERSION, "$.schemaVersion",
                        "Expected schema version " + WorkflowBlueprint.SCHEMA_VERSION);
            }
            fields(root, ROOT, "$");
            String name = root.containsKey("name") ? text(root.get("name"), "$.name", ErrorCode.INVALID_NAME) : "";
            var nodes = array(root.get("nodes"), "$.nodes", WorkflowBlueprint.MAX_NODES, ErrorCode.TOO_MANY_NODES);
            var edges = array(root.get("edges"), "$.edges", WorkflowBlueprint.MAX_EDGES, ErrorCode.TOO_MANY_EDGES);
            var media = root.containsKey("media")
                    ? array(root.get("media"), "$.media", WorkflowBlueprint.MAX_MEDIA_LINKS, ErrorCode.INVALID_MEDIA) : List.of();
            var nodeSpecs = new ArrayList<NodeSpec>(nodes.size());
            var edgeSpecs = new ArrayList<DagGraph.Edge>(edges.size());
            var mediaSpecs = new ArrayList<MediaSpec>(media.size());
            for (int i = 0; i < nodes.size(); i++) nodeSpecs.add(node(nodes.get(i), "$.nodes[" + i + "]"));
            for (int i = 0; i < edges.size(); i++) edgeSpecs.add(edge(edges.get(i), "$.edges[" + i + "]"));
            for (int i = 0; i < media.size(); i++) mediaSpecs.add(media(media.get(i), "$.media[" + i + "]"));
            return DecodeResult.success(new WorkflowBlueprint(version, name, nodeSpecs, edgeSpecs, mediaSpecs));
        } catch (InvalidBlueprint error) {
            return DecodeResult.failure(error.code, error.path, error.getMessage());
        }
    }

    private static NodeSpec node(Object value, String path) {
        var code = ErrorCode.INVALID_NODE;
        var fields = object(value, path, code);
        fields(fields, NODE, path);
        return new NodeSpec(integer(fields.get("id"), path + ".id", code), block(fields.get("block"), path + ".block", code),
                side(fields.get("input"), path + ".input", code), side(fields.get("output"), path + ".output", code));
    }

    private static DagGraph.Edge edge(Object value, String path) {
        var code = ErrorCode.INVALID_EDGE;
        var fields = object(value, path, code);
        fields(fields, EDGE, path);
        var allow = new ArrayList<String>();
        for (var item : array(fields.get("allow"), path + ".allow", DagGraph.MAX_ALLOW, code)) {
            var id = text(item, path + ".allow", code);
            if (WorkflowBlueprint.canonicalId(id, DagGraph.MAX_ITEM_ID_LENGTH) == null) {
                throw new InvalidBlueprint(code, path + ".allow", "Expected an exact item ID");
            }
            allow.add(id);
        }
        if (!(fields.get("enabled") instanceof Boolean enabled)) {
            throw new InvalidBlueprint(code, path + ".enabled", "Expected boolean");
        }
        int relay = fields.containsKey("relay") ? integer(fields.get("relay"), path + ".relay", code) : DagGraph.NO_RELAY;
        return new DagGraph.Edge(integer(fields.get("id"), path + ".id", code), integer(fields.get("from"), path + ".from", code),
                integer(fields.get("to"), path + ".to", code), allow, enabled, relay);
    }

    private static MediaSpec media(Object value, String path) {
        var code = ErrorCode.INVALID_MEDIA;
        var fields = object(value, path, code);
        fields(fields, MEDIA, path);
        var kind = switch (text(fields.get("kind"), path + ".kind", code)) {
            case "energy" -> MediaKind.ENERGY;
            case "fluid" -> MediaKind.FLUID;
            default -> throw new InvalidBlueprint(code, path + ".kind", "Unknown media kind");
        };
        FluidFilter filter = null;
        if (fields.containsKey("filter")) {
            String rule = text(fields.get("filter"), path + ".filter", code);
            try {
                filter = new FluidFilter(rule);
            } catch (IllegalArgumentException error) {
                throw new InvalidBlueprint(code, path + ".filter", error.getMessage());
            }
        }
        return new MediaSpec(kind, port(fields.get("source"), path + ".source"), port(fields.get("target"), path + ".target"),
                integer(fields.get("budget"), path + ".budget", code), filter);
    }

    private static MediaPort port(Object value, String path) {
        if (value == null) return null;
        var code = ErrorCode.INVALID_MEDIA;
        var fields = object(value, path, code);
        fields(fields, PORT, path);
        return new MediaPort(integer(fields.get("device"), path + ".device", code),
                block(fields.get("block"), path + ".block", code), side(fields.get("side"), path + ".side", code));
    }

    private static ResourceLocation block(Object value, String path, ErrorCode code) {
        if (value == null) return null;
        var id = WorkflowBlueprint.canonicalId(text(value, path, code), WorkflowBlueprint.MAX_BLOCK_ID_LENGTH);
        if (id == null) throw new InvalidBlueprint(code, path, "Expected a namespaced block ID");
        return id;
    }

    private static Direction side(Object value, String path, ErrorCode code) {
        if (value == null) return null;
        String name = text(value, path, code);
        for (var side : Direction.values()) {
            if (side.getName().equals(name)) return side;
        }
        throw new InvalidBlueprint(code, path, "Expected a block face");
    }

    private static String text(Object value, String path, ErrorCode code) {
        if (value instanceof String text) return text;
        throw new InvalidBlueprint(code, path, "Expected string");
    }

    private static int integer(Object value, String path, ErrorCode code) {
        if (value instanceof BigDecimal decimal) {
            try {
                return decimal.intValueExact();
            } catch (ArithmeticException ignored) {
                // Reject fractional or out-of-range values without narrowing.
            }
        }
        throw new InvalidBlueprint(code, path, "Expected integer");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value, String path, ErrorCode code) {
        if (value instanceof Map<?, ?> map) return (Map<String, Object>) map;
        throw new InvalidBlueprint(code, path, "Expected object");
    }

    private static List<?> array(Object value, String path, int max, ErrorCode limitError) {
        if (!(value instanceof List<?> list)) throw new InvalidBlueprint(ErrorCode.INVALID_JSON, path, "Expected array");
        if (list.size() > max) throw new InvalidBlueprint(limitError, path, "Array exceeds limit " + max);
        return list;
    }

    private static void fields(Map<String, Object> object, Set<String> allowed, String path) {
        for (String key : object.keySet()) {
            if (allowed.contains(key)) continue;
            var normalized = key.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "").replace(".", "");
            if (SENSITIVE.contains(normalized)) {
                throw new InvalidBlueprint(ErrorCode.SENSITIVE_FIELD_FORBIDDEN, path + "." + key,
                        "World bindings and runtime observations are not portable");
            }
            throw new InvalidBlueprint(ErrorCode.UNKNOWN_FIELD, path + "." + key, "Unexpected blueprint field");
        }
    }

    static Map<String, Object> write(WorkflowBlueprint blueprint) {
        var root = new LinkedHashMap<String, Object>();
        root.put("schemaVersion", blueprint.schemaVersion());
        root.put("name", blueprint.name());
        root.put("nodes", blueprint.nodes().stream().map(node -> {
            var fields = new LinkedHashMap<String, Object>();
            fields.put("id", node.id());
            putBlock(fields, node.block());
            putSide(fields, "input", node.input());
            putSide(fields, "output", node.output());
            return fields;
        }).toList());
        root.put("edges", blueprint.edges().stream().map(edge -> {
            var fields = new LinkedHashMap<String, Object>();
            fields.put("id", edge.id());
            fields.put("from", edge.from());
            fields.put("to", edge.to());
            fields.put("allow", edge.allow());
            fields.put("enabled", edge.enabled());
            if (edge.relay() != DagGraph.NO_RELAY) fields.put("relay", edge.relay());
            return fields;
        }).toList());
        root.put("media", blueprint.media().stream().map(link -> {
            var fields = new LinkedHashMap<String, Object>();
            fields.put("kind", link.kind().name().toLowerCase(Locale.ROOT));
            if (link.source() != null) fields.put("source", writePort(link.source()));
            if (link.target() != null) fields.put("target", writePort(link.target()));
            fields.put("budget", link.budget());
            if (link.filter() != null) fields.put("filter", link.filter().rule());
            return fields;
        }).toList());
        return root;
    }

    private static Map<String, Object> writePort(MediaPort port) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("device", port.device());
        putBlock(fields, port.block());
        putSide(fields, "side", port.side());
        return fields;
    }

    private static void putBlock(Map<String, Object> fields, ResourceLocation block) {
        if (block != null) fields.put("block", block.toString());
    }

    private static void putSide(Map<String, Object> fields, String key, Direction side) {
        if (side != null) fields.put(key, side.getName());
    }
}
