package dev.autoui.canvas;

import dev.autoui.logistics.LiveLineNetwork.Route;
import org.junit.jupiter.api.Test;
import java.util.List;
import static dev.autoui.canvas.CanvasModel.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class LiveCanvasTest {
    @Test
    void diagnosticRefreshDoesNotRebuildLayoutAndTopologyContainsOnlyBoundConnections() {
        var projection = new LiveCanvas();
        projection.sync(true, false, false, false, Route.DIRECT);
        var source = projection.graph().nodes().stream().filter(n -> n.kind() == SOURCE).findFirst().orElseThrow();
        source.move(22, 30);
        assertTrue(projection.graph().edges().isEmpty());
        assertFalse(projection.sync(true, false, false, false, Route.DIRECT));
        projection.sync(true, true, true, true, Route.FURNACE);
        assertEquals(List.of(FOUNDRY, STORAGE, RULE), projection.graph().edges().stream()
                .map(e -> projection.graph().node(e.to().nodeId()).kind()).toList());
        assertEquals(22.0, projection.graph().node(source.id()).x());
        assertEquals(30.0, projection.graph().node(source.id()).y());
        projection.sync(true, true, false, false, Route.DIRECT);
        assertEquals(1, projection.graph().edges().size());
        assertEquals(2, projection.graph().nodes().size());
    }

    @Test
    void onlyBoundItemPortsCanRequestRoutesAndAnIdleFurnaceRemainsVisible() {
        var projection = new LiveCanvas();
        projection.sync(true, false, true, true, Route.DISCONNECTED);
        var nodes = projection.graph().nodes();
        var source = nodes.stream().filter(n -> n.kind() == SOURCE).findFirst().orElseThrow();
        var target = nodes.stream().filter(n -> n.kind() == STORAGE).findFirst().orElseThrow();
        var furnace = nodes.stream().filter(n -> n.kind() == FOUNDRY).findFirst().orElseThrow();
        var relay = nodes.stream().filter(n -> n.kind() == RULE).findFirst().orElseThrow();
        assertNull(projection.routeFor(source.port("items_out"), target.port("items_in")));
        projection.sync(true, true, true, true, Route.DISCONNECTED);
        assertEquals(Route.DIRECT, projection.routeFor(target.port("items_in"), source.port("items_out")));
        assertEquals(Route.FURNACE, projection.routeFor(source.port("items_out"), furnace.port("items_in")));
        assertEquals(Route.FURNACE, projection.routeFor(furnace.port("items_out"), target.port("items_in")));
        assertNull(projection.routeFor(furnace.port("items_out"), furnace.port("items_in")));
        assertNull(projection.routeFor(target.port("level_out"), relay.port("level_in")));
        assertEquals(1, projection.graph().edges().size(), "the relay connection stays");
        assertTrue(projection.sync(true, true, true, true, Route.DIRECT));
        assertEquals(2, projection.graph().edges().size());
        assertSame(furnace, projection.graph().node(furnace.id()));
    }
}
