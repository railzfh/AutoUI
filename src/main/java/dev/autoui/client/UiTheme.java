package dev.autoui.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;
import dev.autoui.AutoUi;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.network.chat.Component;
import net.minecraft.server.packs.resources.ResourceManager;
import net.neoforged.fml.loading.FMLPaths;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class UiTheme {
    static final String INDUSTRIAL = "industrial", CONTRAST = "contrast";

    public enum Color {
        BACKGROUND(0xff0b1219, 0xff070a10), CANVAS(0xff101922, 0xff0e121b), PANEL(0xff141e28, 0xff10141d),
        SURFACE(0xff1a2733, 0xff1c2330), HOVER(0xff223646, 0xff2d374b), LINE(0xff2b3b49, 0xff51627c),
        GRID(0xff26384a, 0xff34425a), TEXT(0xffedf3f7, 0xffffffff), MUTED(0xff9aafbf, 0xffc9d5ea),
        ACCENT(0xff68e1cc, 0xff7fffe1), ITEM(0xffedb077, 0xffffc078), NUMBER(0xff8eadf2, 0xffb8c8ff),
        SIGNAL(0xffbc9cfc, 0xffddb6ff), ALERT(0xffff897f, 0xffff917f), TRACK(0xff2b3b49, 0xff4b5873),
        ENERGY(0xfff2c14e, 0xfff2c14e), FLUID(0xff39c6d8, 0xff39c6d8), CHEMICAL(0xfff47ecc, 0xffff9be0);

        final int industrial;
        final int contrast;
        Color(int industrial, int contrast) { this.industrial = industrial; this.contrast = contrast; }
    }

    private static final Logger LOG = LogUtils.getLogger();
    private final int[] values = new int[Color.values().length];
    private final String id;
    private Component name;

    private UiTheme(String id) {
        this.id = id;
        name = id.equals(INDUSTRIAL) || id.equals(CONTRAST)
                ? Component.translatable("autoui.theme." + id) : Component.literal(id);
        for (var color : Color.values()) {
            values[color.ordinal()] = id.equals(CONTRAST) ? color.contrast : color.industrial;
        }
    }

    public static List<UiTheme> available(ResourceManager resources) {
        var themes = new ArrayList<UiTheme>();
        themes.add(load(resources, INDUSTRIAL));
        themes.add(load(resources, CONTRAST));
        resources.listResources("themes", path -> path.getNamespace().equals(AutoUi.ID) &&
                        path.getPath().matches("themes/[a-z0-9_-]{1,30}\\.json"))
                .keySet().stream().sorted().map(path -> path.getPath().substring(7, path.getPath().length() - 5))
                .filter(id -> !id.equals(INDUSTRIAL) && !id.equals(CONTRAST)).map(id -> load(resources, id))
                .filter(theme -> theme != null).forEach(themes::add);
        return themes;
    }

    private static UiTheme load(ResourceManager resources, String id) {
        var theme = new UiTheme(id);
        boolean builtin = id.equals(INDUSTRIAL) || id.equals(CONTRAST);
        var path = ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "themes/" + id + ".json");
        var resource = resources.getResource(path);
        if (resource.isEmpty()) return builtin ? theme : null;
        try (var reader = resource.get().openAsReader()) {
            JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
            if (!json.has("version") || json.get("version").getAsInt() != 1) return builtin ? theme : null;
            var name = json.get("name");
            if (name != null && name.isJsonPrimitive() && name.getAsJsonPrimitive().isString()) {
                var text = name.getAsString().strip();
                if (!text.isEmpty() && text.length() <= 32) theme.name = Component.literal(text);
            }
            for (var color : Color.values()) {
                var value = json.get(color.name().toLowerCase(Locale.ROOT));
                if (value != null && value.isJsonPrimitive() && value.getAsString().matches("#[0-9a-fA-F]{6}")) {
                    theme.values[color.ordinal()] = 0xff000000 | Integer.parseInt(value.getAsString().substring(1), 16);
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.warn("Cannot read AutoUI theme {}, using the built-in palette", path, e);
            return builtin ? new UiTheme(id) : null;
        }
        return theme;
    }

    public String id() { return id; }
    public Component name() { return name; }
    public int get(Color color) { return values[color.ordinal()]; }

    public static String preferred() {
        try {
            var path = preferencePath();
            return Files.isRegularFile(path) ? Files.readString(path).strip() : INDUSTRIAL;
        } catch (IOException e) {
            LOG.warn("Cannot read the AutoUI theme preference", e);
            return INDUSTRIAL;
        }
    }

    public static void savePreference(String id) {
        try {
            var path = preferencePath();
            Files.createDirectories(path.getParent());
            Files.writeString(path, id + "\n");
        } catch (IOException e) {
            LOG.warn("Cannot save the AutoUI theme preference", e);
        }
    }

    private static Path preferencePath() {
        return FMLPaths.CONFIGDIR.get().resolve("autoui-theme.txt");
    }
}
