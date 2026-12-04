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
    void registrarDisplaySurvivesReachAndExpiryAndClearsWithoutClearingPins() {
        var filtered = new HighlightTarget(OVERWORLD, 0, 64, 0, FAULT, "Registry", 0, 0xFF5010);
        manager.showRegistry(List.of(filtered));
        clock.set(50_000);
        manager.pruneReached(OVERWORLD, 0.5, 64.5, 0.5, 2.5);
        assertEquals(List.of(filtered), manager.activeForDimension(OVERWORLD));

        manager.pin(target(OVERWORLD, 0));
        assertEquals(List.of(SOURCE), manager.activeForDimension(OVERWORLD).stream().map(HighlightTarget::kind).toList());
        manager.showRegistry(List.of());
        assertEquals("Input chest", manager.activeForDimension(OVERWORLD).getFirst().label());
        clock.set(65_000);
        assertTrue(manager.activeForDimension(OVERWORLD).isEmpty());
    }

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
    void usesDefaultDurationForNonPositiveRequests() {
        manager.pin(target(OVERWORLD, 0), 0);
        manager.pin(target(OVERWORLD, 1), -1);

        assertEquals(List.of(16_000L, 16_000L), manager.activeForDimension(OVERWORLD)
                .stream().map(HighlightTarget::expiresAtMs).toList());
    }

    @Test
    void capsPositiveDurationAtSixtySeconds() {
        manager.pin(target(OVERWORLD, 0), Long.MAX_VALUE);
        clock.set(60_999);
        assertFalse(manager.activeForDimension(OVERWORLD).isEmpty());
        clock.set(61_000);
        manager.pruneExpired();
        assertTrue(manager.isEmpty());
    }

    @Test
    void expiryAdditionDoesNotWrapNearTheEndOfTheClock() {
        clock.set(Long.MAX_VALUE - 1);
        manager.pin(target(OVERWORLD, 0), 50);

        assertEquals(Long.MAX_VALUE, manager.activeForDimension(OVERWORLD).getFirst().expiresAtMs());
        clock.set(Long.MAX_VALUE);
        assertTrue(manager.activeForDimension(OVERWORLD).isEmpty());
    }

    @Test
    void refreshingASpotReplacesItsKindLabelAndExpiryInThatDimension() {
        manager.pin(target(OVERWORLD, 0), 50);
        manager.pin(target(NETHER, 0), 500);
        clock.set(1_040);
        manager.pin(new HighlightTarget(OVERWORLD, 0, 64, 0, FAULT, "Full input", -1), 100);
        clock.set(1_050);

        assertEquals(List.of(new HighlightTarget(OVERWORLD, 0, 64, 0, FAULT, "Full input", 1_140)),
                manager.activeForDimension(OVERWORLD));
        assertEquals(SOURCE, manager.activeForDimension(NETHER).getFirst().kind());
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
    void freesExpiredSlotsBeforeEvictingLivePins() {
        for (int x = 0; x < 15; x++) manager.pin(target(OVERWORLD, x));
        manager.pin(target(OVERWORLD, 15), 1);
        clock.incrementAndGet();
        manager.pin(target(OVERWORLD, 16));

        var overworld = manager.activeForDimension(OVERWORLD);
        assertEquals(16, overworld.size());
        assertTrue(overworld.stream().anyMatch(target -> target.x() == 0));
        assertTrue(overworld.stream().anyMatch(target -> target.x() == 16));
        assertFalse(overworld.stream().anyMatch(target -> target.x() == 15));
    }

    @Test
    void clearsExactCoordinatesInOneDimensionOrAllPins() {
        manager.pin(target(OVERWORLD, 0));
        manager.pin(new HighlightTarget(OVERWORLD, 0, 65, 0, SOURCE, "Upper chest", 0));
        manager.pin(new HighlightTarget(OVERWORLD, 0, 64, 1, SOURCE, "South chest", 0));
        manager.pin(target(NETHER, 0));
        manager.clearAt(OVERWORLD, 0, 64, 0);

        assertEquals(List.of("Upper chest", "South chest"), manager.activeForDimension(OVERWORLD)
                .stream().map(HighlightTarget::label).toList());
        assertEquals(1, manager.activeForDimension(NETHER).size());
        manager.clear();
        assertTrue(manager.isEmpty());
    }

    @Test
    void clearsLegacyPinsWithoutDroppingLegacyRegistry() {
        var registryMark = new HighlightTarget(OVERWORLD, 0, 64, 0, FAULT, "Registry", 0);
        manager.showRegistry(List.of(registryMark));
        manager.pin(target(OVERWORLD, 0));
        manager.pin(target(NETHER, 0));

        manager.clearPins();

        assertEquals(List.of(registryMark), manager.activeForDimension(OVERWORLD));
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
