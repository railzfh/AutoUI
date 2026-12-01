package dev.autoui.canvas;

import org.junit.jupiter.api.Test;
import java.util.List;
import static dev.autoui.canvas.CanvasModel.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class LiveCanvasTest {
    @Test
    void diagnosticRefreshDoesNotRebuildLayoutAndTopologyContainsOnlyBoundConnections() {
        var projection = new LiveCanvas();
        projection.sync(true, false, false, false);
        var source = projection.graph().nodes().stream().filter(n -> n.kind() == SOURCE).findFirst().orElseThrow();
        source.move(22, 30);
        assertTrue(projection.graph().edges().isEmpty());
        assertFalse(projection.sync(true, false, false, false));
        projection.sync(true, true, true, true);
        assertEquals(List.of(FOUNDRY, STORAGE, RULE), projection.graph().edges().stream()
                .map(e -> projection.graph().node(e.to().nodeId()).kind()).toList());
        assertEquals(22.0, projection.graph().node(source.id()).x());
        assertEquals(30.0, projection.graph().node(source.id()).y());
        projection.sync(true, true, false, false);
        assertEquals(1, projection.graph().edges().size());
        assertEquals(2, projection.graph().nodes().size());
    }
}
