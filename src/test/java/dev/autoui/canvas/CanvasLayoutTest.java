package dev.autoui.canvas;

import dev.autoui.logistics.LiveLineNetwork.ControlSource;
import dev.autoui.logistics.LiveLineNetwork.Route;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static dev.autoui.canvas.CanvasModel.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class CanvasLayoutTest {
    @TempDir Path folder;

    @Test
    void keepsLegacyFileForLineOneAndIsolatesOtherLines() throws Exception {
        var legacy = folder.resolve("world.properties");
        var first = CanvasLayout.fileForLine(legacy, "line-1");
        var second = CanvasLayout.fileForLine(legacy, "line-2");
        assertEquals(legacy, first);
        assertNotEquals(first, second);
        assertEquals(folder, second.getParent());
        var layout = new CanvasLayout();
        layout.move(FOUNDRY, 21, 5);
        layout.write(first);
        assertEquals(new Viewport.Point(21, 5), CanvasLayout.read(first).position(FOUNDRY, 0, 0));
        assertEquals(new Viewport.Point(0, 0), CanvasLayout.read(second).position(FOUNDRY, 0, 0));
        assertNull(CanvasLayout.fileForLine(legacy, "../other-world"));
    }

    @Test
    void restoresNodeAfterReloadAndRetainsViewportAnchorAtANewSize() throws Exception {
        var layout = new CanvasLayout();
        layout.move(FOUNDRY, 31.5, -12);
        var viewport = new Viewport();
        viewport.pan(40, -30);
        viewport.zoomAt(200, 150, 1.5);
        var center = viewport.toGraph(200, 150);
        layout.capture(viewport, 400, 300);
        var file = folder.resolve("layout.properties");
        layout.write(file);

        var loaded = CanvasLayout.read(file);
        var graph = new LiveCanvas(loaded);
        graph.sync(true, true, true, false, Route.FURNACE, ControlSource.NONE);
        var furnace = graph.graph().nodes().stream().filter(n -> n.kind() == FOUNDRY).findFirst().orElseThrow();
        assertEquals(31.5, furnace.x());
        assertEquals(-12, furnace.y());
        var restored = new Viewport();
        assertTrue(loaded.restore(restored, 800, 640));
        assertEquals(center, restored.toGraph(400, 320));
        assertEquals(1.5, restored.zoom());
    }

    @Test
    void rejectsNonfiniteOverlargeAndUnknownVersionValues() throws Exception {
        var file = folder.resolve("layout.properties");
        Files.writeString(file, "version=1\nSOURCE=NaN,5\nFOUNDRY=60000,0\nview=12,13,0\n");
        var result = CanvasLayout.read(file);
        assertEquals(new Viewport.Point(0, 0), result.position(SOURCE, 0, 0));
        assertEquals(new Viewport.Point(235, 0), result.position(FOUNDRY, 235, 0));
        assertFalse(result.restore(new Viewport(), 100, 100));
        Files.writeString(file, "version=100\nSOURCE=50,12\n");
        assertEquals(new Viewport.Point(0, 0), CanvasLayout.read(file).position(SOURCE, 0, 0));
    }
}
