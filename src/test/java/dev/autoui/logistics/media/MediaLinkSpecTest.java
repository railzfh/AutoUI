package dev.autoui.logistics.media;

import org.junit.jupiter.api.Test;

import java.util.List;

import static dev.autoui.logistics.media.MediaKind.ENERGY;
import static dev.autoui.logistics.media.MediaKind.FLUID;
import static dev.autoui.logistics.media.MediaLinkSpec.Side.EAST;
import static dev.autoui.logistics.media.MediaLinkSpec.Side.WEST;
import static dev.autoui.logistics.media.MediaLinkSpec.Validation.*;
import static dev.autoui.logistics.media.MediaTransferStatus.*;
import static org.junit.jupiter.api.Assertions.*;

class MediaLinkSpecTest {
    private static final MediaLinkSpec.Endpoint SOURCE = new MediaLinkSpec.Endpoint(0, 64, 0, EAST);
    private static final MediaLinkSpec.Endpoint TARGET = new MediaLinkSpec.Endpoint(100, 64, 0, WEST);

    @Test
    void rejectsDifferentFacesOfTheSameBlock() {
        assertEquals(SAME_BLOCK, link(ENERGY, SOURCE, new MediaLinkSpec.Endpoint(0, 64, 0, WEST), 40, null).validate());
    }

    @Test
    void includesExactly128BlocksButRejectsLongerThreeDimensionalLinks() {
        assertEquals(VALID, link(ENERGY, SOURCE, new MediaLinkSpec.Endpoint(128, 64, 0, WEST), 40, null).validate());
        assertEquals(OUT_OF_RANGE, link(ENERGY, SOURCE, new MediaLinkSpec.Endpoint(129, 64, 0, WEST), 40, null).validate());
        assertEquals(OUT_OF_RANGE, link(ENERGY, SOURCE, new MediaLinkSpec.Endpoint(100, 164, 0, WEST), 40, null).validate());
        assertEquals(OUT_OF_RANGE, link(ENERGY, SOURCE, new MediaLinkSpec.Endpoint(128, 64, 1, WEST), 40, null).validate());
    }

    @Test
    void coordinatesFromOppositeIntExtremesDoNotWrapIntoRange() {
        var minimum = new MediaLinkSpec.Endpoint(Integer.MIN_VALUE, 64, 0, EAST);
        var maximum = new MediaLinkSpec.Endpoint(Integer.MAX_VALUE, 64, 0, WEST);

        assertEquals(OUT_OF_RANGE, link(ENERGY, minimum, maximum, 40, null).validate());
    }

    @Test
    void acceptsValidEnergyAndFluidLinksAtTheirDefaultBudgets() {
        var energy = link(ENERGY, SOURCE, TARGET, ENERGY.defaultBudget(), null);
        var fluid = link(FLUID, SOURCE, TARGET, FLUID.defaultBudget(), new MediaLinkSpec.FluidFilter("@mekanism"));

        assertEquals(VALID, energy.validate());
        assertEquals(4096, energy.budget());
        assertEquals(VALID, fluid.validate());
        assertEquals(1000, fluid.budget());
        assertTrue(energy.enabled());
    }

    @Test
    void clipsPersistedBudgetsWithoutTurningZeroIntoTheDefault() {
        assertEquals(4096, link(ENERGY, SOURCE, TARGET, Integer.MAX_VALUE, null).budget());
        assertEquals(1000, link(FLUID, SOURCE, TARGET, 1001, null).budget());
        assertEquals(1, link(FLUID, SOURCE, TARGET, 1, null).budget());
        assertEquals(0, link(FLUID, SOURCE, TARGET, 0, null).budget());
        assertEquals(0, link(ENERGY, SOURCE, TARGET, Integer.MIN_VALUE, null).budget());
    }

    @Test
    void rejectsMissingSideAndAFluidFilterOnAnEnergyLink() {
        assertEquals(INVALID_ENDPOINT,
                link(ENERGY, SOURCE, new MediaLinkSpec.Endpoint(10, 64, 0, null), 40, null).validate());
        assertEquals(INVALID_FILTER, link(ENERGY, SOURCE, TARGET, 40,
                new MediaLinkSpec.FluidFilter("minecraft:water")).validate());
    }

    @Test
    void rejectsMissingKindAndBlankOrOverlongIds() {
        assertEquals(INVALID_KIND, link(null, SOURCE, TARGET, 40, null).validate());
        assertEquals(INVALID_ID, new MediaLinkSpec(" ", ENERGY, SOURCE, TARGET, false, 40, null).validate());
        assertEquals(INVALID_ID, new MediaLinkSpec("x".repeat(25), ENERGY, SOURCE, TARGET, false, 40, null).validate());
    }

    @Test
    void exactAndNamespaceFilterDoNotAcceptPrefixesOfTheWrongField() {
        var exact = new MediaLinkSpec.FluidFilter("minecraft:water");
        var namespace = new MediaLinkSpec.FluidFilter("@mekanism");

        assertTrue(exact.matches("minecraft:water"));
        assertFalse(exact.matches("minecraft:water_extra"));
        assertFalse(exact.matches("example:water"));
        assertTrue(namespace.matches("mekanism:brine"));
        assertFalse(namespace.matches("mekanism_additions:brine"));
        assertFalse(namespace.matches("other:mekanism"));
    }

    @Test
    void rejectsMalformedOrOversizedFilterRules() {
        for (var invalid : List.of("water", "@", "MineCraft:water", "minecraft:", "#minecraft:water",
                "@example:path", "example:" + "x".repeat(250))) {
            assertThrows(IllegalArgumentException.class, () -> new MediaLinkSpec.FluidFilter(invalid));
        }
    }

    @Test
    void mergingDoesNotDependOnCandidateOrder() {
        var order = List.of(UNAVAILABLE, EMPTY, REJECTED, BLOCKED, MOVED);
        for (int i = 0; i < order.size(); i++) {
            for (int j = 0; j <= i; j++) {
                var stronger = order.get(i);
                var weaker = order.get(j);
                assertEquals(stronger, MediaTransferStatus.merge(stronger, weaker));
                assertEquals(stronger, MediaTransferStatus.merge(weaker, stronger));
            }
        }
    }

    private static MediaLinkSpec link(MediaKind kind, MediaLinkSpec.Endpoint source, MediaLinkSpec.Endpoint target,
                                      int budget, MediaLinkSpec.FluidFilter filter) {
        return new MediaLinkSpec("media-1", kind, source, target, true, budget, filter);
    }
}
