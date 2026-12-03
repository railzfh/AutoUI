package dev.autoui.client;

import dev.autoui.logistics.profiling.LineTimingSnapshot;
import net.minecraft.network.chat.contents.TranslatableContents;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class LineTimingTextTest {
    @Test
    void emptyReadingUsesAnExplicitUnmeasuredLabel() {
        var contents = (TranslatableContents) LineTimingText.summary(LineTimingSnapshot.EMPTY).getContents();
        assertEquals("autoui.live.timing.unsampled", contents.getKey());
        assertEquals(0, contents.getArgs().length);
    }

    @Test
    void positiveSubDisplayThresholdMeasurementsAreNotRoundedToZero() {
        assertReading(new LineTimingSnapshot(3, 0, 0.03, 0, 0, 0.00006), "<0.1", "<0.01");
        assertReading(new LineTimingSnapshot(3, 0, 0, 0, 0, 0), "0.0", "0.00");
    }

    @Test
    void aTurnCanConsumeMoreThanOneTickBudget() {
        assertReading(new LineTimingSnapshot(2, 50_000, 52_500, 55_000, 55_000, 105), "52500.0", "105.00");
        assertReading(new LineTimingSnapshot(1, 4_000_000, 4_000_000, 4_000_000, 4_000_000, 8_000),
                "4.0e+06", "8.0e+03");
    }

    private static void assertReading(LineTimingSnapshot timing, String micros, String percent) {
        var contents = (TranslatableContents) LineTimingText.summary(timing).getContents();
        assertEquals("autoui.live.timing.average", contents.getKey());
        assertArrayEquals(new Object[]{micros, percent}, contents.getArgs());
    }
}
