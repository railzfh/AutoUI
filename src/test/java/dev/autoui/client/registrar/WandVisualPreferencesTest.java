package dev.autoui.client.registrar;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WandVisualPreferencesTest {
    @Test
    void savingEitherOverlayDoesNotResetTheOther(@TempDir Path dir) throws Exception {
        var file = dir.resolve("visuals.properties");
        new WandVisualPreferences(true, false).save(file);
        assertEquals(new WandVisualPreferences(true, false), WandVisualPreferences.load(file));
        new WandVisualPreferences(true, true).save(file);
        assertEquals(new WandVisualPreferences(true, true), WandVisualPreferences.load(file));
        new WandVisualPreferences(false, true).save(file);
        assertEquals(new WandVisualPreferences(false, true), WandVisualPreferences.load(file));
    }
}
