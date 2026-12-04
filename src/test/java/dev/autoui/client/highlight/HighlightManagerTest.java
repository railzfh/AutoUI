package dev.autoui.client.highlight;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static dev.autoui.client.highlight.HighlightTarget.Kind.CONTROLLER;
import static dev.autoui.client.highlight.HighlightTarget.Kind.FAULT;
import static dev.autoui.client.highlight.HighlightTarget.Kind.SOURCE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HighlightManagerTest {
    private static final String OVERWORLD = "minecraft:overworld";
    private static final String NETHER = "minecraft:the_nether";
    private final AtomicLong clock = new AtomicLong(1_000);
    private final HighlightManager manager = new HighlightManager(clock::get);

    @Test
    void defaultPinExpiresAtExactlyFifteenSeconds() {
        manager.pin(target(OVERWORLD, 0));
        assertEquals(16_000, manager.activeForDimension(OVERWORLD).getFirst().expiresAtMs());

        clock.set(15_999);
        assertFalse(manager.activeForDimension(OVERWORLD).isEmpty());
        clock.set(16_000);
        assertTrue(manager.activeForDimension(OVERWORLD).isEmpty());
    }

    @Test
    void expiryAdditionDoesNotWrapNearTheEndOfTheClock() {
        clock.set(Long.MAX_VALUE - 1);
        manager.pin(target(OVERWORLD, 0));

        assertEquals(Long.MAX_VALUE, manager.activeForDimension(OVERWORLD).getFirst().expiresAtMs());
        clock.set(Long.MAX_VALUE);
        assertTrue(manager.activeForDimension(OVERWORLD).isEmpty());
    }

    @Test
    void refreshingASpotReplacesItsKindLabelAndExpiryInThatDimension() {
        manager.pin(target(OVERWORLD, 0));
        manager.pin(target(NETHER, 0));
        clock.set(1_040);
        manager.pin(new HighlightTarget(OVERWORLD, 0, 64, 0, FAULT, "Full input", -1));

        assertEquals(List.of(new HighlightTarget(OVERWORLD, 0, 64, 0, FAULT, "Full input", 16_040)),
                manager.activeForDimension(OVERWORLD));
        assertEquals(16_000, manager.activeForDimension(NETHER).getFirst().expiresAtMs());
        clock.set(16_000);
        assertTrue(manager.activeForDimension(NETHER).isEmpty());
        assertEquals(FAULT, manager.activeForDimension(OVERWORLD).getFirst().kind());
    }

    @Test
    void evictsLeastRecentlyPinnedSpotWhenTheGlobalCapacityIsFull() {
        manager.pin(target(NETHER, 0));
        for (int x = 0; x < 15; x++) manager.pin(target(OVERWORLD, x));

        manager.pin(target(NETHER, 0));
        manager.pin(target(OVERWORLD, 15));

        var overworld = manager.activeForDimension(OVERWORLD);
        assertEquals(15, overworld.size());
        assertEquals(1, manager.activeForDimension(NETHER).size());
        assertTrue(overworld.stream().anyMatch(target -> target.x() == 15));
        assertFalse(overworld.stream().anyMatch(target -> target.x() == 0));
    }

    @Test
    void clearsPinsInAllDimensions() {
        manager.pin(target(OVERWORLD, 0));
        manager.pin(target(NETHER, 0));

        manager.clear();

        assertTrue(manager.isEmpty());
        assertTrue(manager.activeForDimension(OVERWORLD).isEmpty());
        assertTrue(manager.activeForDimension(NETHER).isEmpty());
    }

    @Test
    void prunesAtInclusiveThreeDimensionalRadiusFromBlockCenter() {
        manager.pin(target(OVERWORLD, 0));
        manager.pin(target(OVERWORLD, -1));
        manager.pin(target(NETHER, 0));

        manager.pruneReached(OVERWORLD, 0.5, 67.0, 0.5, 2.5);

        assertEquals(List.of(-1), manager.activeForDimension(OVERWORLD)
                .stream().map(HighlightTarget::x).toList());
        assertEquals(1, manager.activeForDimension(NETHER).size());
    }

    @Test
    void ignoresInvalidReachRadii() {
        manager.pin(target(OVERWORLD, 0));
        manager.pruneReached(OVERWORLD, 0.5, 64.5, 0.5, -2.5);
        manager.pruneReached(OVERWORLD, 0.5, 64.5, 0.5, Double.NaN);
        manager.pruneReached(OVERWORLD, 0.5, 64.5, 0.5, Double.POSITIVE_INFINITY);
        assertEquals(1, manager.activeForDimension(OVERWORLD).size());
    }

    @Test
    void controllerCanBeLocatedEvenWhenAlreadyStandingNextToIt() {
        manager.pin(new HighlightTarget(OVERWORLD, 0, 64, 0, CONTROLLER, "Controller", 0));
        manager.pruneReached(OVERWORLD, 1.5, 64.5, 0.5, 2.5);
        assertEquals(CONTROLLER, manager.activeForDimension(OVERWORLD).getFirst().kind());

        clock.set(16_000);
        assertTrue(manager.activeForDimension(OVERWORLD).isEmpty());
    }

    @Test
    void activeResultsAreReadOnlySnapshots() {
        manager.pin(target(OVERWORLD, 0));
        var active = manager.activeForDimension(OVERWORLD);
        assertThrows(UnsupportedOperationException.class, active::clear);

        manager.clear();
        assertEquals(1, active.size());
    }

    private static HighlightTarget target(String dimensionId, int x) {
        return new HighlightTarget(dimensionId, x, 64, 0, SOURCE, "Input chest", 0);
    }
}
