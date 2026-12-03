package dev.autoui.canvas;

import org.junit.jupiter.api.Test;

import java.awt.Font;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertTrue;

class ChineseFontTest {
    @Test
    void coversAllChineseGlyphsInBuiltInLabels() throws Exception {
        try (var ttf = asset("font/autoui_cjk.ttf"); var labels = asset("lang/zh_cn.json")) {
            var font = Font.createFont(Font.TRUETYPE_FONT, ttf);
            var text = new String(labels.readAllBytes(), StandardCharsets.UTF_8);
            var missing = text.codePoints().distinct().filter(ChineseFontTest::isChinese)
                    .filter(codePoint -> !font.canDisplay(codePoint))
                    .mapToObj(Character::toString).collect(Collectors.joining());
            assertTrue(missing.isEmpty(), () -> "Glyphs missing from AutoUI CJK: " + missing);
        }
    }

    private static InputStream asset(String path) {
        return Objects.requireNonNull(ChineseFontTest.class.getResourceAsStream("/assets/autoui/" + path), path);
    }

    private static boolean isChinese(int codePoint) {
        return Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN
                || codePoint >= 0x3000 && codePoint <= 0x303f
                || codePoint >= 0xff00 && codePoint <= 0xffef;
    }
}
