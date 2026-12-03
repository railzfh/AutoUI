package dev.autoui.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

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

    private static JsonObject language(String locale) throws IOException {
        var path = "/assets/autoui/lang/" + locale + ".json";
        try (var reader = new InputStreamReader(Objects.requireNonNull(
                LanguageResourcesTest.class.getResourceAsStream(path), path), StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        }
    }
}
