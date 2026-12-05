package dev.autoui.canvas.blueprint;

import com.google.gson.JsonParser;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.ErrorCode;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.PeerView;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.dag.ThresholdRule;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WorkflowBlueprintTest {
    private static final String COMPONENT_HASH = "0123456789abcdef".repeat(4);
    private static final String NORMAL = "\"role\":\"normal\",\"priority\":0,\"threshold\":{\"mode\":\"none\",\"unit\":\"absolute\",\"value\":0}";
    private static final String RETURN_POLICY = "\"role\":\"feedback\",\"priority\":3,"
            + "\"threshold\":{\"mode\":\"target_below\",\"unit\":\"percent\",\"value\":50}";
    private static final String BRANCH = """
            {"schemaVersion":12,"name":"Refinery","nodes":[
              {"id":0,"block":"test:machine","ports":[{"type":"item","face":2,"mode":2},{"type":"fluid","face":4,"mode":2},
                                                      {"type":"fluid","face":5,"mode":2},{"type":"energy","face":3,"mode":2}]},
              {"id":2,"block":"minecraft:furnace","ports":[{"type":"item","face":1,"mode":1},{"type":"item","face":0,"mode":2},
                                                           {"type":"energy","face":2,"mode":1}]},
              {"id":3,"block":"minecraft:barrel","ports":[{"type":"item","face":4,"mode":1},{"type":"fluid","face":5,"mode":1}]},
              {"id":4,"block":"autoui:stock_relay","ports":[]},
              {"id":6,"ports":[{"type":"fluid","face":0,"mode":1}]}],
             "edges":[
              {"id":1,"from":0,"to":2,"type":"item","fromFace":2,"toFace":1,
               "allow":["minecraft:iron_ore"],"enabled":false,"relay":4,%1$s},
              {"id":7,"from":2,"to":3,"type":"item","fromFace":0,"toFace":4,"allow":[],"enabled":true,%1$s},
              {"id":9,"from":0,"to":3,"type":"fluid","fromFace":4,"toFace":5,
               "allow":["minecraft:water#%2$s"],"enabled":true,%1$s},
              {"id":10,"from":0,"to":6,"type":"fluid","fromFace":5,"toFace":0,"allow":[],"enabled":true,%1$s},
              {"id":11,"from":0,"to":2,"type":"energy","fromFace":3,"toFace":2,"allow":[],"enabled":true,%1$s}]}
            """.formatted(NORMAL, COMPONENT_HASH);

    @Test
    void oldSchemasAreRejectedBeforeInterpretingTheirBindings() {
        assertError(ErrorCode.LEGACY_VERSION,
                "{\"schemaVersion\":1,\"nodes\":[{\"kind\":\"SOURCE\",\"worldPos\":[1,2,3]}],\"edges\":[]}");
        assertError(ErrorCode.LEGACY_VERSION,
                "{\"schemaVersion\":2,\"nodes\":[{\"id\":0,\"worldPos\":[1,2,3]}],\"edges\":[]}");
        assertError(ErrorCode.LEGACY_VERSION,
                "{\"schemaVersion\":3,\"nodes\":[{\"id\":0,\"worldPos\":[1,2,3]}],\"edges\":[]}");
        assertError(ErrorCode.LEGACY_VERSION,
                "{\"schemaVersion\":4,\"nodes\":[{\"id\":0,\"worldPos\":[1,2,3]}],\"edges\":[]}");
        assertError(ErrorCode.LEGACY_VERSION, envelope("5", "[]", "[]"));
        assertError(ErrorCode.LEGACY_VERSION, envelope("6", "[{\"worldPos\":[1,2,3]}]", "[]"));
        assertError(ErrorCode.LEGACY_VERSION, envelope("7", "[{\"worldPos\":[1,2,3]}]", "[]"));
        assertError(ErrorCode.LEGACY_VERSION, envelope("8", "[{\"worldPos\":[1,2,3]}]", "[]"));
        assertError(ErrorCode.LEGACY_VERSION, envelope("9", "[]", "[]"));
        assertError(ErrorCode.LEGACY_VERSION, envelope("10", "[{\"worldPos\":[1,2,3]}]", "[]"));
        assertError(ErrorCode.LEGACY_VERSION, envelope("11", "[]", "[]"));
        assertError(ErrorCode.UNSUPPORTED_VERSION, envelope("14", "[]", "[]"));
        assertError(ErrorCode.UNSUPPORTED_VERSION, envelope("\"9\"", "[]", "[]"));
        assertError(ErrorCode.UNSUPPORTED_VERSION, envelope("9.000000000000000000001", "[]", "[]"));
    }

    @Test
    void roundTripsHandoffAndSparseOrderedRelativeMembers() {
        var handoff = node(0).replace("\"ports\":", "\"handoff\":true,\"ports\":");
        var arrayNode = node(2).replace("\"ports\":",
                "\"mode\":\"priority_fill\",\"members\":[{\"id\":9,\"offset\":[-3,2,0]},{\"id\":4,\"offset\":[1,0,2]}],\"ports\":");
        var blueprint = decoded(envelope(array(List.of(handoff, arrayNode)), "[]"));
        var encoded = blueprint.toGsonObject().getAsJsonArray("nodes");
        assertTrue(encoded.get(0).getAsJsonObject().get("handoff").getAsBoolean());
        var arrayJson = encoded.get(1).getAsJsonObject();
        assertEquals("priority_fill", arrayJson.get("mode").getAsString());
        assertEquals("[{\"id\":9,\"offset\":[-3,2,0]},{\"id\":4,\"offset\":[1,0,2]}]",
                arrayJson.getAsJsonArray("members").toString());
        assertEquals(blueprint, decoded(blueprint.toCompactJson()));
    }

    @Test
    void rejectsMalformedOrDuplicateMemberOffsetsBeforeAnyScan() {
        for (var members : List.of(
                "[{\"id\":0,\"offset\":[1,0,0]}]",
                "[{\"id\":64,\"offset\":[1,0,0]}]",
                "[{\"id\":1,\"offset\":[0,0,0]}]",
                "[{\"id\":1,\"offset\":[1,0]}]",
                "[{\"id\":1,\"offset\":[1,0,0,0]}]",
                "[{\"id\":1,\"offset\":[1,2147483647,0]}]",
                "[{\"id\":1,\"offset\":[129,0,1]}]",
                "[{\"id\":1,\"offset\":[1.5,0,0]}]",
                "[{\"id\":1,\"offset\":[1,0,0]},{\"id\":1,\"offset\":[2,0,0]}]",
                "[{\"id\":1,\"offset\":[1,0,0]},{\"id\":2,\"offset\":[1,0,0]}]")) {
            var arrayNode = node(2).replace("\"ports\":", "\"members\":" + members + ",\"ports\":");
            assertError(ErrorCode.INVALID_NODE, envelope(array(List.of(arrayNode)), "[]"));
        }
        var worldBound = node(2).replace("\"ports\":", "\"members\":[{\"id\":4,\"world_pos\":[1,0,0]}],\"ports\":");
        assertError(ErrorCode.SENSITIVE_FIELD_FORBIDDEN, envelope(array(List.of(worldBound)), "[]"));
        var boundary = node(2).replace("\"ports\":", "\"members\":[{\"id\":4,\"offset\":[-128,128,128]}],\"ports\":");
        assertEquals(new BlockPos(-128, 128, 128), decoded(envelope(array(List.of(boundary)), "[]"))
                .nodes().getFirst().members().getFirst().offset());
    }

    @Test
    void roundTripsNativePortsAndTypedRoutes() {
        var blueprint = decoded(BRANCH);

        assertEquals(13, blueprint.schemaVersion());
        assertEquals(13, blueprint.toGsonObject().get("schemaVersion").getAsInt());
        assertEquals(blueprint, WorkflowBlueprint.fromGsonObject(JsonParser.parseString(BRANCH).getAsJsonObject()).blueprint());
        assertEquals(List.of(0, 2, 3, 4, 6), blueprint.graph().nodes());
        assertEquals(List.of(new DagGraph.Port(0, MediaType.ITEM, 2, 2), new DagGraph.Port(0, MediaType.FLUID, 4, 2),
                new DagGraph.Port(0, MediaType.FLUID, 5, 2), new DagGraph.Port(0, MediaType.ENERGY, 3, 2)),
                blueprint.nodes().getFirst().ports());
        assertEquals(List.of(
                new DagGraph.Edge(1, 0, 2, List.of("minecraft:iron_ore"), false, 4, MediaType.ITEM, 2, 1),
                new DagGraph.Edge(7, 2, 3, List.of(), true, DagGraph.NO_RELAY, MediaType.ITEM, 0, 4),
                new DagGraph.Edge(9, 0, 3, List.of("minecraft:water#" + COMPONENT_HASH), true,
                        DagGraph.NO_RELAY, MediaType.FLUID, 4, 5),
                new DagGraph.Edge(10, 0, 6, List.of(), true, DagGraph.NO_RELAY, MediaType.FLUID, 5, 0),
                new DagGraph.Edge(11, 0, 2, List.of(), true, DagGraph.NO_RELAY, MediaType.ENERGY, 3, 2)),
                blueprint.edges());
        assertEquals(blueprint, decoded(blueprint.toCompactJson()));
        assertEquals(blueprint, decoded(blueprint.toJson()));
        assertEquals(blueprint, WorkflowBlueprint.fromGsonObject(blueprint.toGsonObject()).blueprint());
    }

    @Test
    void bundledExamplesUseV12AndV13AndRejectLegacyExamples() throws IOException {
        net.neoforged.fml.loading.LoadingModList.of(List.of(), List.of(), List.of(), List.of(), java.util.Map.of());
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        // A plain JUnit world has no datapack load; register the vanilla tag name for codec validation.
        net.minecraft.core.registries.BuiltInRegistries.ITEM.getOrCreateTag(net.minecraft.tags.TagKey.create(
                net.minecraft.core.registries.Registries.ITEM, ResourceLocation.withDefaultNamespace("iron_ores")));
        var example = decoded(Files.readString(Path.of("examples", "branched-workflow-v12.json")));
        var filter = example.edges().getFirst().filter().selection();
        assertTrue(filter.isExact());
        assertEquals(List.of("#minecraft:iron_ores"), filter.selectors());
        assertEquals(filter, example.pausedGraph().edges().getFirst().filter().selection());
        assertEquals(3, example.graph().depth());
        assertEquals(5, example.edges().getFirst().relay());
        assertTrue(example.graph().policy(3).handoff());
        assertEquals(List.of(1), example.graph().policy(2).members());
        assertEquals(example, decoded(example.toCompactJson()));
        var current = Files.readString(Path.of("examples", "branched-workflow-v13.json"));
        assertEquals(13, JsonParser.parseString(current).getAsJsonObject().get("schemaVersion").getAsInt());
        assertEquals(example, decoded(current));
        assertError(ErrorCode.LEGACY_VERSION, Files.readString(Path.of("examples", "branched-workflow-v2.json")));
        assertError(ErrorCode.LEGACY_VERSION, Files.readString(Path.of("examples", "branched-workflow-v3.json")));
        assertError(ErrorCode.LEGACY_VERSION, Files.readString(Path.of("examples", "branched-workflow-v4.json")));
        assertError(ErrorCode.LEGACY_VERSION, Files.readString(Path.of("examples", "branched-workflow-v5.json")));
        assertError(ErrorCode.LEGACY_VERSION, Files.readString(Path.of("examples", "branched-workflow-v6.json")));
        assertError(ErrorCode.LEGACY_VERSION, Files.readString(Path.of("examples", "branched-workflow-v7.json")));
        assertError(ErrorCode.LEGACY_VERSION, Files.readString(Path.of("examples", "branched-workflow-v8.json")));
        assertError(ErrorCode.LEGACY_VERSION, Files.readString(Path.of("examples", "branched-workflow-v9.json")));
        assertError(ErrorCode.LEGACY_VERSION, Files.readString(Path.of("examples", "branched-workflow-v10.json")));
        assertError(ErrorCode.LEGACY_VERSION, Files.readString(Path.of("examples", "branched-workflow-v11.json")));
    }

    @Test
    void roundTripsAnExplicitReturnLoop() {
        var pair = array(List.of(node(0), node(1)));
        var edges = array(List.of(edge(0, 0, 1, "fluid"), edge(1, 1, 0, "fluid").replace(NORMAL, RETURN_POLICY)));
        var blueprint = decoded(envelope(pair, edges));
        var threshold = new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.PERCENT, 50);
        assertEquals(blueprint, decoded(blueprint.toCompactJson()));
        assertTrue(blueprint.graph().edges().stream().allMatch(DagGraph.Edge::enabled));
        assertTrue(blueprint.pausedGraph().edges().stream().noneMatch(DagGraph.Edge::enabled));
        assertEquals(new DagGraph.Edge(1, 1, 0, List.of(), false, -1, MediaType.FLUID, 2, 2,
                EdgeRole.FEEDBACK, 3, threshold), blueprint.pausedGraph().edges().getLast());
    }

    @Test
    void policyFieldsAreRequiredAndCannotBeSilentlyCoerced() {
        var pair = array(List.of(node(0), node(1)));
        var normal = edge(0, 0, 1, "fluid");
        for (String invalid : List.of(
                normal.replace(",\"role\":\"normal\"", ""),
                normal.replace("\"normal\"", "\"NORMAL\""),
                normal.replace(",\"priority\":0", ""),
                normal.replace("\"priority\":0", "\"priority\":4"),
                normal.replace("\"priority\":0", "\"priority\":-1"),
                normal.replace("\"priority\":0", "\"priority\":\"2\""),
                normal.replace("\"priority\":0", "\"priority\":1.1"),
                normal.replace(",\"threshold\":{\"mode\":\"none\",\"unit\":\"absolute\",\"value\":0}", ""),
                normal.replace(",\"value\":0", ""),
                normal.replace("\"value\":0", "\"value\":1"),
                normal.replace("\"absolute\"", "\"percent\""),
                normal.replace(NORMAL, RETURN_POLICY.replace("50", "100")),
                normal.replace(NORMAL, RETURN_POLICY.replace("50", "0")),
                normal.replace(NORMAL, RETURN_POLICY.replace("\"percent\"", "\"invalid\"")),
                normal.replace(NORMAL, RETURN_POLICY.replace("\"target_below\"", "\"invalid\"")))) {
            assertError(ErrorCode.INVALID_EDGE, envelope(pair, array(List.of(invalid))));
            assertError(ErrorCode.INVALID_EDGE, envelope("12", pair, array(List.of(invalid))));
        }
        assertError(ErrorCode.UNKNOWN_FIELD, envelope(pair, array(List.of(
                normal.replace("\"value\":0", "\"value\":0,\"extra\":false")))));
        assertError(ErrorCode.SENSITIVE_FIELD_FORBIDDEN, envelope(pair, array(List.of(
                normal.replace("\"value\":0", "\"value\":0,\"world_pos\":[]")))));
    }

    @Test
    void exportsNativeViewsWithoutWorldBindingsOrRuntimeObservations() {
        var source = new BlockPos(548213, 81, -537997);
        var nodes = List.of(
                new NodeView(2, "Runtime node name", source, id("test:machine"), Direction.UP, Direction.DOWN,
                        List.of(new DagGraph.Port(2, MediaType.ENERGY, 5), new DagGraph.Port(2, MediaType.FLUID, 1)),
                        false, ParallelDispatchMode.PRIORITY_FILL, List.of(new MemberView(0, source, "bound"),
                                new MemberView(7, source.offset(-3, 2, 1), "unloaded")), List.of()),
                new NodeView(5, "Chest", source.north(), id("minecraft:chest"), Direction.WEST, Direction.WEST,
                        List.of(new DagGraph.Port(5, MediaType.ENERGY, 4)), true, ParallelDispatchMode.ROUND_ROBIN,
                        List.of(new MemberView(0, source.north(), "bound")),
                        List.of(new PeerView("line-7", "Peer canvas", 1, "DOWNSTREAM", "PAUSED", "NONE"))));
        var threshold = new ThresholdRule(ThresholdRule.Mode.SOURCE_ABOVE, ThresholdRule.Unit.ABSOLUTE, 512);
        var edges = List.of(new EdgeView(9, 2, 5, List.of(), true, -1, "blocked", 185, MediaType.ENERGY, 5, 4,
                EdgeRole.OVERFLOW, 1, threshold));
        var exported = WorkflowBlueprint.fromViews("Factory", nodes, edges);
        var roundTrip = decoded(exported.toCompactJson());

        assertEquals(exported, roundTrip);
        assertEquals(new DagGraph.Edge(9, 2, 5, List.of(), true, -1, MediaType.ENERGY, 5, 4, EdgeRole.OVERFLOW, 1, threshold),
                roundTrip.edges().getFirst());
        assertEquals(id("test:machine"), roundTrip.nodes().getFirst().block());
        assertEquals(nodes.getFirst().ports(), roundTrip.nodes().getFirst().ports(), "unused declared port survives");
        assertEquals(new NodePolicy(false, ParallelDispatchMode.PRIORITY_FILL, List.of(7)), roundTrip.pausedGraph().policy(2));
        assertTrue(roundTrip.pausedGraph().policy(5).handoff());
        assertEquals(List.of(new WorkflowBlueprint.MemberSpec(7, new BlockPos(-3, 2, 1))), roundTrip.nodes().getFirst().members());
        for (var secret : List.of("548213", "-537997", "548210", "-537996", "blocked", "unloaded", "Runtime node name",
                "Peer canvas", "line-7", "\"uuid\"", "\"running\"", "\"position\"", "\"input\"", "\"output\"", "\"moved\"", "\"media\"")) {
            assertFalse(exported.toCompactJson().contains(secret), secret);
        }
    }

    @Test
    void strictJsonRejectsDuplicateFieldsTrailingDataAndUnboundedInput() {
        assertError(ErrorCode.INVALID_JSON, "{schemaVersion:4,nodes:[],edges:[]}");
        assertError(ErrorCode.INVALID_JSON, "{\"schemaVersion\":3,\"schemaVersion\":4,\"nodes\":[],\"edges\":[]}");
        assertError(ErrorCode.INVALID_JSON, BRANCH + " trailing");
        assertError(ErrorCode.INVALID_JSON, "[".repeat(40) + "0" + "]".repeat(40));
        assertError(ErrorCode.INVALID_JSON, envelope("9".repeat(4096), "[]", "[]"));
        assertError(ErrorCode.INVALID_JSON, "x".repeat(WorkflowBlueprint.MAX_JSON_LENGTH + 1));
        assertError(ErrorCode.INVALID_JSON, "[]");
    }

    @Test
    void blueprintByteBudgetAppliesToTextAndGsonInputBeforeReadingTheTopology() {
        var overByteBudget = "\u4e2d".repeat(750_000);
        var json = "{\"schemaVersion\":12,\"name\":\"" + overByteBudget + "\",\"nodes\":[],\"edges\":[]}";
        var oversized = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
        assertError(ErrorCode.INVALID_JSON, json);
        assertEquals(ErrorCode.INVALID_JSON, WorkflowBlueprint.fromGsonObject(oversized).firstError().orElseThrow().code());

        var cyclic = new com.google.gson.JsonObject();
        cyclic.add("self", cyclic);
        assertEquals(ErrorCode.INVALID_JSON, WorkflowBlueprint.fromGsonObject(cyclic).firstError().orElseThrow().code());
    }

    @Test
    void rejectsExtremeNumberScalesAndNonHexadecimalUnicodeEscapes() {
        assertError(ErrorCode.INVALID_JSON, envelope("100000000000000000000e2147483640", "[]", "[]"));
        assertError(ErrorCode.INVALID_JSON, envelope("[]", "[]").replace("\"nodes\"", "\"nod\\u+065s\""));
    }

    @Test
    void exportDoesNotReturnOversizedBlueprintText() {
        var nodes = java.util.stream.IntStream.range(0, 60)
                .mapToObj(i -> new WorkflowBlueprint.NodeSpec(i, id("test:tank"), List.of(new DagGraph.Port(i, MediaType.FLUID, 0))))
                .toList();
        var edgeFilters = Collections.nCopies(16, "m:" + "a".repeat(126) + "#" + "f".repeat(64));
        var edges = new ArrayList<DagGraph.Edge>();
        for (int from = 0; from < 40; from++) {
            for (int to = 40; to < 60; to++) {
                edges.add(new DagGraph.Edge(edges.size(), from, to, edgeFilters, true, -1, MediaType.FLUID, 0, 0));
            }
        }
        var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Wide filters", nodes, edges);
        var error = assertThrows(IllegalArgumentException.class, blueprint::toCompactJson);
        assertTrue(error.getMessage().contains("2 MiB"));
    }

    @Test
    void rejectsWorldRuntimeAndSidecarFieldsAtAnyObjectLevel() {
        assertError(ErrorCode.SENSITIVE_FIELD_FORBIDDEN, BRANCH.replace("\"name\":", "\"World_Pos\":[],\"name\":"));
        assertError(ErrorCode.SENSITIVE_FIELD_FORBIDDEN, BRANCH.replace("\"block\":\"test:machine\"",
                "\"player_uuid\":\"219f7b89-8945-482b-b533-3f2e9c9c2163\",\"block\":\"test:machine\""));
        assertError(ErrorCode.SENSITIVE_FIELD_FORBIDDEN, BRANCH.replace("\"from\":0", "\"pending\":5,\"from\":0"));
        assertError(ErrorCode.SENSITIVE_FIELD_FORBIDDEN, BRANCH.replace("\"from\":0", "\"backoffMultiplier\":4,\"from\":0"));
        assertError(ErrorCode.SENSITIVE_FIELD_FORBIDDEN, BRANCH.replace("\"type\":\"fluid\",\"face\":4",
                "\"position\":7,\"type\":\"fluid\",\"face\":4"));
        assertError(ErrorCode.UNKNOWN_FIELD, BRANCH.replace("\"name\":", "\"media\":[],\"name\":"));
    }

    @Test
    void emptyGraphsArePortableAndDocumentCountsAreBounded() {
        assertTrue(decoded(envelope("[]", "[]")).graph().nodes().isEmpty());
        assertError(ErrorCode.TOO_MANY_NODES, envelope(repeated("{}", 4_097), "[]"));
        assertError(ErrorCode.TOO_MANY_EDGES, envelope("[]", repeated("{}", 16_385)));
        var nodes = new ArrayList<String>();
        var edges = new ArrayList<String>();
        for (int i = 0; i < 40; i++) {
            nodes.add(node(i));
            if (i > 0) edges.add(edge(i - 1, i - 1, i, "item"));
        }
        assertEquals(40, decoded(envelope(array(nodes), array(edges))).graph().depth());
    }

    @Test
    void rejectsCrossMediaCyclesDanglingReferencesAndWrongRelayUsage() {
        var pair = array(List.of(node(0), node(1)));
        assertError(ErrorCode.INVALID_GRAPH, envelope(pair, array(List.of(edge(0, 0, 1, "item"),
                edge(1, 1, 0, "fluid")))));
        assertError(ErrorCode.INVALID_GRAPH, envelope(pair, array(List.of(edge(0, 1, 1, "item")))));
        assertError(ErrorCode.INVALID_GRAPH, envelope(pair, array(List.of(edge(0, 0, 2, "item")))));
        assertError(ErrorCode.INVALID_GRAPH, envelope(pair, array(List.of(edge(0, 0, 1, "item"),
                edge(1, 0, 1, "item")))));
        assertError(ErrorCode.INVALID_GRAPH, BRANCH.replace("\"relay\":4", "\"relay\":3"));
        assertError(ErrorCode.INVALID_GRAPH, BRANCH.replace("\"from\":0", "\"from\":4"));
        assertError(ErrorCode.INVALID_GRAPH, envelope(array(List.of(node(2), node(2))), "[]"));
    }

    @Test
    void requiresUniqueDeclaredFacesAndCannotSilentlyWidenTypedFilters() {
        assertError(ErrorCode.INVALID_NODE, BRANCH.replace("\"type\":\"fluid\",\"face\":4", "\"type\":\"fluid\",\"face\":-1"));
        assertError(ErrorCode.INVALID_NODE, BRANCH.replace("\"type\":\"fluid\",\"face\":4", "\"type\":\"plasma\",\"face\":4"));
        assertError(ErrorCode.INVALID_NODE, BRANCH.replace("\"type\":\"fluid\",\"face\":4", "\"type\":\"fluid\",\"face\":5"));
        assertError(ErrorCode.INVALID_NODE, BRANCH.replace("\"id\":6,\"ports\":[{\"type\":\"fluid\",\"face\":0,\"mode\":1}]",
                "\"id\":6,\"ports\":[]"));
        assertError(ErrorCode.INVALID_EDGE, BRANCH.replace("\"fromFace\":4", "\"fromFace\":-1"));
        assertError(ErrorCode.INVALID_EDGE, BRANCH.replace("\"type\":\"item\",\"fromFace\":2", "\"type\":\"item\""));
        assertError(ErrorCode.INVALID_GRAPH, BRANCH.replace("\"fromFace\":4", "\"fromFace\":2"));
        assertError(ErrorCode.INVALID_EDGE, BRANCH.replace("minecraft:iron_ore", "iron_ore"));
        assertError(ErrorCode.INVALID_EDGE, BRANCH.replace("\"minecraft:iron_ore\"",
                String.join(",", Collections.nCopies(DagGraph.MAX_ALLOW + 1, "\"minecraft:coal\""))));
        assertError(ErrorCode.INVALID_EDGE, BRANCH.replace(COMPONENT_HASH, COMPONENT_HASH.toUpperCase(java.util.Locale.ROOT)));
        assertError(ErrorCode.INVALID_EDGE, BRANCH.replace(COMPONENT_HASH, "abc123"));
        assertError(ErrorCode.INVALID_EDGE, BRANCH.replace("\"type\":\"energy\",\"fromFace\":3,\"toFace\":2,\"allow\":[]",
                "\"type\":\"energy\",\"fromFace\":3,\"toFace\":2,\"allow\":[\"minecraft:water\"]"));
        assertEquals(List.of("minecraft:water"), decoded(BRANCH.replace("#" + COMPONENT_HASH, "")).edges().get(2).allow());
    }

    @Test
    void rejectsMissingMalformedAndMismatchedPortModesEvenForPausedEdges() {
        var output = "\"face\":2,\"mode\":2";
        for (var malformed : List.of("\"face\":2", "\"face\":2,\"mode\":0", "\"face\":2,\"mode\":\"2\"", "\"face\":2,\"mode\":4")) {
            assertError(ErrorCode.INVALID_NODE, BRANCH.replace(output, malformed));
        }
        assertError(ErrorCode.INVALID_GRAPH, BRANCH.replace(output, "\"face\":2,\"mode\":1"));
    }

    private static ResourceLocation id(String value) { return ResourceLocation.parse(value); }

    private static String envelope(String nodes, String edges) {
        return envelope(Integer.toString(WorkflowBlueprint.SCHEMA_VERSION), nodes, edges);
    }

    private static String envelope(String version, String nodes, String edges) {
        return "{\"schemaVersion\":" + version + ",\"nodes\":" + nodes + ",\"edges\":" + edges + "}";
    }

    private static String array(List<String> elements) { return "[" + String.join(",", elements) + "]"; }

    private static String repeated(String element, int count) { return array(Collections.nCopies(count, element)); }

    private static String node(int id) {
        return """
                {"id":%d,"ports":[{"type":"item","face":2,"mode":3},{"type":"fluid","face":2,"mode":3}]}
                """.formatted(id);
    }

    private static String edge(int id, int from, int to, String type) {
        return """
                {"id":%d,"from":%d,"to":%d,"type":"%s","fromFace":2,"toFace":2,"allow":[],"enabled":true,%s}
                """.formatted(id, from, to, type, NORMAL);
    }

    private static WorkflowBlueprint decoded(String json) {
        var result = WorkflowBlueprint.decode(json);
        assertTrue(result.isSuccess(), () -> result.errors().toString());
        return result.blueprint();
    }

    private static void assertError(ErrorCode code, String json) {
        var result = WorkflowBlueprint.decode(json);
        assertFalse(result.isSuccess());
        assertEquals(code, result.errors().getFirst().code(), () -> result.errors().toString());
    }
}
