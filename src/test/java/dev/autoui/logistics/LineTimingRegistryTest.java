package dev.autoui.logistics;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.Level;
import net.neoforged.fml.loading.LoadingModList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class LineTimingRegistryTest {
    @BeforeAll
    static void bootstrapItems() {
        LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void capacityIsSharedAcrossDimensionsAndAnUnboundSlotCanBeReused() {
        var registry = new LineTimingRegistry();
        var released = new LiveLineData.Line(1, "first owner");
        var kept = new LiveLineData.Line(1, "second owner");
        registry.bind(released, Level.OVERWORLD);
        registry.bind(kept, Level.NETHER);
        var keptBinding = kept.timing;
        keptBinding.profiler().recordNanos(8_000);
        for (int i = 2; i < 1024; i++) registry.bind(new LiveLineData.Line(1, ""), Level.OVERWORLD);

        var waiting = new LiveLineData.Line(1, "third owner");
        registry.bind(waiting, Level.END);
        assertNull(waiting.timing);
        assertSame(keptBinding, kept.timing);

        released.releaseTiming();
        registry.bind(waiting, Level.END);
        assertNull(released.timing);
        assertEquals(0, waiting.timing.profiler().snapshot().samples());
        assertEquals(8, kept.timing.profiler().snapshot().lastMicros());
    }
}
