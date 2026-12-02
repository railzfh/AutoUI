package dev.autoui.canvas.blueprint;

import dev.autoui.canvas.CanvasModel;
import dev.autoui.canvas.LiveCanvas;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.EdgeSpec;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.ErrorCode;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.NodeSpec;
import dev.autoui.logistics.LiveLineNetwork.ControlSource;
import dev.autoui.logistics.LiveLineNetwork.Route;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class WorkflowBlueprintTest {

    @Test
    void decodesTheLiveCanvasTopologyWithoutBindingData() {
        var live = new LiveCanvas();
        live.sync(true, true, true, true, Route.FURNACE, ControlSource.SOURCE);
        var copied = WorkflowBlueprint.fromCanvas("Line 1", live.graph()).toCompactJson();
        var decoded = WorkflowBlueprint.decode(copied);
        assertTrue(decoded.isSuccess(), () -> "Unexpected errors: " + decoded.errors());
        assertEquals(4, decoded.blueprint().nodes().size());
        assertTrue(decoded.blueprint().nodes().stream().allMatch(node -> node.params().isEmpty()));
        var model = decoded.blueprint().toCanvas();
        assertEquals(3, model.edges().size());
        assertTrue(model.edges().stream().anyMatch(edge -> edge.from().portId().equals("level_out")
                && model.node(edge.from().nodeId()).kind() == CanvasModel.Kind.SOURCE));
    }

    @Test
    void roundTripsDemoCanvasWhileStrippingRuntimeAndSampleState() {
        var demo = CanvasModel.demo();
        var blueprint = WorkflowBlueprint.fromCanvas("Demo Factory Line", demo);

        assertEquals(WorkflowBlueprint.SCHEMA_VERSION, blueprint.schemaVersion());
        assertEquals("Demo Factory Line", blueprint.name());
        assertEquals(5, blueprint.nodes().size());
        assertEquals(4, blueprint.edges().size());

        String json = blueprint.toJson();
        assertFalse(json.contains("BLOCKED"));
        assertFalse(json.contains("WORKING"));
        assertFalse(json.contains("sample"));
        assertFalse(json.contains("dimension"));
        assertFalse(json.contains("uuid"));

        var decoded = WorkflowBlueprint.fromJson(json);
        assertTrue(decoded.isSuccess(), () -> "Unexpected errors: " + decoded.errors());
        assertEquals(blueprint, decoded.blueprint());

        var restored = decoded.blueprint().toCanvas();
        assertEquals(demo.nodes().size(), restored.nodes().size());
        assertEquals(demo.edges().size(), restored.edges().size());
        for (var node : restored.nodes()) {
            assertEquals(CanvasModel.Status.IDLE, node.status());
            assertEquals(0, node.level());
            assertFalse(node.sample());
        }
    }

    @Test
    void preservesOptionalNodeParametersThroughJsonAndCanvasImport() {
        var canvas = new CanvasModel();
        var source = canvas.add(CanvasModel.Kind.SOURCE, 10, 20);
        var foundry = canvas.add(CanvasModel.Kind.FOUNDRY, 250, 20);
        var storage = canvas.add(CanvasModel.Kind.STORAGE, 490, 20);
        var rule = canvas.add(CanvasModel.Kind.RULE, 490, 180);
        canvas.connect(source.port("items_out"), foundry.port("items_in"));
        canvas.connect(foundry.port("items_out"), storage.port("items_in"));
        canvas.connect(storage.port("level_out"), rule.port("level_in"));

        var params = Map.of(
                source.id(), Map.of("filter_mode", "WHITELIST", "filter", "#c:ores,@mekanism"),
                rule.id(), Map.of("threshold", "21", "compare_mode", "GTE", "owner_uuid", "should-be-stripped")
        );
        var blueprint = WorkflowBlueprint.fromCanvas("Ore Processing", canvas, params);
        var decoded = WorkflowBlueprint.fromJson(blueprint.toCompactJson());
        assertTrue(decoded.isSuccess(), () -> "Unexpected errors: " + decoded.errors());

        var imported = decoded.blueprint().toCanvasWithMapping();
        int importedSourceId = imported.logicalToCanvasId().get("n" + source.id());
        int importedRuleId = imported.logicalToCanvasId().get("n" + rule.id());
        assertEquals(Map.of("filter_mode", "WHITELIST", "filter", "#c:ores,@mekanism"),
                imported.nodeParams().get(importedSourceId));
        // Sensitive key 'owner_uuid' was stripped during export sanitization
        assertEquals(Map.of("threshold", "21", "compare_mode", "GTE"),
                imported.nodeParams().get(importedRuleId));
    }

    @Test
    void rejectsMalformedOrUnsupportedVersionJsonWithoutThrowing() {
        assertError(WorkflowBlueprint.fromJson(null), ErrorCode.INVALID_JSON);
        assertError(WorkflowBlueprint.fromJson("   "), ErrorCode.INVALID_JSON);
        assertError(WorkflowBlueprint.fromJson("{not json"), ErrorCode.INVALID_JSON);
        assertError(WorkflowBlueprint.fromJson("[]"), ErrorCode.INVALID_JSON);
        assertError(WorkflowBlueprint.fromJson("{\"schemaVersion\":1,\"nodes\":[],\"edges\":[]} trailing"),
                ErrorCode.INVALID_JSON);
        assertError(WorkflowBlueprint.fromJson("x".repeat(WorkflowBlueprint.MAX_JSON_LENGTH + 1)),
                ErrorCode.INVALID_JSON);

        assertError(WorkflowBlueprint.fromJson("{\"schemaVersion\":2,\"nodes\":[],\"edges\":[]}"),
                ErrorCode.UNSUPPORTED_VERSION);
        assertError(WorkflowBlueprint.fromJson("{\"schemaVersion\":0,\"nodes\":[],\"edges\":[]}"),
                ErrorCode.UNSUPPORTED_VERSION);
        assertError(WorkflowBlueprint.fromJson("{\"schemaVersion\":\"1\",\"nodes\":[],\"edges\":[]}"),
                ErrorCode.UNSUPPORTED_VERSION);
        assertError(WorkflowBlueprint.fromJson("{\"nodes\":[],\"edges\":[]}"),
                ErrorCode.UNSUPPORTED_VERSION);
    }

    @Test
    void enforcesNodeAndEdgeLimits() {
        var nodesJson = new StringBuilder("{\"schemaVersion\":1,\"nodes\":[");
        for (int i = 0; i <= WorkflowBlueprint.MAX_NODES; i++) {
            if (i > 0) nodesJson.append(',');
            nodesJson.append("{\"id\":\"n").append(i).append("\",\"kind\":\"SOURCE\",\"x\":").append(i).append(",\"y\":0}");
        }
        nodesJson.append("],\"edges\":[]}");
        assertError(WorkflowBlueprint.fromJson(nodesJson.toString()), ErrorCode.TOO_MANY_NODES);

        var edgesJson = new StringBuilder("{\"schemaVersion\":1,\"nodes\":[],\"edges\":[");
        for (int i = 0; i <= WorkflowBlueprint.MAX_EDGES; i++) {
            if (i > 0) edgesJson.append(',');
            edgesJson.append("{\"fromNode\":\"a\",\"fromPort\":\"items_out\",\"toNode\":\"b\",\"toPort\":\"items_in\"}");
        }
        edgesJson.append("]}");
        assertError(WorkflowBlueprint.fromJson(edgesJson.toString()), ErrorCode.TOO_MANY_EDGES);
    }

    @Test
    void rejectsInvalidNodesCoordinatesAndParams() {
        String badNodeJson = """
                {
                  "schemaVersion": 1,
                  "name": "Bad Nodes",
                  "nodes": [
                    { "id": "bad id!", "kind": "SOURCE", "x": 0, "y": 0 },
                    { "id": "n1", "kind": "UNKNOWN_KIND", "x": 0, "y": 0 },
                    { "id": "n2", "kind": "SOURCE", "x": 999999, "y": 0 },
                    { "id": "n3", "kind": "SOURCE", "x": 0, "y": 0 },
                    { "id": "n3", "kind": "STORAGE", "x": 100, "y": 0 }
                  ],
                  "edges": []
                }
                """;
        var result = WorkflowBlueprint.fromJson(badNodeJson);
        assertFalse(result.isSuccess());
        var codes = result.errors().stream().map(WorkflowBlueprint.ValidationError::code).toList();
        assertTrue(codes.contains(ErrorCode.INVALID_NODE_ID));
        assertTrue(codes.contains(ErrorCode.UNKNOWN_NODE_KIND));
        assertTrue(codes.contains(ErrorCode.INVALID_COORDINATE));
        assertTrue(codes.contains(ErrorCode.DUPLICATE_NODE_ID));
    }

    @Test
    void rejectsSelfLoopsDuplicateEdgesWrongDirectionTypeMismatchAndOccupiedInputs() {
        String badEdgesJson = """
                {
                  "schemaVersion": 1,
                  "name": "Bad Edges",
                  "nodes": [
                    { "id": "s1", "kind": "SOURCE", "x": 0, "y": 0 },
                    { "id": "s2", "kind": "SOURCE", "x": 0, "y": 100 },
                    { "id": "m1", "kind": "MACHINE", "x": 200, "y": 0 },
                    { "id": "r1", "kind": "RULE", "x": 200, "y": 150 }
                  ],
                  "edges": [
                    { "fromNode": "m1", "fromPort": "items_out", "toNode": "m1", "toPort": "items_in" },
                    { "fromNode": "s1", "fromPort": "nonexistent", "toNode": "m1", "toPort": "items_in" },
                    { "fromNode": "m1", "fromPort": "items_in", "toNode": "s1", "toPort": "items_out" },
                    { "fromNode": "s1", "fromPort": "items_out", "toNode": "r1", "toPort": "level_in" },
                    { "fromNode": "missing", "fromPort": "items_out", "toNode": "m1", "toPort": "items_in" },
                    { "fromNode": "s1", "fromPort": "items_out", "toNode": "m1", "toPort": "items_in" },
                    { "fromNode": "s1", "fromPort": "items_out", "toNode": "m1", "toPort": "items_in" },
                    { "fromNode": "s2", "fromPort": "items_out", "toNode": "m1", "toPort": "items_in" }
                  ]
                }
                """;
        var result = WorkflowBlueprint.fromJson(badEdgesJson);
        assertFalse(result.isSuccess());
        var codes = result.errors().stream().map(WorkflowBlueprint.ValidationError::code).toList();
        assertTrue(codes.contains(ErrorCode.SELF_LOOP));
        assertTrue(codes.contains(ErrorCode.INVALID_PORT));
        assertTrue(codes.contains(ErrorCode.WRONG_PORT_DIRECTION));
        assertTrue(codes.contains(ErrorCode.PORT_TYPE_MISMATCH));
        assertTrue(codes.contains(ErrorCode.UNKNOWN_NODE_REF));
        assertTrue(codes.contains(ErrorCode.DUPLICATE_EDGE));
        assertTrue(codes.contains(ErrorCode.INPUT_PORT_OCCUPIED));
    }

    @Test
    void rejectsSensitiveWorldDimensionUuidAndRuntimeFieldsOnImport() {
        String sensitiveTopLevel = """
                {
                  "schemaVersion": 1,
                  "name": "Leaked Blueprint",
                  "dimension": "minecraft:overworld",
                  "ownerUuid": "123e4567-e89b-12d3-a456-426614174000",
                  "nodes": [
                    {
                      "id": "s1",
                      "kind": "SOURCE",
                      "x": 0,
                      "y": 0,
                      "blockPos": [100, 64, -200],
                      "params": {
                        "world_pos": "100,64,-200",
                        "pending": "16"
                      }
                    }
                  ],
                  "edges": []
                }
                """;
        var result = WorkflowBlueprint.fromJson(sensitiveTopLevel);
        assertFalse(result.isSuccess());
        long sensitiveCount = result.errors().stream()
                .filter(e -> e.code() == ErrorCode.SENSITIVE_FIELD_FORBIDDEN)
                .count();
        assertEquals(5, sensitiveCount);
    }

    @Test
    void validatesInMemoryConstructedBlueprints() {
        var valid = new WorkflowBlueprint(
                WorkflowBlueprint.SCHEMA_VERSION,
                "Valid",
                List.of(
                        new NodeSpec("src", CanvasModel.Kind.SOURCE, 0, 0),
                        new NodeSpec("dst", CanvasModel.Kind.STORAGE, 200, 0)
                ),
                List.of(new EdgeSpec("src", "items_out", "dst", "items_in"))
        );
        assertTrue(valid.validate().isEmpty());

        var invalid = new WorkflowBlueprint(
                WorkflowBlueprint.SCHEMA_VERSION,
                "Invalid Self Loop",
                List.of(new NodeSpec("m1", CanvasModel.Kind.FOUNDRY, 0, 0)),
                List.of(new EdgeSpec("m1", "items_out", "m1", "items_in"))
        );
        assertEquals(ErrorCode.SELF_LOOP, invalid.validate().getFirst().code());
    }

    private static void assertError(WorkflowBlueprint.DecodeResult result, ErrorCode expected) {
        assertFalse(result.isSuccess(), "Expected failure with " + expected);
        assertTrue(result.errors().stream().anyMatch(e -> e.code() == expected),
                () -> "Expected error " + expected + " but got " + result.errors());
    }
}
