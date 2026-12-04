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
                    "limit", "denied", "stale", "invalid", "held", "lost", "hold_fluid", "threshold_met", "unknown")) {
                label(catalog, "status." + status);
            }
        }
    }

    @Test
    void bothLanguagesNameEachLayerAndDistinguishFilterSamplingAndTransferUnits() throws Exception {
        for (var locale : List.of("en_us", "zh_cn")) {
            var catalog = catalog(locale);
            for (var key : List.of("layer.all", "layer.item", "layer.fluid", "layer.energy", "layer.chemical",
                    "record_type", "source_face", "target_face", "confirm_edge",
                    "set_held_tooltip.item", "set_held_tooltip.fluid", "unit.item", "unit.fluid", "unit.energy",
                    "unit.chemical", "advanced_filter.held_chemical", "advanced_filter.held_chemical_tip",
                    "advanced_filter.cancel_sample", "status.hold_chemical", "xray.backoff")) {
                label(catalog, key);
            }
            assertTrue(label(catalog, "xray.rate.chemical").contains("mB/t"));
        }
    }

    @Test
    void canvasIconsAndEditRejectionsHaveLabelsInBothLanguages() throws Exception {
        for (var locale : List.of("en_us", "zh_cn")) {
            var catalog = catalog(locale);
            for (var control : List.of("undo", "redo", "auto_layout", "copy_rules", "paste_rules", "search",
                    "search_previous", "search_next", "search_locate")) label(catalog, "canvas." + control);
            for (var state : List.of("edit_conflict", "clipboard_stale", "clipboard_medium", "rules_copied", "rules_pasted")) {
                label(catalog, "status." + state);
            }
        }
    }

    @Test
    void bothLanguagesNamePeerDirectionsStatesAndMemberHealth() throws Exception {
        for (var locale : List.of("en_us", "zh_cn")) {
            var catalog = catalog(locale);
            for (var key : List.of("node.tab", "handoff.tab", "array.tab", "handoff.enable", "handoff.disable",
                    "handoff.empty", "handoff.off", "handoff.visible", "handoff.jump",
                    "handoff.direction.upstream", "handoff.direction.downstream", "handoff.direction.bidirectional",
                    "handoff.state.running", "handoff.state.paused", "handoff.state.blocked",
                    "array.round_robin", "array.priority_fill", "array.primary", "array.member.lost",
                    "array.locate", "array.remove", "array.summary", "array.member.healthy", "array.member.missing",
                    "array.member.unloaded", "array.member.inaccessible", "array.member.fault", "status.relay_added")) {
                label(catalog, key);
            }
        }
    }

    @Test
    void handoffAndArrayControlsFitScaleThreeInBothLanguages() throws Exception {
        Font latin;
        try (var file = asset("font/noto_sans_semibold.ttf")) {
            latin = Font.createFont(Font.TRUETYPE_FONT, file).deriveFont(10.5f);
        }
        var metrics = new FontRenderContext(null, true, true);
        for (var locale : List.of("en_us", "zh_cn")) {
            var catalog = catalog(locale);
            for (int width : new int[] {320, 427, 640}) {
                var panel = DagLayout.frame(width, 240).nodeControls();
                var labels = List.of("node.tab", "handoff.tab", "array.tab");
                for (int i = 0; i < labels.size(); i++) {
                    assertTextFits(locale, latin, metrics, panel.tabs().get(i).width() - 2 * DagNodeInspector.TAB_PADDING,
                            label(catalog, labels.get(i)));
                }
                assertFits(catalog, locale, latin, metrics, panel.dispatch().getFirst().width(), "array.rotate");
                assertFits(catalog, locale, latin, metrics, panel.dispatch().getLast().width(), "array.priority");
                assertFits(catalog, locale, latin, metrics, panel.action().width(),
                        "handoff.enable", "handoff.disable");
                assertTextFits(locale, latin, metrics, panel.action().width() - 6,
                        catalog.get("autoui.registrar.tab.bindings").getAsString());
            }
        }
    }

    @Test
    void policyControlsFitAtScaleThreeInBothLanguages() throws Exception {
        Font latin;
        try (var file = asset("font/noto_sans_semibold.ttf")) {
            latin = Font.createFont(Font.TRUETYPE_FONT, file).deriveFont(10.5f);
        }
        var metrics = new FontRenderContext(null, true, true);
        for (int width : new int[] {320, 427, 640}) {
            var frame = DagLayout.frame(width, 240);
            var policy = frame.policyControls();
            for (var locale : List.of("en_us", "zh_cn")) {
                var catalog = catalog(locale);
                assertFits(catalog, locale, latin, metrics, policy.role().getFirst().width(),
                        "policy.role.normal", "policy.role.feedback", "policy.role.overflow");
                assertFits(catalog, locale, latin, metrics, policy.mode().getFirst().width(),
                        "policy.mode.none", "policy.mode.target_below", "policy.mode.source_above");
                assertFits(catalog, locale, latin, metrics, policy.mode().getLast().width(),
                        "policy.percent", "unit.item", "unit.fluid", "unit.energy");
                assertFits(catalog, locale, latin, metrics, policy.apply().width(), "confirm_edge", "policy.apply");
                assertFits(catalog, locale, latin, metrics, frame.inspector().width() - 58,
                        "policy.open", "policy.details", "policy.new_link");
                for (var face : List.of("front", "back", "left", "right", "up", "down")) {
                    var name = label(catalog, "face." + face);
                    assertTextFits(locale, latin, metrics, policy.faces().getFirst().width() - 6, name);
                    assertTextFits(locale, latin, metrics, policy.faces().getLast().width() - 6, name);
                }
                for (var amount : List.of("75%", "1000", "4096")) {
                    assertTextFits(locale, latin, metrics, policy.presets().getFirst().width() - 4, amount);
                }
            }
            int previous = frame.inspector().y() + 19;
            for (var row : List.of(policy.faces(), policy.role(), policy.mode(), policy.amount(),
                    policy.presets(), List.of(policy.apply()))) {
                var left = row.getFirst();
                var right = row.getLast();
                assertTrue(left.y() > previous && left.x() > frame.inspector().x());
                assertTrue(right.right() < frame.inspector().right());
                for (int i = 1; i < row.size(); i++) assertTrue(row.get(i).x() > row.get(i - 1).right());
                previous = left.bottom();
            }
            assertTrue(previous < frame.inspector().bottom());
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
                assertFits(catalog, locale, latin, metrics, toolbar.get(0).width(), "devices");
                assertTextFits(locale, latin, metrics, toolbar.get(1).width() - 2 * DagScreen.PORT_PADDING, label(catalog, "ports"));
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
                assertTrue(tabs.size() == 5, "all media need their own layer tab");
                assertFits(catalog, locale, latin, metrics, tabs.get(4).width(), "layer.chemical.short");
                assertTextFits(locale, latin, metrics, frame.recordType().width() - 6,
                        label(catalog, "record_type").formatted(label(catalog, "layer.chemical")));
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
            assertTextFits(locale, font, metrics, control - 6, label(catalog, key));
        }
    }

    private static void assertTextFits(String locale, Font font, FontRenderContext metrics, int control, String label) {
        double advance = label.codePoints().mapToDouble(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN
                ? 11 : Math.ceil(font.getStringBounds(Character.toString(cp), metrics).getWidth())).sum();
        assertTrue(advance <= control, () -> locale + " " + label + ": " + advance + " in " + control);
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
