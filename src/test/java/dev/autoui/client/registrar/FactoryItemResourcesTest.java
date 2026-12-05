package dev.autoui.client.registrar;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FactoryItemResourcesTest {
    private static final List<String> UPGRADES = List.of("upgrade_chip", "range_card_t1", "range_card_t2");
    private static final String ASSETS = "/assets/autoui/";

    @Test
    void orientedBlockModelsSelectTheCorrectFrontAndTopForEveryState() throws IOException {
        assertVariants("factory_controller", Map.of("", "factory_controller"));
        assertVariants("stock_relay", Map.of(",powered=false", "stock_relay", ",powered=true", "stock_relay_on"));
        assertBlockModel("factory_controller", "factory_controller", "factory_controller_front", "factory_controller_top");
        assertBlockModel("stock_relay", "stock_relay", "stock_relay_front", "stock_relay_top");
        assertBlockModel("stock_relay_on", "stock_relay", "stock_relay_front_on", "stock_relay_top_on");
        for (var id : List.of("factory_controller", "stock_relay")) {
            assertEquals("autoui:block/" + id, json(ASSETS + "models/item/" + id + ".json").get("parent").getAsString());
        }
    }

    @Test
    void controllerFrontKeepsTheFourFrameAnimation() throws IOException {
        assertTexture("block/factory_controller_front", 64);
        var animation = json(ASSETS + "textures/block/factory_controller_front.png.mcmeta").getAsJsonObject("animation");
        assertEquals(24, animation.get("frametime").getAsInt());
        assertTrue(animation.get("interpolate").getAsBoolean());
        assertEquals(JsonParser.parseString("[0,1,2,3,2,1]"), animation.getAsJsonArray("frames"));
    }

    @Test
    void upgradesHaveGeneratedItemModelsWithTheirOwnSprites() throws IOException {
        for (var id : UPGRADES) {
            var model = json(ASSETS + "models/item/" + id + ".json");
            assertEquals("minecraft:item/generated", model.get("parent").getAsString());
            assertEquals("autoui:item/" + id, model.getAsJsonObject("textures").get("layer0").getAsString());
            assertTexture("item/" + id, 16);
        }
    }

    @Test
    void allSixItemsHaveSurvivalRecipesWithVanillaIngredients() throws IOException {
        for (var id : List.of("factory_controller", "stock_relay", "device_registrar", "upgrade_chip", "range_card_t1",
                "range_card_t2")) {
            var recipe = json("/data/autoui/recipe/" + id + ".json");
            assertEquals("minecraft:crafting_shaped", recipe.get("type").getAsString(), id);
            assertEquals("autoui:" + id, recipe.getAsJsonObject("result").get("id").getAsString());
            assertEquals(1, recipe.getAsJsonObject("result").get("count").getAsInt());
            var ingredients = recipe.getAsJsonObject("key").entrySet();
            assertTrue(ingredients.stream().allMatch(entry ->
                    entry.getValue().getAsJsonObject().get("item").getAsString().startsWith("minecraft:")), id);
        }
    }

    private static void assertVariants(String id, Map<String, String> models) throws IOException {
        var variants = json(ASSETS + "blockstates/" + id + ".json").getAsJsonObject("variants");
        var rotations = Map.of("north", 0, "east", 90, "south", 180, "west", 270);
        assertEquals(models.size() * rotations.size(), variants.size(), id);
        for (var model : models.entrySet()) {
            for (var rotation : rotations.entrySet()) {
                var key = "facing=" + rotation.getKey() + model.getKey();
                var variant = variants.getAsJsonObject(key);
                assertNotNull(variant, key);
                assertEquals("autoui:block/" + model.getValue(), variant.get("model").getAsString(), key);
                assertEquals(rotation.getValue(), variant.has("y") ? variant.get("y").getAsInt() : 0, key);
            }
        }
    }

    private static void assertBlockModel(String model, String id, String front, String top) throws IOException {
        var json = json(ASSETS + "models/block/" + model + ".json");
        assertEquals("minecraft:block/orientable_with_bottom", json.get("parent").getAsString());
        var textures = json.getAsJsonObject("textures");
        for (var face : Map.of("front", front, "top", top, "side", id + "_side", "bottom", id + "_bottom").entrySet()) {
            var sprite = "block/" + face.getValue();
            assertEquals("autoui:" + sprite, textures.get(face.getKey()).getAsString());
            assertTexture(sprite, "factory_controller_front".equals(front) && "front".equals(face.getKey()) ? 64 : 16);
        }
    }

    private static void assertTexture(String path, int height) throws IOException {
        try (var stream = resource(ASSETS + "textures/" + path + ".png")) {
            var sprite = ImageIO.read(stream);
            assertNotNull(sprite, path);
            assertEquals(16, sprite.getWidth(), path);
            assertEquals(height, sprite.getHeight(), path);
        }
    }

    private static JsonObject json(String path) throws IOException {
        try (var reader = new InputStreamReader(resource(path), StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        }
    }

    private static InputStream resource(String path) {
        var stream = FactoryItemResourcesTest.class.getResourceAsStream(path);
        assertNotNull(stream, path);
        return stream;
    }
}
