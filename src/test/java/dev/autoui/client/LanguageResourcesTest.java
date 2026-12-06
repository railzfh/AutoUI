package dev.autoui.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LanguageResourcesTest {
    private static final Pattern PLACEHOLDER = Pattern.compile("%(?:\\d+\\$)?s|%%");

    @Test
    void languagesCoverTheSameKeysAndFormatArguments() throws IOException {
        var english = language("en_us");
        var chinese = language("zh_cn");
        assertEquals(english.keySet(), chinese.keySet());
        for (var key : english.keySet()) {
            var expected = PLACEHOLDER.matcher(english.get(key).getAsString()).results().map(MatchResult::group).toList();
            var actual = PLACEHOLDER.matcher(chinese.get(key).getAsString()).results().map(MatchResult::group).toList();
            assertEquals(expected, actual, key);
        }
    }

    @Test
    void bothLanguagesExplainGraphBlockersAndTheSupportedBlueprintVersions() throws IOException {
        for (var locale : List.of("en_us", "zh_cn")) {
            var catalog = language(locale);
            for (var reason : List.of("none", "unauthorized", "controller_required", "empty_graph", "invalid_graph",
                    "no_enabled_edge", "unloaded", "missing", "inaccessible", "edge_fault")) {
                var key = "autoui.live.blocking." + reason;
                assertTrue(catalog.has(key) && !catalog.get(key).getAsString().isBlank(), locale + ": " + key);
            }
            var legacy = "autoui.blueprint.legacy_version";
            assertTrue(catalog.has(legacy), locale + ": " + legacy);
            var message = catalog.get(legacy).getAsString();
            for (var version : List.of("v1 ", "v11", "v13")) {
                assertTrue(message.contains(version), locale + ": missing " + version + " in " + legacy);
            }
            for (var key : List.of("autoui.blueprint.scan.invalid_clipboard", "autoui.blueprint.scan.status.invalid_requirements")) {
                assertTrue(catalog.has(key), locale + ": " + key);
                var formats = catalog.get(key).getAsString();
                assertTrue(formats.contains("v12") && formats.contains("v13"), locale + ": supported formats missing in " + key);
            }
        }
    }

    @Test
    void bothLanguagesNameTheWandItsTabsAndServerFeedback() throws IOException {
        for (var locale : List.of("en_us", "zh_cn")) {
            var catalog = language(locale);
            for (var key : List.of("item.autoui.device_registrar", "item.autoui.device_registrar.tooltip",
                    "autoui.registrar.tab.scope", "autoui.registrar.tab.tags", "autoui.registrar.tab.arrays",
                    "autoui.registrar.tab.rebind", "autoui.registrar.tab.highlight", "autoui.registrar.tab.delete")) {
                assertTrue(catalog.has(key) && !catalog.get(key).getAsString().isBlank(), locale + ": " + key);
            }
            for (var reason : List.of("denied", "unavailable", "stale", "invalid", "limit", "held", "horizontal_only",
                    "type_mismatch", "occupied", "registered", "tags_updated", "front_updated", "array_joined", "rebound",
                    "delete_hint", "unregistered")) {
                var key = "autoui.registrar.feedback." + reason;
                assertTrue(catalog.has(key) && !catalog.get(key).getAsString().isBlank(), locale + ": " + key);
            }
        }
    }

    @Test
    void bothLanguagesDistinguishTheBlueprintPreviewViews() throws IOException {
        for (var locale : List.of("en_us", "zh_cn")) {
            var catalog = language(locale);
            var edges = "autoui.blueprint.scan.show_edges";
            var devices = "autoui.blueprint.scan.show_devices";
            for (var key : List.of(edges, devices)) {
                assertTrue(catalog.has(key) && !catalog.get(key).getAsString().isBlank(), locale + ": " + key);
            }
            assertTrue(!catalog.get(edges).getAsString().equals(catalog.get(devices).getAsString()), locale);
        }
    }

    private static JsonObject language(String locale) throws IOException {
        var path = "/assets/autoui/lang/" + locale + ".json";
        try (var reader = new InputStreamReader(Objects.requireNonNull(
                LanguageResourcesTest.class.getResourceAsStream(path), path), StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        }
    }
}
