package dev.autoui.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LineOverviewOverlayTest {
    @Test
    void scrolledRowsStillResolveToTheCorrectLineAtVanillaMinimumSize() {
        var overview = new LineOverviewOverlay();
        overview.open();
        var initial = overview.layout(38, 43, 320, 240, 8);
        assertEquals(4, initial.rows());
        assertTrue(initial.x() + initial.width() < 320);
        assertTrue(initial.y() + initial.height() < 240);
        assertEquals(0, initial.rowAt(45, 70));
        assertEquals(-1, initial.rowAt(45, 100), "the gap between rows is not clickable");

        for (int i = 0; i < 8; i++) assertTrue(overview.scroll(43, 240, -1, 8));
        var scrolled = overview.layout(38, 43, 320, 240, 8);
        assertEquals(4, scrolled.rowAt(45, 70));
        assertEquals(7, scrolled.rowAt(45, 180));
        assertEquals(0, overview.layout(38, 43, 320, 240, 2).first());

        overview.close();
        assertFalse(overview.scroll(43, 240, 1, 8));
        overview.open();
        assertEquals(0, overview.layout(38, 43, 320, 240, 8).first());
    }
}
