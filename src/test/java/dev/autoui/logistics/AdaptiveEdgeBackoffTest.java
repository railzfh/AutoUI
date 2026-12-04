package dev.autoui.logistics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AdaptiveEdgeBackoffTest {
    @Test
    void aDeferredEdgeDoesNotAliasAnotherEdgeAcrossAWordBoundary() {
        var backoff = new AdaptiveEdgeBackoff(130);
        for (int tick : new int[]{20, 40}) {
            backoff.begin(tick);
            backoff.observe(66, "empty", true, 8, 20);
        }
        assertEquals(2, backoff.multiplier(66));
        assertEquals(1, backoff.multiplier(2));
        assertTrue(backoff.due(2));
    }

    @Test
    void aCapBetweenTiersDoesNotProduceAnInvalidWireMultiplier() {
        var backoff = new AdaptiveEdgeBackoff(48);
        for (int tick = 20; tick <= 200; tick += 20) {
            backoff.begin(tick);
            if (backoff.due(47)) backoff.observe(47, "empty", true, 3, 20);
        }
        assertEquals(2, backoff.multiplier(47));
        assertEquals(1, backoff.multiplier(0));
    }

    @Test
    void aQueuedWakeOnlyTakesEffectAfterTheWritingTick() {
        var backoff = new AdaptiveEdgeBackoff(130);
        for (int tick : new int[]{20, 40}) {
            backoff.begin(tick);
            backoff.observe(2, "empty", true, 8, 20);
            backoff.observe(129, "empty", true, 8, 20);
        }
        backoff.wakeNext(129, 60);
        assertTrue(backoff.begin(60).isEmpty());
        assertFalse(backoff.due(129));
        assertArrayEquals(new int[]{129}, backoff.begin(61).stream().toArray());
        assertTrue(backoff.due(129));
        assertFalse(backoff.due(2));
        assertEquals(1, backoff.deferredCount());
    }
}
