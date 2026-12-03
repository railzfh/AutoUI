package dev.autoui.client;

import dev.autoui.logistics.profiling.LineTimingSnapshot;
import net.minecraft.network.chat.Component;

import java.util.Locale;

final class LineTimingText {
    private LineTimingText() {}

    static Component summary(LineTimingSnapshot timing) {
        if (timing == null || !timing.sampled()) return Component.translatable("autoui.live.timing.unsampled");
        double micros = timing.avgMicros(), percent = timing.tickBudgetPercent();
        return Component.translatable("autoui.live.timing.average",
                micros > 0 && micros < .1 ? "<0.1" : String.format(Locale.ROOT, micros >= 1_000_000 ? "%.1e" : "%.1f", micros),
                percent > 0 && percent < .01 ? "<0.01" : String.format(Locale.ROOT, percent >= 1_000 ? "%.1e" : "%.2f", percent));
    }
}
