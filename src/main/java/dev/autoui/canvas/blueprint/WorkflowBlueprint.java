package dev.autoui.canvas.blueprint;

import com.google.gson.JsonObject;
import dev.autoui.canvas.CanvasModel;
import dev.autoui.canvas.CanvasModel.Kind;
import dev.autoui.canvas.CanvasModel.Port;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Sanitized, shareable ComfyUI-style workflow blueprint JSON codec for {@link CanvasModel}.
 * <p>
 * Blueprints intentionally contain only logical graph topology, canvas coordinates, and declarative
 * node parameters. World coordinates, dimensions, player UUIDs, and runtime telemetry/state are
 * never exported and are rejected on import.
 */
public record WorkflowBlueprint(
        int schemaVersion,
        String name,
        List<NodeSpec> nodes,
        List<EdgeSpec> edges
) {
    public static final int SCHEMA_VERSION = 1;
    public static final int MAX_NODES = 128;
    public static final int MAX_EDGES = 256;
    public static final int MAX_JSON_LENGTH = 256 * 1024;
    public static final int MAX_NAME_LENGTH = 64;
    public static final int MAX_PARAMS_PER_NODE = 16;
    public static final int MAX_PARAM_VALUE_LENGTH = 512;
    public static final int MAX_COORDINATE = 50_000;

    private static final Pattern NODE_ID_PATTERN = Pattern.compile("[a-zA-Z0-9_-]{1,32}");
    private static final Pattern PARAM_KEY_PATTERN = Pattern.compile("[a-z0-9_.-]{1,32}");

    /**
     * Normalized keys (lowercase, stripped of {@code _}, {@code -}, {@code .}) forbidden anywhere
     * in a blueprint because they represent world-bound bindings, identity, or live runtime state.
     */
    private static final Set<String> FORBIDDEN_SENSITIVE_KEYS = Set.of(
            "pos", "blockpos", "worldpos", "worldx", "worldy", "worldz",
            "dimension", "dim", "world", "chunk", "chunkpos",
            "uuid", "owner", "owneruuid", "player", "playeruuid",
            "status", "level", "running", "pending", "sample",
            "availability", "machinestate", "energy", "fluid", "telemetry"
    );

    public record NodeSpec(String id, Kind kind, double x, double y, Map<String, String> params) {
        public NodeSpec {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(kind, "kind");
            params = params == null || params.isEmpty()
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(params));
        }

        public NodeSpec(String id, Kind kind, double x, double y) {
            this(id, kind, x, y, Map.of());
        }
    }

    public record EdgeSpec(String fromNode, String fromPort, String toNode, String toPort) {
        public EdgeSpec {
            Objects.requireNonNull(fromNode, "fromNode");
            Objects.requireNonNull(fromPort, "fromPort");
            Objects.requireNonNull(toNode, "toNode");
            Objects.requireNonNull(toPort, "toPort");
        }
    }

    public enum ErrorCode {
        INVALID_JSON,
        UNSUPPORTED_VERSION,
        INVALID_NAME,
        TOO_MANY_NODES,
        TOO_MANY_EDGES,
        INVALID_NODE_ID,
        DUPLICATE_NODE_ID,
        UNKNOWN_NODE_KIND,
        INVALID_COORDINATE,
        INVALID_PARAM,
        SENSITIVE_FIELD_FORBIDDEN,
        UNKNOWN_NODE_REF,
        SELF_LOOP,
        INVALID_PORT,
        WRONG_PORT_DIRECTION,
        PORT_TYPE_MISMATCH,
        DUPLICATE_EDGE,
        INPUT_PORT_OCCUPIED
    }

    public record ValidationError(ErrorCode code, String path, String message) {
        public ValidationError {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(message, "message");
        }
    }

    public record DecodeResult(WorkflowBlueprint blueprint, List<ValidationError> errors) {
        public DecodeResult {
            errors = List.copyOf(errors);
        }

        public boolean isSuccess() {
            return blueprint != null && errors.isEmpty();
        }

        public Optional<WorkflowBlueprint> blueprintOptional() {
            return isSuccess() ? Optional.of(blueprint) : Optional.empty();
        }

        public Optional<ValidationError> firstError() {
            return errors.isEmpty() ? Optional.empty() : Optional.of(errors.getFirst());
        }

        static DecodeResult ok(WorkflowBlueprint blueprint) {
            return new DecodeResult(Objects.requireNonNull(blueprint), List.of());
        }

        static DecodeResult fail(ValidationError error) {
            return new DecodeResult(null, List.of(error));
        }

        static DecodeResult fail(List<ValidationError> errors) {
            return new DecodeResult(null, errors);
        }
    }

    public record CanvasImport(
            CanvasModel model,
            Map<String, Integer> logicalToCanvasId,
            Map<Integer, Map<String, String>> nodeParams
    ) {}

    public WorkflowBlueprint {
        name = sanitizeName(name);
        nodes = List.copyOf(Objects.requireNonNull(nodes, "nodes"));
        edges = List.copyOf(Objects.requireNonNull(edges, "edges"));
    }

    /**
     * Exports a sanitized blueprint from a live {@link CanvasModel}, stripping runtime status,
     * levels, and sample flags.
     */
    public static WorkflowBlueprint fromCanvas(String name, CanvasModel model) {
        return fromCanvas(name, model, Map.of());
    }

    /**
     * Exports a sanitized blueprint from a live {@link CanvasModel} with optional per-node
     * declarative parameters (such as threshold, compare mode, or filter rules).
     */
    public static WorkflowBlueprint fromCanvas(
            String name, CanvasModel model, Map<Integer, Map<String, String>> nodeParams) {
        Objects.requireNonNull(model, "model");
        var paramsById = nodeParams == null ? Map.<Integer, Map<String, String>>of() : nodeParams;
        var logicalIds = new HashMap<Integer, String>();
        var nodeSpecs = new ArrayList<NodeSpec>(model.nodes().size());
        for (var node : model.nodes()) {
            String logicalId = "n" + node.id();
            logicalIds.put(node.id(), logicalId);
            var cleanParams = sanitizeExportParams(paramsById.get(node.id()));
            double x = validCoordinate(node.x()) ? node.x() : 0.0;
            double y = validCoordinate(node.y()) ? node.y() : 0.0;
            nodeSpecs.add(new NodeSpec(logicalId, node.kind(), x, y, cleanParams));
        }
        var edgeSpecs = new ArrayList<EdgeSpec>(model.edges().size());
        for (var edge : model.edges()) {
            String fromId = logicalIds.get(edge.from().nodeId());
            String toId = logicalIds.get(edge.to().nodeId());
            if (fromId != null && toId != null) {
                edgeSpecs.add(new EdgeSpec(fromId, edge.from().portId(), toId, edge.to().portId()));
            }
        }
        return new WorkflowBlueprint(SCHEMA_VERSION, name, nodeSpecs, edgeSpecs);
    }

    /**
     * Materializes this blueprint into a fresh {@link CanvasModel} with all runtime states reset
     * to {@link CanvasModel.Status#IDLE}.
     */
    public CanvasModel toCanvas() {
        return toCanvasWithMapping().model();
    }

    /**
     * Materializes this blueprint into a fresh {@link CanvasModel} and returns the mapping from
     * logical node IDs to assigned canvas node IDs along with preserved node parameters.
     */
    public CanvasImport toCanvasWithMapping() {
        var model = new CanvasModel();
        var logicalToNode = new LinkedHashMap<String, CanvasModel.Node>(nodes.size());
        var logicalToId = new LinkedHashMap<String, Integer>(nodes.size());
        var restoredParams = new LinkedHashMap<Integer, Map<String, String>>();
        for (var spec : nodes) {
            var added = model.add(spec.kind(), spec.x(), spec.y());
            logicalToNode.put(spec.id(), added);
            logicalToId.put(spec.id(), added.id());
            if (!spec.params().isEmpty()) {
                restoredParams.put(added.id(), spec.params());
            }
        }
        for (var edge : edges) {
            var from = logicalToNode.get(edge.fromNode());
            var to = logicalToNode.get(edge.toNode());
            if (from != null && to != null) {
                model.connect(from.port(edge.fromPort()), to.port(edge.toPort()));
            }
        }
        return new CanvasImport(
                model,
                Collections.unmodifiableMap(logicalToId),
                Collections.unmodifiableMap(restoredParams)
        );
    }

    /**
     * Serializes this blueprint to formatted JSON (using NeoForge's built-in Gson when available).
     */
    public String toJson() {
        return BlueprintJson.stringify(toJsonMap(), true);
    }

    /**
     * Serializes this blueprint to compact single-line JSON suitable for clipboard sharing.
     */
    public String toCompactJson() {
        return BlueprintJson.stringify(toJsonMap(), false);
    }

    /**
     * Converts this blueprint directly to a NeoForge Gson {@link JsonObject}.
     */
    public JsonObject toGsonObject() {
        return GsonBlueprintBackend.toJsonObject(toJsonMap());
    }

    /**
     * Parses and validates a blueprint directly from a NeoForge Gson {@link JsonObject}.
     */
    public static DecodeResult fromGsonObject(JsonObject root) {
        if (root == null) {
            return DecodeResult.fail(new ValidationError(ErrorCode.INVALID_JSON, "$", "Blueprint object is null"));
        }
        try {
            return fromParsedRoot(GsonBlueprintBackend.fromJsonObject(root));
        } catch (BlueprintJson.JsonSyntaxException ex) {
            return DecodeResult.fail(new ValidationError(ErrorCode.INVALID_JSON, "$", ex.getMessage()));
        }
    }

    private Map<String, Object> toJsonMap() {
        var root = new LinkedHashMap<String, Object>();
        root.put("schemaVersion", schemaVersion);
        root.put("name", name);

        var nodesList = new ArrayList<Object>(nodes.size());
        for (var node : nodes) {
            var obj = new LinkedHashMap<String, Object>();
            obj.put("id", node.id());
            obj.put("kind", node.kind().name());
            obj.put("x", node.x());
            obj.put("y", node.y());
            if (!node.params().isEmpty()) {
                obj.put("params", new LinkedHashMap<String, Object>(node.params()));
            }
            nodesList.add(obj);
        }
        root.put("nodes", nodesList);

        var edgesList = new ArrayList<Object>(edges.size());
        for (var edge : edges) {
            var obj = new LinkedHashMap<String, Object>();
            obj.put("fromNode", edge.fromNode());
            obj.put("fromPort", edge.fromPort());
            obj.put("toNode", edge.toNode());
            obj.put("toPort", edge.toPort());
            edgesList.add(obj);
        }
        root.put("edges", edgesList);
        return root;
    }

    /** @see #decode(String) */
    public static DecodeResult fromJson(String json) {
        return decode(json);
    }

    /**
     * Parses and strictly validates a workflow blueprint JSON string. Returns structured errors
     * on any schema, limit, topology, or sanitization failure.
     */
    public static DecodeResult decode(String json) {
        if (json == null || json.isBlank()) {
            return DecodeResult.fail(new ValidationError(ErrorCode.INVALID_JSON, "$", "Blueprint JSON is empty"));
        }
        if (json.length() > MAX_JSON_LENGTH) {
            return DecodeResult.fail(new ValidationError(ErrorCode.INVALID_JSON, "$",
                    "Blueprint JSON exceeds maximum length of " + MAX_JSON_LENGTH + " characters"));
        }
        Object parsed;
        try {
            parsed = BlueprintJson.parse(json);
        } catch (BlueprintJson.JsonSyntaxException ex) {
            return DecodeResult.fail(new ValidationError(ErrorCode.INVALID_JSON, "$",
                    "Malformed JSON: " + ex.getMessage()));
        }
        return fromParsedRoot(parsed);
    }

    @SuppressWarnings("unchecked")
    private static DecodeResult fromParsedRoot(Object parsed) {
        if (!(parsed instanceof Map<?, ?> rawRoot)) {
            return DecodeResult.fail(new ValidationError(ErrorCode.INVALID_JSON, "$",
                    "Blueprint root must be a JSON object"));
        }
        var root = (Map<String, Object>) rawRoot;
        var errors = new ArrayList<ValidationError>();
        checkForbiddenKeys(root, "$", errors);

        // Validate schemaVersion
        Integer version = readExactInt(root.get("schemaVersion"));
        if (version == null || version != SCHEMA_VERSION) {
            errors.add(new ValidationError(ErrorCode.UNSUPPORTED_VERSION, "$.schemaVersion",
                    "Expected schemaVersion " + SCHEMA_VERSION + ", got " + root.get("schemaVersion")));
            return DecodeResult.fail(errors);
        }

        // Validate name
        String name = "";
        if (root.containsKey("name") && root.get("name") != null) {
            String rawName = readString(root.get("name"));
            if (rawName == null || rawName.length() > MAX_NAME_LENGTH || containsControlChar(rawName)) {
                errors.add(new ValidationError(ErrorCode.INVALID_NAME, "$.name",
                        "Blueprint name must be a string up to " + MAX_NAME_LENGTH + " printable characters"));
            } else {
                name = rawName.trim();
            }
        }

        // Validate nodes array
        if (!(root.get("nodes") instanceof List<?> nodesArray)) {
            errors.add(new ValidationError(ErrorCode.INVALID_JSON, "$.nodes", "Expected 'nodes' array"));
            return DecodeResult.fail(errors);
        }
        if (nodesArray.size() > MAX_NODES) {
            errors.add(new ValidationError(ErrorCode.TOO_MANY_NODES, "$.nodes",
                    "Node count " + nodesArray.size() + " exceeds limit " + MAX_NODES));
            return DecodeResult.fail(errors);
        }

        // Validate edges array
        if (!(root.get("edges") instanceof List<?> edgesArray)) {
            errors.add(new ValidationError(ErrorCode.INVALID_JSON, "$.edges", "Expected 'edges' array"));
            return DecodeResult.fail(errors);
        }
        if (edgesArray.size() > MAX_EDGES) {
            errors.add(new ValidationError(ErrorCode.TOO_MANY_EDGES, "$.edges",
                    "Edge count " + edgesArray.size() + " exceeds limit " + MAX_EDGES));
            return DecodeResult.fail(errors);
        }

        // Parse and validate nodes
        var nodeSpecs = new ArrayList<NodeSpec>(nodesArray.size());
        var nodesById = new LinkedHashMap<String, Kind>(nodesArray.size());
        for (int i = 0; i < nodesArray.size(); i++) {
            String path = "$.nodes[" + i + "]";
            var elem = nodesArray.get(i);
            if (!(elem instanceof Map<?, ?> rawNode)) {
                errors.add(new ValidationError(ErrorCode.INVALID_JSON, path, "Node entry must be a JSON object"));
                continue;
            }
            var obj = (Map<String, Object>) rawNode;
            checkForbiddenKeys(obj, path, errors);

            String id = readString(obj.get("id"));
            if (id == null || !NODE_ID_PATTERN.matcher(id).matches()) {
                errors.add(new ValidationError(ErrorCode.INVALID_NODE_ID, path + ".id",
                        "Invalid logical node ID: " + obj.get("id")));
            } else if (nodesById.containsKey(id)) {
                errors.add(new ValidationError(ErrorCode.DUPLICATE_NODE_ID, path + ".id",
                        "Duplicate logical node ID: " + id));
            }

            Kind kind = parseKind(readString(obj.get("kind")));
            if (kind == null) {
                errors.add(new ValidationError(ErrorCode.UNKNOWN_NODE_KIND, path + ".kind",
                        "Unknown node kind: " + obj.get("kind")));
            }

            Double x = readFiniteCoordinate(obj.get("x"));
            Double y = readFiniteCoordinate(obj.get("y"));
            if (x == null) {
                errors.add(new ValidationError(ErrorCode.INVALID_COORDINATE, path + ".x",
                        "Invalid X coordinate: " + obj.get("x")));
            }
            if (y == null) {
                errors.add(new ValidationError(ErrorCode.INVALID_COORDINATE, path + ".y",
                        "Invalid Y coordinate: " + obj.get("y")));
            }

            var params = parseParams(obj.get("params"), path + ".params", errors);

            if (id != null && NODE_ID_PATTERN.matcher(id).matches() && !nodesById.containsKey(id)
                    && kind != null && x != null && y != null) {
                nodesById.put(id, kind);
                nodeSpecs.add(new NodeSpec(id, kind, x, y, params));
            }
        }

        // Parse and validate edges
        var edgeSpecs = new ArrayList<EdgeSpec>(edgesArray.size());
        var seenEdges = new HashSet<EdgeSpec>();
        var occupiedInputs = new HashSet<String>();
        for (int i = 0; i < edgesArray.size(); i++) {
            String path = "$.edges[" + i + "]";
            var elem = edgesArray.get(i);
            if (!(elem instanceof Map<?, ?> rawEdge)) {
                errors.add(new ValidationError(ErrorCode.INVALID_JSON, path, "Edge entry must be a JSON object"));
                continue;
            }
            var obj = (Map<String, Object>) rawEdge;
            checkForbiddenKeys(obj, path, errors);

            String fromNode = readString(obj.get("fromNode"));
            String fromPort = readString(obj.get("fromPort"));
            String toNode = readString(obj.get("toNode"));
            String toPort = readString(obj.get("toPort"));

            Kind fromKind = fromNode == null ? null : nodesById.get(fromNode);
            Kind toKind = toNode == null ? null : nodesById.get(toNode);
            if (fromKind == null) {
                errors.add(new ValidationError(ErrorCode.UNKNOWN_NODE_REF, path + ".fromNode",
                        "Unknown source node: " + fromNode));
            }
            if (toKind == null) {
                errors.add(new ValidationError(ErrorCode.UNKNOWN_NODE_REF, path + ".toNode",
                        "Unknown target node: " + toNode));
            }
            if (fromKind == null || toKind == null) continue;

            if (fromNode.equals(toNode)) {
                errors.add(new ValidationError(ErrorCode.SELF_LOOP, path,
                        "Self-loop edge on node '" + fromNode + "' is forbidden"));
                continue;
            }

            Port resolvedFrom = findPort(fromKind, fromPort);
            Port resolvedTo = findPort(toKind, toPort);
            if (resolvedFrom == null) {
                errors.add(new ValidationError(ErrorCode.INVALID_PORT, path + ".fromPort",
                        "Port '" + fromPort + "' does not exist on " + fromKind));
            }
            if (resolvedTo == null) {
                errors.add(new ValidationError(ErrorCode.INVALID_PORT, path + ".toPort",
                        "Port '" + toPort + "' does not exist on " + toKind));
            }
            if (resolvedFrom == null || resolvedTo == null) continue;

            if (!resolvedFrom.output() || resolvedTo.output()) {
                errors.add(new ValidationError(ErrorCode.WRONG_PORT_DIRECTION, path,
                        "Edge must connect an output port to an input port (" + fromPort + " -> " + toPort + ")"));
                continue;
            }

            if (resolvedFrom.type() != resolvedTo.type()) {
                errors.add(new ValidationError(ErrorCode.PORT_TYPE_MISMATCH, path,
                        "Port type mismatch: " + resolvedFrom.type() + " -> " + resolvedTo.type()));
                continue;
            }

            var spec = new EdgeSpec(fromNode, fromPort, toNode, toPort);
            if (!seenEdges.add(spec)) {
                errors.add(new ValidationError(ErrorCode.DUPLICATE_EDGE, path,
                        "Duplicate edge: " + fromNode + "." + fromPort + " -> " + toNode + "." + toPort));
                continue;
            }

            String inputKey = toNode + ":" + toPort;
            if (!occupiedInputs.add(inputKey)) {
                errors.add(new ValidationError(ErrorCode.INPUT_PORT_OCCUPIED, path,
                        "Input port already connected: " + toNode + "." + toPort));
                continue;
            }

            edgeSpecs.add(spec);
        }

        if (!errors.isEmpty()) {
            return DecodeResult.fail(errors);
        }
        return DecodeResult.ok(new WorkflowBlueprint(version, name, nodeSpecs, edgeSpecs));
    }

    /**
     * Validates an in-memory blueprint instance against all structural, limit, and sanitization rules.
     */
    public List<ValidationError> validate() {
        return fromJson(toCompactJson()).errors();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> parseParams(
            Object element, String path, List<ValidationError> errors) {
        if (element == null) return Map.of();
        if (!(element instanceof Map<?, ?> rawObj)) {
            errors.add(new ValidationError(ErrorCode.INVALID_PARAM, path, "Node params must be a JSON object"));
            return Map.of();
        }
        var obj = (Map<String, Object>) rawObj;
        if (obj.size() > MAX_PARAMS_PER_NODE) {
            errors.add(new ValidationError(ErrorCode.INVALID_PARAM, path,
                    "Node param count " + obj.size() + " exceeds limit " + MAX_PARAMS_PER_NODE));
            return Map.of();
        }
        var result = new LinkedHashMap<String, String>(obj.size());
        for (var entry : obj.entrySet()) {
            String key = entry.getKey();
            String entryPath = path + "." + key;
            if (isForbiddenSensitiveKey(key)) {
                errors.add(new ValidationError(ErrorCode.SENSITIVE_FIELD_FORBIDDEN, entryPath,
                        "Sensitive or runtime param key is forbidden: " + key));
                continue;
            }
            if (!PARAM_KEY_PATTERN.matcher(key).matches()) {
                errors.add(new ValidationError(ErrorCode.INVALID_PARAM, entryPath,
                        "Invalid param key: " + key));
                continue;
            }
            String value = readString(entry.getValue());
            if (value == null || value.length() > MAX_PARAM_VALUE_LENGTH || containsControlChar(value)) {
                errors.add(new ValidationError(ErrorCode.INVALID_PARAM, entryPath,
                        "Param value must be a printable string up to " + MAX_PARAM_VALUE_LENGTH + " characters"));
                continue;
            }
            result.put(key, value);
        }
        return result;
    }

    private static Map<String, String> sanitizeExportParams(Map<String, String> rawParams) {
        if (rawParams == null || rawParams.isEmpty()) return Map.of();
        var clean = new LinkedHashMap<String, String>();
        for (var entry : rawParams.entrySet()) {
            if (clean.size() >= MAX_PARAMS_PER_NODE) break;
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || value == null) continue;
            if (isForbiddenSensitiveKey(key) || !PARAM_KEY_PATTERN.matcher(key).matches()) continue;
            if (value.length() > MAX_PARAM_VALUE_LENGTH || containsControlChar(value)) continue;
            clean.put(key, value);
        }
        return clean;
    }

    private static void checkForbiddenKeys(Map<String, Object> obj, String path, List<ValidationError> errors) {
        for (String key : obj.keySet()) {
            if (isForbiddenSensitiveKey(key)) {
                errors.add(new ValidationError(ErrorCode.SENSITIVE_FIELD_FORBIDDEN, path + "." + key,
                        "Sensitive or world-bound field is forbidden in blueprints: " + key));
            }
        }
    }

    private static boolean isForbiddenSensitiveKey(String key) {
        if (key == null) return false;
        String normalized = key.toLowerCase(Locale.ROOT)
                .replace("_", "")
                .replace("-", "")
                .replace(".", "");
        return FORBIDDEN_SENSITIVE_KEYS.contains(normalized);
    }

    private static Port findPort(Kind kind, String portId) {
        if (kind == null || portId == null) return null;
        for (var port : kind.ports()) {
            if (port.id().equals(portId)) return port;
        }
        return null;
    }

    private static Kind parseKind(String raw) {
        if (raw == null) return null;
        for (var kind : Kind.values()) {
            if (kind.name().equals(raw)) return kind;
        }
        return null;
    }

    private static String readString(Object elem) {
        return elem instanceof String s ? s : null;
    }

    private static Integer readExactInt(Object elem) {
        if (!(elem instanceof Number number)) return null;
        double value = number.doubleValue();
        if (!Double.isFinite(value) || value != Math.rint(value)
                || value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            return null;
        }
        return (int) value;
    }

    private static Double readFiniteCoordinate(Object elem) {
        if (!(elem instanceof Number number)) return null;
        double value = number.doubleValue();
        return validCoordinate(value) ? value : null;
    }

    private static boolean validCoordinate(double value) {
        return Double.isFinite(value) && Math.abs(value) <= MAX_COORDINATE;
    }

    private static boolean containsControlChar(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c == 0x7F) return true;
        }
        return false;
    }

    private static String sanitizeName(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        return trimmed.length() > MAX_NAME_LENGTH ? trimmed.substring(0, MAX_NAME_LENGTH) : trimmed;
    }
}
