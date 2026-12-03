package dev.autoui.canvas;

import dev.autoui.canvas.CanvasCable.Bounds;
import dev.autoui.canvas.Viewport.Point;
import org.junit.jupiter.api.Test;

import java.awt.geom.Rectangle2D;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CanvasCableTest {
    private static final int NODE_W = 168, LIVE_NODE_H = 152;

    @Test
    void inputToRelayCableClearsEnrichmentAndAllLiveCardsInDefaultLayout() {
        var source = card(0, 0);
        var machine = card(235, 0);
        var output = card(470, 0);
        var relay = card(470, 196);
        var allCards = List.of(source, machine, output, relay);
        var sourceStockOut = new Point(167, 80);
        var relayStockIn = new Point(470, 196 + 61);

        assertTrue(crosses(CanvasCable.curve(sourceStockOut, relayStockIn, 1), machine),
                "the original blue cable touches the enrichment card");
        var routed = CanvasCable.avoiding(sourceStockOut, relayStockIn, allCards);
        for (var box : allCards) {
            assertFalse(crossesCard(routed, box, sourceStockOut, relayStockIn),
                    () -> "input->relay cable crosses card " + box);
        }
        assertTrue(routed.stream().anyMatch(p -> p.x() > 235 && p.x() < 403 && p.y() > LIVE_NODE_H),
                "the route goes below the enrichment card toward the relay");
        assertEquals(sourceStockOut, routed.getFirst());
        assertEquals(relayStockIn, routed.getLast());
    }

    @Test
    void outputToRelayCableClearsOutputCardInDefaultLegacyAndTightLayouts() {
        var source = card(0, 0);
        var machine = card(235, 0);
        var output = card(470, 0);
        var outputStockOut = new Point(470 + NODE_W - 1, 61);

        // Default live layout (y = 196): centered through the 44px gap below Output (y = 152).
        var defaultRelay = card(470, 196);
        var defaultRelayIn = new Point(470, 196 + 61);
        var defaultCards = List.of(source, machine, output, defaultRelay);
        var defaultRouted = CanvasCable.avoiding(outputStockOut, defaultRelayIn, defaultCards);
        for (var box : defaultCards) {
            assertFalse(crossesCard(defaultRouted, box, outputStockOut, defaultRelayIn),
                    () -> "default output->relay cable crosses card " + box);
        }
        assertTrue(defaultRouted.stream().anyMatch(p -> p.x() > 470 && p.x() < 638 && p.y() > 164 && p.y() < 184),
                "the horizontal run sits cleanly in the middle of the gap between Output and Relay");
        assertEquals(outputStockOut, defaultRouted.getFirst());
        assertEquals(defaultRelayIn, defaultRouted.getLast());

        // Legacy Alpha.16 saved layout (y = 169): naive curve dipped behind Output's 152px bottom, avoiding keeps it clear.
        var legacyRelay = card(470, 169);
        var legacyRelayIn = new Point(470, 169 + 61);
        var legacyCards = List.of(source, machine, output, legacyRelay);
        assertTrue(crossesCard(CanvasCable.curve(outputStockOut, legacyRelayIn, 1), output, outputStockOut, legacyRelayIn),
                "the unrouted wrap curve clipped the bottom of the 152px Output card");
        var legacyRouted = CanvasCable.avoiding(outputStockOut, legacyRelayIn, legacyCards);
        for (var box : legacyCards) {
            assertFalse(crossesCard(legacyRouted, box, outputStockOut, legacyRelayIn),
                    () -> "legacy output->relay cable crosses card " + box);
        }
        assertTrue(legacyRouted.stream().anyMatch(p -> p.x() > 470 && p.x() < 638 && p.y() > LIVE_NODE_H && p.y() < 169),
                "legacy layout routes cleanly through the 152..169 gap");

        // Tightly dragged Relay (y = 154, only 2px gap): detours outside both cards instead of clipping either card.
        var tightRelay = card(470, 154);
        var tightRelayIn = new Point(470, 154 + 61);
        var tightCards = List.of(source, machine, output, tightRelay);
        var tightRouted = CanvasCable.avoiding(outputStockOut, tightRelayIn, tightCards);
        for (var box : tightCards) {
            assertFalse(crossesCard(tightRouted, box, outputStockOut, tightRelayIn),
                    () -> "tight output->relay cable crosses card " + box);
        }
        assertEquals(outputStockOut, tightRouted.getFirst());
        assertEquals(tightRelayIn, tightRouted.getLast());
    }

    @Test
    void directItemCableDetoursAroundBypassedMachineCard() {
        var source = card(0, 0);
        var machine = card(235, 0);
        var output = card(470, 0);
        var allCards = List.of(source, machine, output);
        var from = new Point(NODE_W - 1, 61);
        var to = new Point(470, 61);

        assertTrue(crosses(CanvasCable.curve(from, to, 1), machine));
        var routed = CanvasCable.avoiding(from, to, allCards);
        for (var box : allCards) {
            assertFalse(crossesCard(routed, box, from, to), () -> "direct bypass cable crosses card " + box);
        }
        assertEquals(from, routed.getFirst());
        assertEquals(to, routed.getLast());
    }

    @Test
    void reverseCableAvoidsBothTheInitialObstructionAndAnAdjacentCard() {
        var from = new Point(635, 75);
        var to = new Point(0, 250);
        var upper = new Bounds(240, -10, 408, 142);
        var lower = new Bounds(225, 146, 393, 298);
        assertTrue(crosses(CanvasCable.curve(from, to, 1), lower));

        var routed = CanvasCable.avoiding(from, to, List.of(upper, lower));
        assertFalse(crosses(routed, upper));
        assertFalse(crosses(routed, lower));
        assertEquals(from, routed.getFirst());
        assertEquals(to, routed.getLast());
    }

    @Test
    void keepsTheOriginalCurveWhenClearAndSamplesPulseByDistance() {
        var from = new Point(0, 0);
        var to = new Point(300, 60);
        var obstacle = new Bounds(100, 100, 268, 252);
        assertEquals(CanvasCable.curve(from, to, 1), CanvasCable.avoiding(from, to, List.of(obstacle)));

        var path = List.of(new Point(0, 0), new Point(0, 80), new Point(20, 80));
        assertEquals(new Point(0, 50), CanvasCable.pointAt(path, .5));
        assertEquals(new Point(10, 80), CanvasCable.pointAt(path, .9));
    }

    private static Bounds card(double x, double y) {
        return new Bounds(x, y, x + NODE_W, y + LIVE_NODE_H);
    }

    private static boolean crossesCard(List<Point> points, Bounds box, Point from, Point to) {
        var rect = new Rectangle2D.Double(box.left(), box.top(), box.right() - box.left(), box.bottom() - box.top());
        for (int i = 1; i < points.size(); i++) {
            var a = points.get(i - 1);
            var b = points.get(i);
            if (i == 1 && a.equals(from) && b.y() == a.y() && b.x() > a.x() && box.contains(from)) {
                if (rect.intersectsLine(Math.max(a.x(), box.right() + 0.001), a.y(), b.x(), b.y())) return true;
                continue;
            }
            if (i == points.size() - 1 && b.equals(to) && a.y() == b.y() && a.x() < b.x() && box.contains(to)) {
                if (rect.intersectsLine(a.x(), a.y(), Math.min(b.x(), box.left() - 0.001), b.y())) return true;
                continue;
            }
            if (rect.intersectsLine(a.x(), a.y(), b.x(), b.y())) return true;
        }
        return false;
    }

    private static boolean crosses(List<Point> points, Bounds box) {
        var rect = new Rectangle2D.Double(box.left(), box.top(), box.right() - box.left(), box.bottom() - box.top());
        for (int i = 1; i < points.size(); i++) {
            var a = points.get(i - 1);
            var b = points.get(i);
            if (rect.intersectsLine(a.x(), a.y(), b.x(), b.y())) return true;
        }
        return false;
    }
}
