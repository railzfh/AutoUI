package dev.autoui.client.registrar;

import com.google.gson.JsonParser;
import dev.autoui.logistics.registry.RelativeFace;
import org.junit.jupiter.api.Test;

import java.awt.Font;
import java.awt.font.FontRenderContext;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RegistrarLayoutTest {
    @Test
    void sixTabsAndAPageOfChoicesFitAtGuiScaleThree() {
        for (int width : List.of(320, 427, 640)) {
            for (int height : List.of(180, 240, 360)) {
                var layout = RegistrarLayout.create(width, height);
                var tabs = layout.tabs(6);
                assertTrue(layout.rows() >= 2);
                assertTrue(tabs.getFirst().x() >= 8);
                assertTrue(tabs.getLast().right() <= width - 8);
                for (int i = 1; i < tabs.size(); i++) {
                    assertTrue(tabs.get(i - 1).right() < tabs.get(i).x());
                }
                assertTrue(layout.row(layout.rows() - 1).bottom() < layout.footerY());
                assertTrue(layout.footerY() + 20 < height);
            }
        }
    }

    @Test
    void shrinkageClampsThePageToItsLastAvailableRow() {
        var layout = RegistrarLayout.create(427, 240);
        var entries = java.util.stream.IntStream.range(0, layout.rows() * 2 + 1).boxed().toList();
        assertEquals(List.of(entries.getLast()), layout.slice(entries, 10));
        assertEquals(List.of(0), layout.slice(List.of(0), 10));
        assertEquals(List.of(), layout.slice(List.of(), 10));
    }

    @Test
    void allSixRelativeFacesRemainReachableInTheNetAtMinimumSize() {
        var layout = RegistrarLayout.create(320, 180);
        var net = layout.faces();
        var front = net.get(RelativeFace.FRONT);
        assertEquals(6, net.size());
        assertEquals(6, new HashSet<>(net.values()).size());
        assertTrue(net.get(RelativeFace.LEFT).right() < front.x());
        assertTrue(net.get(RelativeFace.RIGHT).x() > front.right());
        assertTrue(net.get(RelativeFace.BACK).x() > net.get(RelativeFace.RIGHT).right());
        assertTrue(net.get(RelativeFace.UP).bottom() < front.y());
        assertTrue(net.get(RelativeFace.DOWN).y() > front.bottom());
        for (var box : net.values()) {
            assertTrue(box.width() >= 50 && box.height() >= 18);
            assertTrue(box.x() >= layout.left() && box.right() <= layout.left() + layout.width());
            assertTrue(box.y() >= RegistrarLayout.ROW_Y && box.bottom() <= layout.footerY());
        }
    }

    @Test
    void allSixTranslatedTabNamesFitAtTheTargetGuiScale() throws Exception {
        var tabs = RegistrarLayout.create(427, 240).tabs(6);
        var names = List.of("scope", "tags", "arrays", "rebind", "highlight", "delete");
        var metrics = new FontRenderContext(null, true, true);
        for (var locale : List.of("en_us", "zh_cn")) {
            var fontFile = locale.equals("en_us") ? "noto_sans_semibold.ttf" : "autoui_cjk.ttf";
            try (var file = asset("font/" + fontFile);
                 var reader = new InputStreamReader(asset("lang/" + locale + ".json"), StandardCharsets.UTF_8)) {
                var font = Font.createFont(Font.TRUETYPE_FONT, file).deriveFont(10.5f);
                var catalog = JsonParser.parseReader(reader).getAsJsonObject();
                for (int i = 0; i < names.size(); i++) {
                    var label = catalog.get("autoui.registrar.tab." + names.get(i)).getAsString();
                    assertTrue(font.getStringBounds(label, metrics).getWidth() <= tabs.get(i).width() - 8, label);
                }
            }
        }
    }

    private static InputStream asset(String name) {
        return java.util.Objects.requireNonNull(RegistrarLayoutTest.class.getResourceAsStream("/assets/autoui/" + name));
    }
}
