package dev.autoui.client.registrar;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

record WandVisualPreferences(boolean controller, boolean range) {
    static final WandVisualPreferences DEFAULT = new WandVisualPreferences(false, false);

    static WandVisualPreferences load(Path file) throws IOException {
        if (!Files.isRegularFile(file)) return DEFAULT;
        var settings = new Properties();
        try (var reader = Files.newBufferedReader(file)) {
            settings.load(reader);
        }
        return new WandVisualPreferences(Boolean.parseBoolean(settings.getProperty("controller")),
                Boolean.parseBoolean(settings.getProperty("range")));
    }

    void save(Path file) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        var settings = new Properties();
        settings.setProperty("controller", Boolean.toString(controller));
        settings.setProperty("range", Boolean.toString(range));
        try (var writer = Files.newBufferedWriter(file)) {
            settings.store(writer, "AutoUI registrar overlays");
        }
    }
}
