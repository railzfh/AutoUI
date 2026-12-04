package dev.autoui.canvas.blueprint;

import dev.autoui.logistics.dag.DagGraphCodec;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CanvasLayoutBlueprintTest {
    @Test
    void keepsOptionalCanvasCoordinatesWithoutWorldBindings() {
        var json = blueprint("[0,4096]");
        var result = WorkflowBlueprint.decode(json);
        assertTrue(result.isSuccess(), () -> result.errors().toString());
        var graph = result.blueprint().pausedGraph();
        assertEquals(graph, DagGraphCodec.decode(DagGraphCodec.encode(graph)));
        assertTrue(result.blueprint().toCompactJson().contains("\"layout\":[0,4096]"));
        assertEquals(1, result.blueprint().toGsonObject().getAsJsonArray("nodes").asList().stream()
                .filter(node -> node.getAsJsonObject().has("layout")).count());
    }

    @Test
    void refusesMalformedLayoutInsteadOfSilentlyResettingIt() {
        for (var coordinates : List.of("null", "[]", "[1]", "[1,2,3]", "[-1,0]", "[0,4097]", "[1.5,2]", "[\"1\",2]")) {
            var result = WorkflowBlueprint.decode(blueprint(coordinates));
            assertEquals(WorkflowBlueprint.ErrorCode.INVALID_NODE, result.firstError().orElseThrow().code(), coordinates);
            assertTrue(result.firstError().orElseThrow().path().startsWith("$.nodes[0].layout"));
        }
    }

    private static String blueprint(String coordinates) {
        return """
                {"schemaVersion":%d,"nodes":[
                    {"id":1,"layout":%s,"ports":[{"type":"item","face":2,"mode":3}]},
                    {"id":0,"ports":[{"type":"item","face":3,"mode":3}]}
                ],"edges":[]}
                """.formatted(WorkflowBlueprint.SCHEMA_VERSION, coordinates);
    }
}
