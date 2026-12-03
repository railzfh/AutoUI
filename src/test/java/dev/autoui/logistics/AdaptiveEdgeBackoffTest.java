package dev.autoui.logistics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AdaptiveEdgeBackoffTest {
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
        var backoff = new AdaptiveEdgeBackoff(48);
        long neighbors = 1L << 2 | 1L << 47;
        for (int tick : new int[]{20, 40}) {
            backoff.begin(tick);
            backoff.observe(2, "empty", true, 8, 20);
            backoff.observe(47, "empty", true, 8, 20);
        }
        backoff.wakeNext(1L << 47, 60);
        assertEquals(0, backoff.begin(60));
        assertFalse(backoff.due(47));
        assertEquals(1L << 47, backoff.begin(61));
        assertTrue(backoff.due(47));
        assertFalse(backoff.due(2));
        assertEquals(neighbors & ~(1L << 47), backoff.deferred());
    }
}
