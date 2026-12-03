package dev.autoui.canvas.blueprint;

import dev.autoui.canvas.blueprint.WorkflowBlueprint.DecodeResult;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.ErrorCode;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.InvalidBlueprint;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.NodeSpec;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.resources.ResourceLocation;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class WorkflowBlueprintJson {
    private static final Set<String> ROOT = Set.of("schemaVersion", "name", "nodes", "edges");
    private static final Set<String> NODE = Set.of("id", "block", "ports");
    private static final Set<String> EDGE = Set.of("id", "from", "to", "allow", "enabled", "relay", "type", "fromFace", "toFace");
    private static final Set<String> PORT = Set.of("type", "face");
    private static final Set<String> SENSITIVE = Set.of(
            "pos", "position", "blockpos", "worldpos", "worldx", "worldy", "worldz", "x", "y", "z",
            "dimension", "dim", "world", "chunk", "chunkpos", "uuid", "owner", "owneruuid", "player", "playeruuid",
            "status", "state", "level", "running", "pending", "sample", "availability", "machinestate", "telemetry", "moved");

    private WorkflowBlueprintJson() {}

    static DecodeResult read(Object value) {
        try {
            var root = object(value, "$", ErrorCode.INVALID_JSON);
            int version = integer(root.get("schemaVersion"), "$.schemaVersion", ErrorCode.UNSUPPORTED_VERSION);
            if (version > 0 && version < WorkflowBlueprint.SCHEMA_VERSION) {
                return DecodeResult.failure(ErrorCode.LEGACY_VERSION, "$.schemaVersion",
                        "Blueprint version " + version + " is not supported");
            }
            if (version != WorkflowBlueprint.SCHEMA_VERSION) {
                return DecodeResult.failure(ErrorCode.UNSUPPORTED_VERSION, "$.schemaVersion",
                        "Expected schema version " + WorkflowBlueprint.SCHEMA_VERSION);
            }
            fields(root, ROOT, "$");
            String name = root.containsKey("name") ? text(root.get("name"), "$.name", ErrorCode.INVALID_NAME) : "";
            var nodes = array(root.get("nodes"), "$.nodes", WorkflowBlueprint.MAX_NODES, ErrorCode.TOO_MANY_NODES);
            var edges = array(root.get("edges"), "$.edges", WorkflowBlueprint.MAX_EDGES, ErrorCode.TOO_MANY_EDGES);
            var nodeSpecs = new ArrayList<NodeSpec>(nodes.size());
            var edgeSpecs = new ArrayList<DagGraph.Edge>(edges.size());
            for (int i = 0; i < nodes.size(); i++) nodeSpecs.add(node(nodes.get(i), "$.nodes[" + i + "]"));
            for (int i = 0; i < edges.size(); i++) edgeSpecs.add(edge(edges.get(i), "$.edges[" + i + "]"));
            return DecodeResult.success(new WorkflowBlueprint(version, name, nodeSpecs, edgeSpecs));
        } catch (InvalidBlueprint error) {
            return DecodeResult.failure(error.code, error.path, error.getMessage());
        }
    }

    private static NodeSpec node(Object value, String path) {
        var code = ErrorCode.INVALID_NODE;
        var fields = object(value, path, code);
        fields(fields, NODE, path);
        int node = integer(fields.get("id"), path + ".id", code);
        if (node < 0 || node >= WorkflowBlueprint.MAX_NODES) {
            throw new InvalidBlueprint(code, path + ".id", "Node ID out of range");
        }
        var ports = array(fields.get("ports"), path + ".ports", DagGraph.MAX_PORTS_PER_NODE, code);
        var nativePorts = new ArrayList<DagGraph.Port>(ports.size());
        for (int i = 0; i < ports.size(); i++) nativePorts.add(port(node, ports.get(i), path + ".ports[" + i + "]"));
        return new NodeSpec(node, block(fields.get("block"), path + ".block", code), nativePorts);
    }

    private static DagGraph.Edge edge(Object value, String path) {
        var code = ErrorCode.INVALID_EDGE;
        var fields = object(value, path, code);
        fields(fields, EDGE, path);
        var type = type(fields.get("type"), path + ".type", code);
        var allow = new ArrayList<String>();
        for (var rule : array(fields.get("allow"), path + ".allow", DagGraph.MAX_ALLOW, code)) {
            allow.add(text(rule, path + ".allow", code));
        }
        if (!(fields.get("enabled") instanceof Boolean enabled)) {
            throw new InvalidBlueprint(code, path + ".enabled", "Expected boolean");
        }
        int relay = fields.containsKey("relay") ? integer(fields.get("relay"), path + ".relay", code) : DagGraph.NO_RELAY;
        int id = integer(fields.get("id"), path + ".id", code);
        int from = integer(fields.get("from"), path + ".from", code);
        int to = integer(fields.get("to"), path + ".to", code);
        int fromFace = face(fields.get("fromFace"), path + ".fromFace", code);
        int toFace = face(fields.get("toFace"), path + ".toFace", code);
        try {
            return new DagGraph.Edge(id, from, to, allow, enabled, relay, type, fromFace, toFace);
        } catch (IllegalArgumentException error) {
            throw new InvalidBlueprint(code, path + ".allow", error.getMessage());
        }
    }

    private static DagGraph.Port port(int node, Object value, String path) {
        var code = ErrorCode.INVALID_NODE;
        var fields = object(value, path, code);
        fields(fields, PORT, path);
        return new DagGraph.Port(node, type(fields.get("type"), path + ".type", code),
                face(fields.get("face"), path + ".face", code));
    }

    private static ResourceLocation block(Object value, String path, ErrorCode code) {
        if (value == null) return null;
        var id = WorkflowBlueprint.canonicalId(text(value, path, code), WorkflowBlueprint.MAX_BLOCK_ID_LENGTH);
        if (id == null) throw new InvalidBlueprint(code, path, "Expected a namespaced block ID");
        return id;
    }

    private static MediaType type(Object value, String path, ErrorCode code) {
        return switch (text(value, path, code)) {
            case "item" -> MediaType.ITEM;
            case "fluid" -> MediaType.FLUID;
            case "energy" -> MediaType.ENERGY;
            default -> throw new InvalidBlueprint(code, path, "Unknown port type");
        };
    }

    private static int face(Object value, String path, ErrorCode code) {
        int face = integer(value, path, code);
        if (!DagGraph.explicitFace(face)) throw new InvalidBlueprint(code, path, "Expected an explicit block face");
        return face;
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
            if (node.block() != null) fields.put("block", node.block().toString());
            fields.put("ports", node.ports().stream().map(port -> {
                var encoded = new LinkedHashMap<String, Object>();
                encoded.put("type", port.type().name().toLowerCase(Locale.ROOT));
                encoded.put("face", port.face());
                return encoded;
            }).toList());
            return fields;
        }).toList());
        root.put("edges", blueprint.edges().stream().map(edge -> {
            var fields = new LinkedHashMap<String, Object>();
            fields.put("id", edge.id());
            fields.put("from", edge.from());
            fields.put("to", edge.to());
            fields.put("type", edge.type().name().toLowerCase(Locale.ROOT));
            fields.put("fromFace", edge.fromFace());
            fields.put("toFace", edge.toFace());
            fields.put("allow", edge.allow());
            fields.put("enabled", edge.enabled());
            if (edge.relay() != DagGraph.NO_RELAY) fields.put("relay", edge.relay());
            return fields;
        }).toList());
        return root;
    }
}
