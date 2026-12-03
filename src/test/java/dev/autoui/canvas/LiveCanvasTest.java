package dev.autoui.canvas;

import dev.autoui.logistics.LiveLineNetwork.ControlSource;
import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.LiveLineNetwork.Route;
import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.media.MediaLinkSpec;
import dev.autoui.logistics.media.MediaSnapshot;
import org.junit.jupiter.api.Test;
import java.util.List;
import static dev.autoui.canvas.CanvasModel.Type.ENERGY;
import static dev.autoui.canvas.CanvasModel.Type.FLUID;
import static dev.autoui.canvas.CanvasModel.Type.ITEM;
import static dev.autoui.canvas.CanvasModel.Type.NUMBER;
import static dev.autoui.canvas.CanvasModel.Kind.*;
import static dev.autoui.logistics.LiveLineNetwork.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class LiveCanvasTest {
    @Test
    void projectsIndependentMediaPortsAndArrangesThemWithoutCoveringOtherNodes() {
        var projection = new LiveCanvas();
        var graph = projection.graph();
        var energyHalf = mediaLink(MediaKind.ENERGY, false);
        var energy = mediaLink(MediaKind.ENERGY, true);
        var fluid = mediaLink(MediaKind.FLUID, true);
        assertTrue(projection.sync(true, true, true, true, Route.FURNACE, ControlSource.TARGET,
                new MediaSnapshot(energyHalf, MediaSnapshot.EMPTY.fluid())));
        assertEquals(5, graph.nodes().size(), "unpaired binding still has a node");
        assertEquals(List.of(ITEM, ITEM, NUMBER), graph.edges().stream().map(e -> graph.type(e.from())).toList());

        var media = new MediaSnapshot(energy, fluid);
        assertTrue(projection.sync(true, true, true, true, Route.FURNACE, ControlSource.TARGET, media));
        assertEquals(List.of(ITEM, ITEM, NUMBER, ENERGY, FLUID), graph.edges().stream().map(e -> graph.type(e.from())).toList());
        assertFalse(projection.sync(true, true, true, true, Route.FURNACE, ControlSource.TARGET, media));
        assertNonOverlapping(graph);
        CanvasLayout.arrange(graph, 168, 152);
        assertNonOverlapping(graph);
        assertTrue(projection.sync(false, false, false, false, Route.DISCONNECTED, ControlSource.NONE,
                new MediaSnapshot(MediaSnapshot.EMPTY.energy(), fluid)));
        CanvasLayout.arrange(graph, 168, 152);
        projection.sync(false, false, false, false, Route.DISCONNECTED, ControlSource.NONE, media);
        assertNonOverlapping(graph);
    }

    private static MediaSnapshot.Link mediaLink(MediaKind kind, boolean paired) {
        var from = new MediaSnapshot.Port(new MediaLinkSpec.Endpoint(10, 60, 15, MediaLinkSpec.Side.NORTH),
                null, Availability.AVAILABLE, 500, 1000);
        var to = paired ? new MediaSnapshot.Port(new MediaLinkSpec.Endpoint(12, 60, 15, MediaLinkSpec.Side.SOUTH),
                null, Availability.AVAILABLE, 0, 1000) : new MediaSnapshot.Port(null, null, Availability.UNBOUND, -1, -1);
        return new MediaSnapshot.Link(kind, from, to, kind.defaultBudget(), null, false, null, 0, 0, 0);
    }

    private static void assertNonOverlapping(CanvasModel graph) {
        var nodes = List.copyOf(graph.nodes());
        for (int i = 0; i < nodes.size(); i++) {
            for (int j = i + 1; j < nodes.size(); j++) {
                var a = nodes.get(i);
                var b = nodes.get(j);
                assertTrue(Math.abs(a.x() - b.x()) >= 168 || Math.abs(a.y() - b.y()) >= 152,
                        () -> a.kind() + " overlaps " + b.kind());
            }
        }
        double left = nodes.stream().mapToDouble(CanvasModel.Node::x).min().orElseThrow();
        double top = nodes.stream().mapToDouble(CanvasModel.Node::y).min().orElseThrow();
        double right = nodes.stream().mapToDouble(CanvasModel.Node::x).max().orElseThrow() + 168;
        double bottom = nodes.stream().mapToDouble(CanvasModel.Node::y).max().orElseThrow() + 152;
        var view = new Viewport();
        view.fit(left, top, right, bottom, 480, 359);
        assertTrue(view.toScreen(left, top).x() >= 0 && view.toScreen(left, top).y() >= 0);
        assertTrue(view.toScreen(right, bottom).x() <= 480 && view.toScreen(right, bottom).y() <= 359);
    }

    @Test
    void pulseRequiresARealMoveOrRecentRateWhileWaitingAndStopsForKnownStalls() {
        assertTrue(LiveCanvas.isFlowing(true, MOVED, 2));
        assertTrue(LiveCanvas.isFlowing(true, SEARCHING, 2));
        assertFalse(LiveCanvas.isFlowing(true, WAITING, 0));
        assertFalse(LiveCanvas.isFlowing(false, MOVED, 2));
        for (var status : List.of(BLOCKED, HELD, UNAVAILABLE, EMPTY, REJECTED)) {
            assertFalse(LiveCanvas.isFlowing(true, status, 2), status.name());
        }
    }

    @Test
    void diagnosticRefreshDoesNotRebuildLayoutAndTopologyContainsOnlyBoundConnections() {
        var projection = new LiveCanvas();
        projection.sync(true, false, false, false, Route.DIRECT, ControlSource.NONE);
        var source = projection.graph().nodes().stream().filter(n -> n.kind() == SOURCE).findFirst().orElseThrow();
        source.move(22, 30);
        assertTrue(projection.graph().edges().isEmpty());
        assertFalse(projection.sync(true, false, false, false, Route.DIRECT, ControlSource.NONE));
        projection.sync(true, true, true, true, Route.FURNACE, ControlSource.TARGET);
        assertEquals(List.of(FOUNDRY, STORAGE, RULE), projection.graph().edges().stream()
                .map(e -> projection.graph().node(e.to().nodeId()).kind()).toList());
        assertEquals(22.0, projection.graph().node(source.id()).x());
        assertEquals(30.0, projection.graph().node(source.id()).y());
        projection.sync(true, true, false, false, Route.DIRECT, ControlSource.NONE);
        assertEquals(1, projection.graph().edges().size());
        assertEquals(2, projection.graph().nodes().size());
    }

    @Test
    void onlyBoundItemPortsCanRequestRoutesAndAnIdleFurnaceRemainsVisible() {
        var projection = new LiveCanvas();
        projection.sync(true, false, true, true, Route.DISCONNECTED, ControlSource.NONE);
        var nodes = projection.graph().nodes();
        var source = nodes.stream().filter(n -> n.kind() == SOURCE).findFirst().orElseThrow();
        var target = nodes.stream().filter(n -> n.kind() == STORAGE).findFirst().orElseThrow();
        var furnace = nodes.stream().filter(n -> n.kind() == FOUNDRY).findFirst().orElseThrow();
        var relay = nodes.stream().filter(n -> n.kind() == RULE).findFirst().orElseThrow();
        assertEquals(470.0, relay.x());
        assertEquals(196.0, relay.y(), "default relay leaves a 44px corridor below the 152px live Output card");
        assertNull(projection.routeFor(source.port("items_out"), target.port("items_in")));
        projection.sync(true, true, true, true, Route.DISCONNECTED, ControlSource.TARGET);
        assertEquals(Route.DIRECT, projection.routeFor(target.port("items_in"), source.port("items_out")));
        assertEquals(Route.FURNACE, projection.routeFor(source.port("items_out"), furnace.port("items_in")));
        assertEquals(Route.FURNACE, projection.routeFor(furnace.port("items_out"), target.port("items_in")));
        assertNull(projection.routeFor(furnace.port("items_out"), furnace.port("items_in")));
        assertNull(projection.routeFor(target.port("level_out"), relay.port("level_in")));
        assertEquals(1, projection.graph().edges().size(), "the relay connection stays");
        assertTrue(projection.sync(true, true, true, true, Route.DIRECT, ControlSource.TARGET));
        assertEquals(2, projection.graph().edges().size());
        assertSame(furnace, projection.graph().node(furnace.id()));
    }

    @Test
    void controlPortsSwitchBetweenSourceTargetAndUnwiredWithoutDroppingRelayNode() {
        var projection = new LiveCanvas();
        projection.sync(true, false, false, true, Route.DISCONNECTED, ControlSource.NONE);
        var source = projection.graph().nodes().stream().filter(n -> n.kind() == SOURCE).findFirst().orElseThrow();
        var target = projection.graph().nodes().stream().filter(n -> n.kind() == STORAGE).findFirst().orElseThrow();
        var relay = projection.graph().nodes().stream().filter(n -> n.kind() == RULE).findFirst().orElseThrow();
        relay.move(320, 210);
        assertTrue(projection.graph().edges().isEmpty(), "unwired relay keeps node with no blue edge");
        assertTrue(projection.editable(source.port("level_out")));
        assertTrue(projection.editable(relay.port("level_in")));
        assertFalse(projection.editable(target.port("level_out")), "unbound target cannot be wired");
        assertEquals(ControlSource.SOURCE, projection.controlSourceFor(source.port("level_out"), relay.port("level_in")));
        assertEquals(ControlSource.SOURCE, projection.controlSourceFor(relay.port("level_in"), source.port("level_out")));
        assertNull(projection.controlSourceFor(target.port("level_out"), relay.port("level_in")));
        assertNull(projection.controlSourceFor(source.port("items_out"), relay.port("level_in")));

        assertTrue(projection.sync(true, true, false, true, Route.DIRECT, ControlSource.SOURCE));
        assertEquals(2, projection.graph().edges().size());
        assertTrue(projection.graph().edges().stream()
                .anyMatch(e -> e.from().equals(source.port("level_out")) && e.to().equals(relay.port("level_in"))));
        assertEquals(ControlSource.TARGET, projection.controlSourceFor(target.port("level_out"), relay.port("level_in")));
        assertEquals(ControlSource.TARGET, projection.controlSourceFor(relay.port("level_in"), target.port("level_out")));
        assertNull(projection.controlSourceFor(source.port("level_out"), target.port("level_out")));
        assertFalse(projection.editable(relay.port("enable_out")));

        assertTrue(projection.sync(true, true, false, true, Route.DIRECT, ControlSource.TARGET));
        assertTrue(projection.graph().edges().stream()
                .anyMatch(e -> e.from().equals(target.port("level_out")) && e.to().equals(relay.port("level_in"))));
        assertTrue(projection.sync(true, true, false, true, Route.DIRECT, ControlSource.NONE));
        assertEquals(1, projection.graph().edges().size(), "item route stays while blue cable disconnects");
        assertSame(relay, projection.graph().node(relay.id()), "unwired relay stays visible");
        assertEquals(320.0, relay.x());
        assertEquals(210.0, relay.y());
        assertFalse(projection.sync(true, true, false, true, Route.DIRECT, ControlSource.NONE));

        assertTrue(projection.sync(true, true, false, false, Route.DIRECT, ControlSource.NONE));
        assertFalse(projection.editable(source.port("level_out")));
        assertFalse(projection.editable(target.port("level_out")));
    }
}
