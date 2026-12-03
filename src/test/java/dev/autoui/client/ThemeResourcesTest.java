package dev.autoui.client;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.autoui.client.UiTheme.Color;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ThemeResourcesTest {
    private static final Set<String> LEGACY_THEMES = Set.of("industrial", "contrast");

    @Test
    void packagesBothNewThemesWithTheirDisplayNames() throws IOException, URISyntaxException {
        var themes = loadThemes();
        assertTrue(themes.keySet().containsAll(Set.of("laboratory", "terminal")), themes.keySet()::toString);
        assertEquals("Laboratory", themes.get("laboratory").get("name").getAsString());
        assertEquals("Terminal", themes.get("terminal").get("name").getAsString());
    }

    @Test
    void everyThemeUsesVersionOneAndHasAValidDisplayName() throws IOException, URISyntaxException {
        var themes = loadThemes();
        for (var language : List.of("en_us", "zh_cn")) {
            var translations = loadTranslations(language);
            themes.forEach((id, theme) -> {
                var version = theme.get("version");
                assertTrue(version != null && version.isJsonPrimitive() && version.getAsJsonPrimitive().isNumber()
                        && "1".equals(version.getAsString()), id + " version");
                var name = theme.get("name");
                if (name == null && LEGACY_THEMES.contains(id)) name = translations.get("autoui.theme." + id);
                var text = requireString(name, id + " name").strip();
                assertTrue(!text.isEmpty() && text.length() <= 32 && text.codePoints().noneMatch(Character::isISOControl),
                        id + " name");
            });
        }
    }

    @Test
    void everyThemeSuppliesAllSemanticRgbColors() throws IOException, URISyntaxException {
        loadThemes().forEach((id, theme) -> {
            for (var color : Color.values()) {
                colorValue(id, theme, color);
            }
        });
    }

    @Test
    void textAndSemanticLabelsHaveContrastOnTheirBackgrounds() throws IOException, URISyntaxException {
        loadThemes().forEach((id, theme) -> {
            boolean legacy = LEGACY_THEMES.contains(id);
            var foregrounds = legacy ? List.of(Color.TEXT, Color.MUTED, Color.CHEMICAL)
                    : List.of(Color.TEXT, Color.MUTED, Color.ACCENT, Color.ITEM, Color.NUMBER, Color.SIGNAL,
                            Color.ENERGY, Color.FLUID, Color.CHEMICAL, Color.ALERT);
            var backgrounds = legacy ? List.of(Color.CANVAS, Color.PANEL)
                    : List.of(Color.BACKGROUND, Color.CANVAS, Color.PANEL, Color.SURFACE, Color.HOVER);
            for (var background : backgrounds) {
                double base = luminance(colorValue(id, theme, background));
                for (var foreground : foregrounds) {
                    double ink = luminance(colorValue(id, theme, foreground));
                    double ratio = (Math.max(base, ink) + 0.05) / (Math.min(base, ink) + 0.05);
                    assertTrue(ratio >= 4.5, () -> id + " " + foreground + " on " + background + ": " + ratio);
                }
            }
        });
    }

    @Test
    void chemicalWiresHaveADistinctMagentaAccentInEachTheme() throws IOException, URISyntaxException {
        loadThemes().forEach((id, theme) -> {
            int rgb = colorValue(id, theme, Color.CHEMICAL);
            int red = (rgb >> 16) & 0xff, green = (rgb >> 8) & 0xff, blue = rgb & 0xff;
            assertTrue(red > green && blue > green, id + " chemical");
            assertTrue(rgb != colorValue(id, theme, Color.SIGNAL), id + " chemical differs from relay signal");
        });
    }

    @Test
    void badgeTonesRemainReadableOnNormalAndHoveredBackgrounds() throws IOException, URISyntaxException {
        loadThemes().forEach((id, theme) -> {
            for (var background : List.of(Color.PANEL, Color.HOVER)) {
                double base = luminance(colorValue(id, theme, background));
                for (var foreground : List.of(Color.ACCENT, Color.MUTED, Color.ITEM, Color.ALERT, Color.NUMBER, Color.ENERGY)) {
                    double ink = luminance(colorValue(id, theme, foreground));
                    double ratio = (Math.max(base, ink) + 0.05) / (Math.min(base, ink) + 0.05);
                    assertTrue(ratio >= 4.5, () -> id + " badge " + foreground + " on " + background + ": " + ratio);
                }
            }
        });
    }

    private static Map<String, JsonObject> loadThemes() throws IOException, URISyntaxException {
        var resource = ThemeResourcesTest.class.getResource("/assets/autoui/themes");
        assertNotNull(resource);
        var themes = new TreeMap<String, JsonObject>();
        try (var files = Files.newDirectoryStream(Path.of(resource.toURI()), "*.json")) {
            for (var file : files) {
                String name = file.getFileName().toString();
                assertTrue(name.matches("[a-z0-9_-]{1,30}\\.json"), name);
                try (var reader = Files.newBufferedReader(file, UTF_8)) {
                    themes.put(name.substring(0, name.length() - 5), JsonParser.parseReader(reader).getAsJsonObject());
                }
            }
        }
        return themes;
    }

    private static JsonObject loadTranslations(String language) throws IOException {
        try (var input = ThemeResourcesTest.class.getResourceAsStream("/assets/autoui/lang/" + language + ".json")) {
            assertNotNull(input);
            return JsonParser.parseReader(new InputStreamReader(input, UTF_8)).getAsJsonObject();
        }
    }

    private static String requireString(JsonElement value, String field) {
        assertTrue(value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString(), field);
        return value.getAsString();
    }

    private static int colorValue(String id, JsonObject theme, Color color) {
        String key = color.name().toLowerCase(Locale.ROOT);
        var value = theme.get(key);
        if (value == null && LEGACY_THEMES.contains(id) && (color == Color.ENERGY || color == Color.FLUID)) {
            return id.equals("contrast") ? color.contrast : color.industrial;
        }
        String raw = requireString(value, id + " " + key);
        assertTrue(raw.matches("#[0-9A-Fa-f]{6}"), id + " " + key + ": " + raw);
        return Integer.parseInt(raw.substring(1), 16);
    }

    private static double luminance(int rgb) {
        return 0.2126 * linear(rgb >> 16) + 0.7152 * linear(rgb >> 8) + 0.0722 * linear(rgb);
    }

    private static double linear(int channel) {
        double srgb = (channel & 0xff) / 255.0;
        return srgb <= 0.04045 ? srgb / 12.92 : Math.pow((srgb + 0.055) / 1.055, 2.4);
    }
}
