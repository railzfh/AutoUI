package dev.autoui.client.hud;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RegistrarHudLayoutTest {
    @Test
    void jadeMovesTheCardBelowTheReticleWithoutShiftingTheTextColumn() {
        var normal = RegistrarHudLayout.place(320, 240, 124, 48, false);
        var jade = RegistrarHudLayout.place(320, 240, 124, 48, true);
        assertEquals(normal.x(), jade.x());
        assertTrue(normal.x() > 160);
        assertTrue(normal.y() < 120);
        assertTrue(jade.y() > 120);
        assertEquals(normal.width(), jade.width());
    }

    @Test
    void wideLocalizedTextAndTallCardsStayInsideTheNarrowViewport() {
        var card = RegistrarHudLayout.place(160, 120, 210, 84, true);
        assertTrue(card.x() > 80);
        assertTrue(card.x() + card.width() <= 156);
        assertTrue(card.y() >= 4);
        assertTrue(card.y() + card.height() <= 116);
    }

    @Test
    void tagsWrapUsingGlyphWidthsAndCountTheTagsThatDoNotFit() {
        var rows = RegistrarHudLayout.tags(List.of("Input", "\u51b7\u5374", "Output", "Reserve"), 35,
                text -> text.codePoints().map(cp -> cp > 127 ? 10 : 5).sum());
        assertEquals(List.of("Input", "\u51b7\u5374"), rows.lines());
        assertEquals(2, rows.hidden());
        var compact = RegistrarHudLayout.tags(List.of("A", "B", "C"), 50, text -> text.length() * 5);
        assertEquals(List.of("A, B, C"), compact.lines());
        assertEquals(0, compact.hidden());
    }
}
