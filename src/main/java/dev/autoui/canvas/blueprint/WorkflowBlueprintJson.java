package dev.autoui.canvas.blueprint;

import com.google.gson.stream.JsonWriter;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.DecodeResult;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.ErrorCode;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.InvalidBlueprint;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.MemberSpec;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.NodeSpec;
import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.dag.ThresholdRule;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.resources.ResourceLocation;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class WorkflowBlueprintJson {
    private static final int WAVE_25_MAX_MEMBER_ID = 15;
    private static final Set<String> ROOT = Set.of("schemaVersion", "name", "nodes", "edges");
    private static final Set<String> NODE = Set.of("id", "block", "ports", "handoff", "mode", "members", "layout");
    private static final Set<String> MEMBER = Set.of("id", "offset");
    private static final Set<String> EDGE = Set.of("id", "from", "to", "allow", "enabled", "relay", "type", "fromFace", "toFace",
            "role", "priority", "threshold", "filter");
    private static final Set<String> FILTER = Set.of("mode", "components", "selectors", "patch");
    private static final Set<String> THRESHOLD = Set.of("mode", "unit", "value");
    private static final Set<String> PORT = Set.of("type", "face", "mode");
    private static final Set<String> SENSITIVE = Set.of(
            "pos", "position", "blockpos", "worldpos", "worldx", "worldy", "worldz", "x", "y", "z",
            "dimension", "dim", "world", "chunk", "chunkpos", "uuid", "deviceid", "front", "frontface", "lost",
            "scope", "shared", "owner", "owneruuid", "player", "playeruuid",
            "status", "state", "level", "running", "pending", "sample", "availability", "machinestate", "telemetry", "moved",
            "xray", "backoff", "backoffmultiplier");

    private WorkflowBlueprintJson() {}

    static DecodeResult read(Object value, HolderLookup.Provider registries) {
        try {
            var root = object(value, "$", ErrorCode.INVALID_JSON);
            int version = integer(root.get("schemaVersion"), "$.schemaVersion", ErrorCode.UNSUPPORTED_VERSION);
            if (version > 0 && version < WorkflowBlueprint.WAVE_25_SCHEMA_VERSION) {
                return DecodeResult.failure(ErrorCode.LEGACY_VERSION, "$.schemaVersion",
                        "Blueprint version " + version + " is not supported");
            }
            if (version != WorkflowBlueprint.WAVE_25_SCHEMA_VERSION && version != WorkflowBlueprint.SCHEMA_VERSION) {
                return DecodeResult.failure(ErrorCode.UNSUPPORTED_VERSION, "$.schemaVersion",
                        "Expected schema version " + WorkflowBlueprint.WAVE_25_SCHEMA_VERSION
                                + " or " + WorkflowBlueprint.SCHEMA_VERSION);
            }
            int maxMemberId = version == WorkflowBlueprint.WAVE_25_SCHEMA_VERSION
                    ? WAVE_25_MAX_MEMBER_ID : NodePolicy.MAX_MEMBER_ID;
            fields(root, ROOT, "$");
            String name = root.containsKey("name") ? text(root.get("name"), "$.name", ErrorCode.INVALID_NAME) : "";
            var nodes = array(root.get("nodes"), "$.nodes", WorkflowBlueprint.MAX_NODES, ErrorCode.TOO_MANY_NODES);
            var edges = array(root.get("edges"), "$.edges", WorkflowBlueprint.MAX_EDGES, ErrorCode.TOO_MANY_EDGES);
            var nodeSpecs = new ArrayList<NodeSpec>(nodes.size());
            var edgeSpecs = new ArrayList<DagGraph.Edge>(edges.size());
            for (int i = 0; i < nodes.size(); i++) nodeSpecs.add(node(nodes.get(i), "$.nodes[" + i + "]", maxMemberId));
            for (int i = 0; i < edges.size(); i++) edgeSpecs.add(edge(edges.get(i), "$.edges[" + i + "]", registries));
            return DecodeResult.success(new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, name, nodeSpecs, edgeSpecs));
        } catch (InvalidBlueprint error) {
            return DecodeResult.failure(error.code, error.path, error.getMessage());
        }
    }

    private static NodeSpec node(Object value, String path, int maxMemberId) {
        var code = ErrorCode.INVALID_NODE;
        var fields = object(value, path, code);
        fields(fields, NODE, path);
        int node = integer(fields.get("id"), path + ".id", code);
        if (!DagGraph.validNodeId(node)) {
            throw new InvalidBlueprint(code, path + ".id", "Node ID out of range");
        }
        var ports = array(fields.get("ports"), path + ".ports", DagGraph.MAX_PORTS_PER_NODE, code);
        var nativePorts = new ArrayList<DagGraph.Port>(ports.size());
        for (int i = 0; i < ports.size(); i++) nativePorts.add(port(node, ports.get(i), path + ".ports[" + i + "]"));
        var handoff = fields.getOrDefault("handoff", Boolean.FALSE);
        if (!(handoff instanceof Boolean enabled)) throw new InvalidBlueprint(code, path + ".handoff", "Expected boolean");
        var mode = fields.containsKey("mode") ? enumValue(fields.get("mode"), path + ".mode", code, ParallelDispatchMode.values())
                : NodePolicy.DEFAULT.mode();
        var rawMembers = array(fields.getOrDefault("members", List.of()), path + ".members", maxMemberId, code);
        var members = new ArrayList<MemberSpec>(rawMembers.size());
        for (int i = 0; i < rawMembers.size(); i++) {
            members.add(member(rawMembers.get(i), path + ".members[" + i + "]", maxMemberId));
        }
        var layout = fields.containsKey("layout") ? layout(fields.get("layout"), path + ".layout") : null;
        return new NodeSpec(node, block(fields.get("block"), path + ".block", code), nativePorts, enabled, mode, members, layout);
    }

    private static CanvasPosition layout(Object value, String path) {
        var code = ErrorCode.INVALID_NODE;
        if (!(value instanceof List<?> coords) || coords.size() != 2) {
            throw new InvalidBlueprint(code, path, "Expected two canvas coordinates");
        }
        int x = integer(coords.get(0), path + "[0]", code);
        int y = integer(coords.get(1), path + "[1]", code);
        try {
            return new CanvasPosition(x, y);
        } catch (IllegalArgumentException error) {
            throw new InvalidBlueprint(code, path, error.getMessage());
        }
    }

    private static MemberSpec member(Object value, String path, int maxMemberId) {
        var code = ErrorCode.INVALID_NODE;
        var fields = object(value, path, code);
        fields(fields, MEMBER, path);
        int id = integer(fields.get("id"), path + ".id", code);
        if (id <= 0 || id > maxMemberId) throw new InvalidBlueprint(code, path + ".id", "Member ID out of range");
        if (!(fields.get("offset") instanceof List<?> offset) || offset.size() != 3) {
            throw new InvalidBlueprint(code, path + ".offset", "Expected three relative coordinates");
        }
        int x = integer(offset.get(0), path + ".offset[0]", code);
        int y = integer(offset.get(1), path + ".offset[1]", code);
        int z = integer(offset.get(2), path + ".offset[2]", code);
        try {
            return new MemberSpec(id, new BlockPos(x, y, z));
        } catch (IllegalArgumentException error) {
            throw new InvalidBlueprint(code, path, error.getMessage());
        }
    }

    private static DagGraph.Edge edge(Object value, String path, HolderLookup.Provider registries) {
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
        var role = enumValue(fields.get("role"), path + ".role", code, EdgeRole.values());
        int priority = integer(fields.get("priority"), path + ".priority", code);
        if (priority < 0 || priority > DagGraph.MAX_PRIORITY) {
            throw new InvalidBlueprint(code, path + ".priority", "Priority out of range");
        }
        var threshold = threshold(fields.get("threshold"), path + ".threshold");
        var filter = fields.containsKey("filter") ? filter(fields.get("filter"), path + ".filter", type, registries) : EdgeFilter.NONE;
        try {
            return new DagGraph.Edge(id, from, to, allow, enabled, relay, type, fromFace, toFace, role, priority, threshold, filter);
        } catch (IllegalArgumentException error) {
            throw new InvalidBlueprint(code, path + (filter.isEmpty() ? ".allow" : ".filter"), error.getMessage());
        }
    }

    private static EdgeFilter filter(Object value, String path, MediaType type, HolderLookup.Provider registries) {
        var code = ErrorCode.INVALID_EDGE;
        var fields = object(value, path, code);
        fields(fields, FILTER, path);
        var mode = enumValue(fields.get("mode"), path + ".mode", code, EdgeFilter.Mode.values());
        var components = enumValue(fields.get("components"), path + ".components", code, EdgeFilter.ComponentMode.values());
        var selectors = new ArrayList<String>();
        for (var selector : array(fields.get("selectors"), path + ".selectors", DagGraph.MAX_ALLOW, code)) {
            selectors.add(text(selector, path + ".selectors", code));
        }
        String patch = fields.containsKey("patch") ? text(fields.get("patch"), path + ".patch", code) : "";
        try {
            if (selectors.isEmpty()) throw new IllegalArgumentException("Expected at least one filter selector");
            return EdgeFilter.decode(type, new EdgeFilter.Selection(mode, components, selectors), patch, registries);
        } catch (IllegalArgumentException error) {
            throw new InvalidBlueprint(code, path, error.getMessage());
        }
    }

    private static ThresholdRule threshold(Object value, String path) {
        var code = ErrorCode.INVALID_EDGE;
        var fields = object(value, path, code);
        fields(fields, THRESHOLD, path);
        var mode = enumValue(fields.get("mode"), path + ".mode", code, ThresholdRule.Mode.values());
        var unit = enumValue(fields.get("unit"), path + ".unit", code, ThresholdRule.Unit.values());
        int amount = integer(fields.get("value"), path + ".value", code);
        try {
            return new ThresholdRule(mode, unit, amount);
        } catch (IllegalArgumentException error) {
            throw new InvalidBlueprint(code, path, error.getMessage());
        }
    }

    private static DagGraph.Port port(int node, Object value, String path) {
        var code = ErrorCode.INVALID_NODE;
        var fields = object(value, path, code);
        fields(fields, PORT, path);
        int mode = integer(fields.get("mode"), path + ".mode", code);
        if (mode < DagGraph.Port.INPUT || mode > DagGraph.Port.BOTH) {
            throw new InvalidBlueprint(code, path + ".mode", "Expected an input, output or bidirectional port");
        }
        return new DagGraph.Port(node, type(fields.get("type"), path + ".type", code),
                face(fields.get("face"), path + ".face", code), mode);
    }

    private static ResourceLocation block(Object value, String path, ErrorCode code) {
        if (value == null) return null;
        var id = WorkflowBlueprint.canonicalId(text(value, path, code), WorkflowBlueprint.MAX_BLOCK_ID_LENGTH);
        if (id == null) throw new InvalidBlueprint(code, path, "Expected a namespaced block ID");
        return id;
    }

    private static MediaType type(Object value, String path, ErrorCode code) {
        return enumValue(value, path, code, MediaType.values());
    }

    private static <E extends Enum<E>> E enumValue(Object value, String path, ErrorCode code, E[] constants) {
        var name = text(value, path, code);
        for (var constant : constants) {
            if (constant.name().toLowerCase(Locale.ROOT).equals(name)) return constant;
        }
        throw new InvalidBlueprint(code, path, "Unrecognized field value");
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
            var fieldPath = path + "." + (key.length() <= 48 ? key : key.substring(0, 48) + "...");
            if (SENSITIVE.contains(normalized)) {
                throw new InvalidBlueprint(ErrorCode.SENSITIVE_FIELD_FORBIDDEN, fieldPath,
                        "World bindings and runtime observations are not portable");
            }
            throw new InvalidBlueprint(ErrorCode.UNKNOWN_FIELD, fieldPath, "Unexpected blueprint field");
        }
    }

    static void write(WorkflowBlueprint blueprint, JsonWriter output) throws IOException {
        output.beginObject();
        output.name("schemaVersion").value(blueprint.schemaVersion());
        output.name("name").value(blueprint.name());
        output.name("nodes").beginArray();
        for (var node : blueprint.nodes()) writeNode(output, node);
        output.endArray();
        output.name("edges").beginArray();
        for (var edge : blueprint.edges()) writeEdge(output, edge);
        output.endArray().endObject();
    }

    private static void writeNode(JsonWriter output, NodeSpec node) throws IOException {
        output.beginObject().name("id").value(node.id());
        if (node.block() != null) output.name("block").value(node.block().toString());
        if (node.layout() != null) output.name("layout").beginArray().value(node.layout().x()).value(node.layout().y()).endArray();
        output.name("ports").beginArray();
        for (var port : node.ports()) {
            output.beginObject().name("type").value(code(port.type()));
            output.name("face").value(port.face());
            output.name("mode").value(port.mode()).endObject();
        }
        output.endArray();
        if (node.handoff()) output.name("handoff").value(true);
        if (node.mode() != NodePolicy.DEFAULT.mode()) output.name("mode").value(code(node.mode()));
        if (!node.members().isEmpty()) {
            output.name("members").beginArray();
            for (var member : node.members()) {
                var offset = member.offset();
                output.beginObject().name("id").value(member.id());
                output.name("offset").beginArray().value(offset.getX()).value(offset.getY()).value(offset.getZ()).endArray();
                output.endObject();
            }
            output.endArray();
        }
        output.endObject();
    }

    private static void writeEdge(JsonWriter output, DagGraph.Edge edge) throws IOException {
        output.beginObject().name("id").value(edge.id());
        output.name("from").value(edge.from());
        output.name("to").value(edge.to());
        output.name("type").value(code(edge.type()));
        output.name("fromFace").value(edge.fromFace());
        output.name("toFace").value(edge.toFace());
        output.name("allow").beginArray();
        for (var rule : edge.allow()) output.value(rule);
        output.endArray();
        if (!edge.filter().isEmpty()) writeFilter(output, edge.filter());
        output.name("enabled").value(edge.enabled());
        if (edge.relay() != DagGraph.NO_RELAY) output.name("relay").value(edge.relay());
        output.name("role").value(code(edge.role()));
        output.name("priority").value(edge.priority());
        output.name("threshold").beginObject().name("mode").value(code(edge.threshold().mode()));
        output.name("unit").value(code(edge.threshold().unit()));
        output.name("value").value(edge.threshold().value()).endObject().endObject();
    }

    private static void writeFilter(JsonWriter output, EdgeFilter filter) throws IOException {
        var selection = filter.selection();
        output.name("filter").beginObject().name("mode").value(code(selection.mode()));
        output.name("components").value(code(selection.components()));
        output.name("selectors").beginArray();
        for (var selector : selection.selectors()) output.value(selector);
        output.endArray();
        if (selection.isExact()) output.name("patch").value(filter.encodedComponents());
        output.endObject();
    }

    private static String code(Enum<?> value) { return value.name().toLowerCase(Locale.ROOT); }
}
