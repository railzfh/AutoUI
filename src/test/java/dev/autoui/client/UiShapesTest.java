package dev.autoui.client;

import com.mojang.datafixers.util.Pair;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.server.packs.resources.ResourceProvider;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UiShapesTest {
    @Test
    void clampsRadiusUsingTheSmallerDimensionWithoutAllowingNegativeRadii() {
        assertEquals(2, UiShapes.clampRadius(9, 5, 20));
        assertEquals(2, UiShapes.clampRadius(5, 9, 20));
        assertEquals(3, UiShapes.clampRadius(12, 12, 3));
        assertEquals(0, UiShapes.clampRadius(3, 4, -1));
        assertEquals(0, UiShapes.clampRadius(3, 1, 3));
        assertEquals(0, UiShapes.clampRadius(-3, 7, 3));
    }

    @Test
    void rasterFallbackRetainsLegacyIntegerBandsAndColor() {
        int ink = 0x88554433;
        var bands = new ArrayList<Band>();
        UiShapes.rasterRound((x, y, w, h, c) -> bands.add(new Band(x, y, w, h, c)),
                10, 20, 10, 9, 4, ink);
        assertEquals(List.of(
                new Band(10, 24, 10, 1, ink),
                new Band(12, 20, 6, 1, ink), new Band(12, 28, 6, 1, ink),
                new Band(10, 21, 10, 1, ink), new Band(10, 27, 10, 1, ink),
                new Band(10, 22, 10, 1, ink), new Band(10, 26, 10, 1, ink),
                new Band(10, 23, 10, 1, ink), new Band(10, 25, 10, 1, ink)
        ), bands);
    }

    @Test
    void rasterFallbackSkipsEmptyBoundsAndDrawsNegativeRadiusAsSquare() {
        var bands = new ArrayList<Band>();
        UiShapes.RectSink sink = (x, y, w, h, c) -> bands.add(new Band(x, y, w, h, c));
        UiShapes.rasterRound(sink, 6, 8, 0, 4, 3, -1);
        UiShapes.rasterRound(sink, 6, 8, 4, 2, -1, -1);
        assertEquals(List.of(new Band(6, 8, 4, 2, -1)), bands);
    }

    @Test
    void reloadClearsThePreviousShaderAndIgnoresSupersededLoadCallbacks() {
        var slot = new UiShaders.LoadSlot<String>();
        assertNull(slot.loaded());
        var first = slot.begin();
        first.accept("first shader");
        assertEquals("first shader", slot.loaded());

        var next = slot.begin();
        assertNull(slot.loaded(), "a failed reload must leave the renderer unavailable");
        first.accept("superseded shader");
        assertNull(slot.loaded());

        next.accept("replacement shader");
        assertEquals("replacement shader", slot.loaded());
    }

    @Test
    void missingShaderDoesNotRegisterOrTouchGraphics() {
        var shaders = new ArrayList<Pair<ShaderInstance, Consumer<ShaderInstance>>>();
        UiShaders.registerShader(new RegisterShadersEvent(ResourceProvider.EMPTY, shaders));
        assertTrue(shaders.isEmpty());
        assertFalse(UiShaders.round(null, 0, 0, 12, 10, 3, -1));
        assertFalse(UiShaders.frame(null, 0, 0, 12, 10, 3, -1, 0xff101922));
        assertFalse(UiShaders.dot(null, 0, 0, 3, -1));
        assertFalse(UiShaders.pulse(null, 0, 0, 0x40ffffff, -1));
    }

    private record Band(int x, int y, int width, int height, int color) {}
}
