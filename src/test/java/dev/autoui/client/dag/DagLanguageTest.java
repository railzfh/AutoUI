package dev.autoui.client.dag;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.awt.Font;
import java.awt.font.FontRenderContext;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DagLanguageTest {
    @Test
    void bothLanguagesExplainEveryContractDiagnosticWithoutShowingRawWireKeys() throws Exception {
        for (var locale : List.of("en_us", "zh_cn")) {
            var catalog = catalog(locale);
            for (var status : List.of("ok", "running", "paused", "blocked", "rejected", "cycle", "unavailable",
                    "limit", "denied", "stale", "invalid", "held", "lost", "hold_fluid", "unknown")) {
                label(catalog, "status." + status);
            }
        }
    }

    @Test
    void bothLanguagesNameEachLayerAndDistinguishFilterSamplingAndTransferUnits() throws Exception {
        for (var locale : List.of("en_us", "zh_cn")) {
            var catalog = catalog(locale);
            for (var key : List.of("layer.all", "layer.item", "layer.fluid", "layer.energy",
                    "record_type", "source_face", "target_face", "confirm_edge",
                    "set_held_tooltip.item", "set_held_tooltip.fluid", "unit.item", "unit.fluid", "unit.energy")) {
                label(catalog, key);
            }
        }
    }

    @Test
    void toolbarAndEdgeActionsFitTheirMinimumVisualTracksInBothLanguages() throws Exception {
        Font latin;
        try (var file = asset("font/noto_sans_semibold.ttf")) {
            latin = Font.createFont(Font.TRUETYPE_FONT, file).deriveFont(10.5f);
        }
        var metrics = new FontRenderContext(null, true, true);
        for (var locale : List.of("en_us", "zh_cn")) {
            var catalog = catalog(locale);
            for (int width : new int[] {320, 427}) {
                var frame = DagLayout.frame(width, 240);
                var toolbar = frame.toolbarControls();
                assertFits(catalog, locale, latin, metrics, toolbar.get(1).width(), "add_node");
                assertFits(catalog, locale, latin, metrics, toolbar.get(2).width(), "connect");
                assertFits(catalog, locale, latin, metrics, toolbar.get(3).width(), "quick_connect");
                assertFits(catalog, locale, latin, metrics, toolbar.get(4).width(), "start", "stop");
                assertFits(catalog, locale, latin, metrics, toolbar.get(5).width(), "theme.industrial",
                        "theme.contrast", "theme.laboratory", "theme.terminal");
                assertFits(catalog, locale, latin, metrics, toolbar.get(6).width(), "back");
                var tabs = frame.layerControls();
                assertFits(catalog, locale, latin, metrics, tabs.get(0).width(), "layer.all");
                assertFits(catalog, locale, latin, metrics, tabs.get(1).width(), "layer.item");
                assertFits(catalog, locale, latin, metrics, tabs.get(2).width(), "layer.fluid");
                assertFits(catalog, locale, latin, metrics, tabs.get(3).width(), "layer.energy");
                assertFits(catalog, locale, latin, metrics, frame.inspector().width() - 12, "confirm_edge", "remove_node");
                int cell = frame.inspectorRow(91).getFirst().width();
                assertFits(catalog, locale, latin, metrics, cell, "set_held", "clear_filter", "bind_relay",
                        "clear_relay", "pause_edge", "enable_edge", "remove");
            }
        }
    }

    private static void assertFits(JsonObject catalog, String locale, Font font, FontRenderContext metrics,
                                   int control, String... labels) {
        for (var key : labels) {
            String label = label(catalog, key);
            double advance = label.codePoints().mapToDouble(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN
                    ? 11 : Math.ceil(font.getStringBounds(Character.toString(cp), metrics).getWidth())).sum();
            assertTrue(advance <= control - 6, () -> locale + " " + key + ": " + advance + " in " + control);
        }
    }

    private static String label(JsonObject catalog, String key) {
        var value = catalog.get("autoui.dag." + key);
        assertNotNull(value, key);
        assertTrue(!value.getAsString().isBlank(), key);
        return value.getAsString();
    }

    private static JsonObject catalog(String locale) throws Exception {
        try (var input = new InputStreamReader(asset("lang/" + locale + ".json"), StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(input).getAsJsonObject();
        }
    }

    private static InputStream asset(String name) {
        return Objects.requireNonNull(DagLanguageTest.class.getResourceAsStream("/assets/autoui/" + name), name);
    }
}
