package dev.autoui.canvas.blueprint;

import dev.autoui.canvas.blueprint.WorkflowBlueprint.ErrorCode;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.media.MediaLinkSpec.Endpoint;
import dev.autoui.logistics.media.MediaLinkSpec.FluidFilter;
import dev.autoui.logistics.media.MediaLinkSpec.Side;
import dev.autoui.logistics.media.MediaSnapshot;
import dev.autoui.logistics.media.MediaSnapshot.Link;
import dev.autoui.logistics.media.MediaSnapshot.Port;
import dev.autoui.logistics.media.MediaTransferStatus;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WorkflowBlueprintTest {
    private static final String BRANCH = """
            {"schemaVersion":2,"name":"Refinery","nodes":[
              {"id":0,"block":"minecraft:chest","output":"north"},
              {"id":2,"block":"minecraft:furnace","input":"up","output":"down"},
              {"id":3,"block":"minecraft:barrel"},
              {"id":4,"block":"autoui:stock_relay"}],
             "edges":[
              {"id":1,"from":0,"to":2,"allow":["minecraft:iron_ore"],"enabled":false,"relay":4},
              {"id":7,"from":0,"to":3,"allow":[],"enabled":true}],
             "media":[
              {"kind":"fluid","source":{"device":0,"side":"west"},"target":{"device":16,"side":"east"},
               "budget":750,"filter":"@minecraft"}]}
            """;

    @Test
    void oldSchemaIsExplicitlyRejectedBeforeInterpretingItsFields() {
        assertError(ErrorCode.LEGACY_VERSION,
                "{\"schemaVersion\":1,\"nodes\":[{\"kind\":\"SOURCE\",\"worldPos\":[1,2,3]}],\"edges\":[]}");
        assertError(ErrorCode.UNSUPPORTED_VERSION, envelope("3", "[]", "[]", "[]"));
        assertError(ErrorCode.UNSUPPORTED_VERSION, envelope("\"2\"", "[]", "[]", "[]"));
        assertError(ErrorCode.UNSUPPORTED_VERSION, envelope("2.000000000000000000001", "[]", "[]", "[]"));
    }

    @Test
    void acceptsBranchedV2DagWithRelayAndMediaBindings() {
        var blueprint = decoded(BRANCH);

        assertEquals(List.of(0, 2, 3, 4), blueprint.graph().nodes());
        assertEquals(List.of(
                new DagGraph.Edge(1, 0, 2, List.of("minecraft:iron_ore"), false, 4),
                new DagGraph.Edge(7, 0, 3, List.of(), true, DagGraph.NO_RELAY)), blueprint.edges());
        var fluid = blueprint.media().getFirst();
        assertEquals(MediaKind.FLUID, fluid.kind());
        assertEquals(0, fluid.source().device());
        assertEquals(Direction.EAST, fluid.target().side());
        assertEquals(750, fluid.budget());
        assertEquals(new FluidFilter("@minecraft"), fluid.filter());
        assertEquals(blueprint, decoded(blueprint.toCompactJson()));
        assertEquals(blueprint, decoded(blueprint.toJson()));
        assertEquals(blueprint, WorkflowBlueprint.fromGsonObject(blueprint.toGsonObject()).blueprint());
    }

    @Test
    void bundledExampleCanBeImportedAsADeviceGraph() throws IOException {
        var example = decoded(Files.readString(Path.of("examples", "branched-workflow-v2.json")));
        assertEquals(3, example.graph().depth());
        assertEquals(5, example.edges().getFirst().relay());
        assertEquals(List.of(MediaKind.ENERGY, MediaKind.FLUID), example.media().stream().map(link -> link.kind()).toList());
        assertEquals(example, decoded(example.toCompactJson()));
    }
    @Test
    void exportsSharedDevicesAndMediaSettingsWithoutWorldCoordinatesOrObservations() {
        var source = new BlockPos(548213, 81, -537997);
        var external = new BlockPos(548216, 82, -537991);
        var nodes = List.of(
                new NodeView(2, "Runtime node name", source, id("test:machine"), Direction.UP, Direction.DOWN),
                new NodeView(5, "Chest", source.north(), id("minecraft:chest"), Direction.WEST, Direction.WEST));
        var edges = List.of(new EdgeView(9, 2, 5, List.of("minecraft:coal"), true, -1, "blocked", 185));
        var media = new MediaSnapshot(
                new Link(MediaKind.ENERGY, port(source, Side.EAST, null), port(external, Side.WEST, "test:tank"),
                        1612, null, true, MediaTransferStatus.MOVED, 22, 0, 124.5),
                new Link(MediaKind.FLUID, port(external, Side.UP, "test:tank"), MediaSnapshot.EMPTY.fluid().target(),
                        159, new FluidFilter("minecraft:water"), false, null, 0, 0, 0));

        var exported = WorkflowBlueprint.fromViews("Factory", nodes, edges, media);
        var roundTrip = decoded(exported.toCompactJson());
        assertEquals(exported, roundTrip);
        assertEquals(new DagGraph.Edge(9, 2, 5, List.of("minecraft:coal"), true, -1), roundTrip.edges().getFirst());
        assertEquals(id("test:machine"), roundTrip.nodes().getFirst().block());
        assertEquals(Direction.UP, roundTrip.nodes().getFirst().input());
        var energy = roundTrip.media().getFirst();
        var fluid = roundTrip.media().getLast();
        assertEquals(2, energy.source().device());
        assertNull(energy.source().block());
        assertEquals(16, energy.target().device());
        assertEquals(energy.target().device(), fluid.source().device());
        assertEquals(1612, energy.budget());
        assertEquals(159, fluid.budget());
        assertNull(fluid.target(), "incomplete configured media is still portable");
        assertEquals(new FluidFilter("minecraft:water"), fluid.filter());
        for (var secret : List.of("548213", "548216", "-537997", "blocked", "124.5", "Runtime node name",
                "\"running\"", "\"position\"", "\"amount\"", "\"moved\"")) {
            assertFalse(exported.toCompactJson().contains(secret), secret);
        }
    }

    @Test
    void strictJsonRejectsDuplicateFieldsTrailingDataAndUnboundedInput() {
        assertError(ErrorCode.INVALID_JSON, "{schemaVersion:2,nodes:[],edges:[]}");
        assertError(ErrorCode.INVALID_JSON, "{\"schemaVersion\":1,\"schemaVersion\":2,\"nodes\":[],\"edges\":[]}");
        assertError(ErrorCode.INVALID_JSON, BRANCH + " trailing");
        assertError(ErrorCode.INVALID_JSON, "[".repeat(40) + "0" + "]".repeat(40));
        assertError(ErrorCode.INVALID_JSON, envelope("9".repeat(4096), "[]", "[]", "[]"));
        assertError(ErrorCode.INVALID_JSON, "x".repeat(WorkflowBlueprint.MAX_JSON_LENGTH + 1));
        assertError(ErrorCode.INVALID_JSON, "[]");
    }

    @Test
    void noWorldOrRuntimeStateCanBeImportedAtAnyObjectLevel() {
        assertError(ErrorCode.SENSITIVE_FIELD_FORBIDDEN, BRANCH.replace("\"name\":", "\"World_Pos\":[],\"name\":"));
        assertError(ErrorCode.SENSITIVE_FIELD_FORBIDDEN, BRANCH.replace("\"block\":\"minecraft:chest\"",
                "\"x\":15,\"block\":\"minecraft:chest\""));
        assertError(ErrorCode.SENSITIVE_FIELD_FORBIDDEN, BRANCH.replace("\"from\":0", "\"pending\":5,\"from\":0"));
        assertError(ErrorCode.SENSITIVE_FIELD_FORBIDDEN, BRANCH.replace("\"device\":16", "\"position\":7,\"device\":16"));
        assertError(ErrorCode.UNKNOWN_FIELD, BRANCH.replace("\"budget\":750", "\"metadata\":{\"owner\":\"abc\"},\"budget\":750"));
    }

    @Test
    void emptyGraphsArePortableButGraphSizeAndDepthAreBounded() {
        assertTrue(decoded(envelope("2", "[]", "[]", "[]")).graph().nodes().isEmpty());
        assertError(ErrorCode.TOO_MANY_NODES, envelope("2", repeated("{}", DagGraph.MAX_NODES + 1), "[]", "[]"));
        assertError(ErrorCode.TOO_MANY_EDGES, envelope("2", "[]", repeated("{}", DagGraph.MAX_EDGES + 1), "[]"));
        var nodes = new ArrayList<String>();
        var edges = new ArrayList<String>();
        for (int i = 0; i <= DagGraph.MAX_DEPTH; i++) {
            nodes.add("{\"id\":" + i + "}");
            if (i > 0) edges.add(edge(i - 1, i - 1, i));
        }
        assertError(ErrorCode.INVALID_GRAPH, envelope("2", array(nodes), array(edges), "[]"));
    }

    @Test
    void rejectsCyclesDanglingReferencesAndWrongRelayUsage() {
        var pair = "[{\"id\":0},{\"id\":1}]";
        assertError(ErrorCode.INVALID_GRAPH, envelope("2", pair, array(List.of(edge(0, 0, 1), edge(1, 1, 0))), "[]"));
        assertError(ErrorCode.INVALID_GRAPH, envelope("2", pair, array(List.of(edge(0, 1, 1))), "[]"));
        assertError(ErrorCode.INVALID_GRAPH, envelope("2", pair, array(List.of(edge(0, 0, 2))), "[]"));
        assertError(ErrorCode.INVALID_GRAPH, envelope("2", pair, array(List.of(edge(0, 0, 1), edge(1, 0, 1))), "[]"));
        assertError(ErrorCode.INVALID_GRAPH, BRANCH.replace("\"relay\":4", "\"relay\":3"));
        assertError(ErrorCode.INVALID_GRAPH, BRANCH.replace("\"from\":0", "\"from\":4"));
        assertError(ErrorCode.INVALID_GRAPH, envelope("2", "[{\"id\":2},{\"id\":2}]", "[]", "[]"));
    }

    @Test
    void cannotSilentlyWidenInvalidFiltersOrMediaBindings() {
        assertError(ErrorCode.INVALID_EDGE, BRANCH.replace("minecraft:iron_ore", "iron_ore"));
        assertError(ErrorCode.INVALID_EDGE, BRANCH.replace("\"minecraft:iron_ore\"",
                String.join(",", java.util.Collections.nCopies(DagGraph.MAX_ALLOW + 1, "\"minecraft:coal\""))));
        assertError(ErrorCode.INVALID_MEDIA, BRANCH.replace("\"device\":0", "\"device\":1"));
        assertError(ErrorCode.INVALID_MEDIA, BRANCH.replace("\"device\":16", "\"device\":0"));
        assertError(ErrorCode.INVALID_MEDIA, BRANCH.replace("\"device\":16", "\"device\":20"));
        assertError(ErrorCode.INVALID_MEDIA, BRANCH.replace("\"budget\":750", "\"budget\":1001"));
        assertError(ErrorCode.INVALID_MEDIA, BRANCH.replace("@minecraft", "minecraft:"));
        assertError(ErrorCode.INVALID_MEDIA, BRANCH.replace("\"kind\":\"fluid\"", "\"kind\":\"energy\""));
        assertError(ErrorCode.INVALID_NODE, BRANCH.replace("\"input\":\"up\"", "\"input\":\"front\""));
    }

    private static Port port(BlockPos pos, Side side, String block) {
        return new Port(new Endpoint(pos.getX(), pos.getY(), pos.getZ(), side), block == null ? null : id(block),
                Availability.AVAILABLE, 301, 3000);
    }

    private static ResourceLocation id(String value) { return ResourceLocation.parse(value); }

    private static String envelope(String version, String nodes, String edges, String media) {
        return "{\"schemaVersion\":" + version + ",\"nodes\":" + nodes + ",\"edges\":" + edges + ",\"media\":" + media + "}";
    }

    private static String array(List<String> elements) { return "[" + String.join(",", elements) + "]"; }

    private static String repeated(String element, int count) { return array(java.util.Collections.nCopies(count, element)); }

    private static String edge(int id, int from, int to) {
        return """
                {"id":%d,"from":%d,"to":%d,"allow":[],"enabled":true}
                """.formatted(id, from, to);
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
