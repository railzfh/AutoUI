package dev.autoui.canvas;

import com.google.gson.JsonParser;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.InputStreamReader;
import java.util.Objects;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;

class UiFontConfigTest {
    @ParameterizedTest
    @CsvSource({"ui, noto_sans", "ui_bold, noto_sans_semibold"})
    void oversamplesCjkAtFourWithoutChangingMetricsOrFallbacks(String config, String latinFont) throws IOException {
        var path = "/assets/autoui/font/" + config + ".json";
        var expected = JsonParser.parseString("""
                [
                  { "type": "reference", "id": "minecraft:include/space" },
                  { "type": "ttf", "file": "autoui:%s.ttf", "shift": [0, 0.5], "size": 10.5, "oversample": 4 },
                  { "type": "ttf", "file": "autoui:autoui_cjk.ttf", "shift": [0, 0.5], "size": 11, "oversample": 4 },
                  { "type": "reference", "id": "minecraft:default" }
                ]
                """.formatted(latinFont));
        try (var reader = new InputStreamReader(Objects.requireNonNull(getClass().getResourceAsStream(path), path),
                UTF_8)) {
            assertEquals(expected, JsonParser.parseReader(reader).getAsJsonObject().get("providers"), path);
        }
    }
}
