package dev.autoui.client.registrar;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class DeviceRegistrarResourcesTest {
    @Test
    void survivalRecipeProducesOneRegistrar() throws IOException {
        var recipe = json("/data/autoui/recipe/device_registrar.json");
        assertEquals("minecraft:crafting_shaped", recipe.get("type").getAsString());
        assertEquals("autoui:device_registrar", recipe.getAsJsonObject("result").get("id").getAsString());
        assertEquals(1, recipe.getAsJsonObject("result").get("count").getAsInt());
        for (var ingredient : recipe.getAsJsonObject("key").entrySet()) {
            assertTrue(ingredient.getValue().getAsJsonObject().get("item").getAsString().startsWith("minecraft:"));
        }
        var unlock = json("/data/autoui/advancement/recipes/device_registrar.json");
        assertEquals("autoui:device_registrar",
                unlock.getAsJsonObject("rewards").getAsJsonArray("recipes").get(0).getAsString());
    }

    @Test
    void itemModelResolvesToAnOpaqueSpriteOnATransparentBackground() throws IOException {
        var model = json("/assets/autoui/models/item/device_registrar.json");
        assertEquals("minecraft:item/handheld", model.get("parent").getAsString());
        var texture = model.getAsJsonObject("textures").get("layer0").getAsString().split(":", 2);
        try (var stream = resource("/assets/" + texture[0] + "/textures/" + texture[1] + ".png")) {
            var sprite = ImageIO.read(stream);
            assertNotNull(sprite);
            assertEquals(16, sprite.getWidth());
            assertEquals(16, sprite.getHeight());
            var pixels = sprite.getRGB(0, 0, 16, 16, null, 0, 16);
            assertTrue(java.util.Arrays.stream(pixels).anyMatch(pixel -> (pixel >>> 24) == 0));
            assertTrue(java.util.Arrays.stream(pixels).filter(pixel -> (pixel >>> 24) == 255).distinct().count() >= 4);
        }
    }

    private static JsonObject json(String path) throws IOException {
        try (var reader = new InputStreamReader(resource(path), StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        }
    }

    private static InputStream resource(String path) {
        var stream = DeviceRegistrarResourcesTest.class.getResourceAsStream(path);
        assertNotNull(stream, path);
        return stream;
    }
}
