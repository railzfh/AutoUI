package dev.autoui.canvas;

import org.junit.jupiter.api.Test;

import static dev.autoui.canvas.CanvasModel.ConnectResult.*;
import static dev.autoui.canvas.CanvasModel.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class CanvasModelTest {
    @Test
    void mediaOutputsConnectOnlyToInputsOfTheirOwnResource() {
        var graph = new CanvasModel();
        var energy = graph.add(ENERGY_SOURCE, 0, 0).port("energy_out");
        var fluid = graph.add(FLUID_SOURCE, 0, 200).port("fluid_out");
        var battery = graph.add(ENERGY_TARGET, 235, 0).port("energy_in");
        var tank = graph.add(FLUID_TARGET, 235, 200).port("fluid_in");
        var chest = graph.add(STORAGE, 470, 0).port("items_in");
        var rule = graph.add(RULE, 470, 200);
        var machine = graph.add(MACHINE, 470, 400);
        assertEquals(TYPE_MISMATCH, graph.canConnect(fluid, battery));
        assertEquals(TYPE_MISMATCH, graph.canConnect(energy, tank));
        assertEquals(TYPE_MISMATCH, graph.canConnect(fluid, chest));
        assertEquals(TYPE_MISMATCH, graph.canConnect(energy, rule.port("level_in")));
        assertEquals(TYPE_MISMATCH, graph.canConnect(energy, machine.port("enable_in")));
        assertEquals(CONNECTED, graph.connect(energy, battery));
        assertEquals(CONNECTED, graph.connect(fluid, tank));
    }

    @Test
    void resourceAndControlPortsOnlyAcceptTheirOwnTypeAndDirection() {
        var graph = new CanvasModel();
        var source = graph.add(SOURCE, 0, 0);
        var receiver = graph.add(STORAGE, 300, 0);
        var rule = graph.add(RULE, 150, 150);
        assertEquals(CONNECTED, graph.connect(source.port("items_out"), receiver.port("items_in")));
        assertEquals(TYPE_MISMATCH, graph.connect(source.port("items_out"), rule.port("level_in")));
        assertEquals(TYPE_MISMATCH, graph.connect(source.port("level_out"), receiver.port("items_in")));
        assertEquals(CONNECTED, graph.connect(source.port("level_out"), rule.port("level_in")));
        assertEquals(INPUT_OCCUPIED, graph.connect(receiver.port("level_out"), rule.port("level_in")));
        graph.disconnect(graph.edges().getLast());
        assertEquals(CONNECTED, graph.connect(receiver.port("level_out"), rule.port("level_in")));
        assertEquals(WRONG_DIRECTION, graph.connect(receiver.port("items_in"), source.port("items_out")));
    }

    @Test
    void anOccupiedInputIsPreservedAndRemovingNodesClearsIncidentEdges() {
        var graph = new CanvasModel();
        var first = graph.add(SOURCE, 0, 0);
        var second = graph.add(SOURCE, 0, 100);
        var storage = graph.add(STORAGE, 300, 0);
        assertEquals(CONNECTED, graph.connect(first.port("items_out"), storage.port("items_in")));
        assertEquals(INPUT_OCCUPIED, graph.connect(second.port("items_out"), storage.port("items_in")));
        graph.remove(first.id());
        assertTrue(graph.edges().isEmpty());
        assertEquals(CONNECTED, graph.connect(second.port("items_out"), storage.port("items_in")));
    }

    @Test
    void rejectsSameNodeConnectionsAndCanRemoveAnIndividualCable() {
        var graph = new CanvasModel();
        var machine = graph.add(MACHINE, 0, 0);
        var storage = graph.add(STORAGE, 300, 0);
        assertEquals(SAME_NODE, graph.connect(machine.port("items_out"), machine.port("items_in")));
        assertEquals(CONNECTED, graph.connect(machine.port("items_out"), storage.port("items_in")));
        graph.disconnect(graph.edges().getFirst());
        assertTrue(graph.edges().isEmpty());
        assertEquals(2, graph.nodes().size());
    }

    @Test
    void demoContainsARealInspectableBottleneckAndBothKindsOfConnections() {
        var graph = CanvasModel.demo();
        assertEquals(5, graph.nodes().size());
        var fault = graph.nodes().stream().filter(n -> n.status() == CanvasModel.Status.BLOCKED).findFirst().orElseThrow();
        assertEquals(STORAGE, fault.kind());
        assertTrue(graph.edges().stream().anyMatch(e -> e.to().nodeId() == fault.id()));
        assertTrue(graph.edges().stream().anyMatch(e -> graph.type(e.from()) == CanvasModel.Type.SIGNAL));
    }

    @Test
    void zoomAnchorsThePointUnderThePointerEvenAfterPanning() {
        var view = new Viewport();
        view.pan(75, -25);
        var graph = view.toGraph(245, 120);
        view.zoomAt(245, 120, 1.35);
        var after = view.toScreen(graph.x(), graph.y());
        assertEquals(245, after.x(), 1E-8);
        assertEquals(120, after.y(), 1E-8);
        view.zoomAt(245, 120, 1000);
        assertTrue(view.zoom() <= 2.5);
    }

    @Test
    void fitKeepsTheWholeGraphVisibleAndCentersIt() {
        var view = new Viewport();
        view.fit(10, 20, 510, 270, 600, 400);
        var start = view.toScreen(10, 20);
        var end = view.toScreen(510, 270);
        assertTrue(start.x() >= 0 && start.y() >= 0);
        assertTrue(end.x() <= 600 && end.y() <= 400);
        assertEquals(300, (start.x() + end.x()) / 2, 1E-8);
        assertEquals(200, (start.y() + end.y()) / 2, 1E-8);
    }
}
