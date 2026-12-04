package dev.autoui.canvas.blueprint;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;

/**
 * Blueprint serialization and object conversion for NeoForge's built-in Gson library.
 */
final class GsonBlueprintBackend {
    private static final Gson PRETTY_GSON = new GsonBuilder()
            .disableHtmlEscaping()
            .setPrettyPrinting()
            .create();
    private static final Gson COMPACT_GSON = new GsonBuilder()
            .disableHtmlEscaping()
            .create();

    private GsonBlueprintBackend() {}

    static String stringify(WorkflowBlueprint blueprint, boolean pretty) {
        var text = new BoundedText();
        try (var output = (pretty ? PRETTY_GSON : COMPACT_GSON).newJsonWriter(text)) {
            WorkflowBlueprintJson.write(blueprint, output);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return text.json();
    }

    static Object fromJsonObject(JsonObject obj) {
        checkShape(obj, 0, new BlueprintJson.Budget());
        var text = new BoundedText();
        try (var output = COMPACT_GSON.newJsonWriter(text)) {
            COMPACT_GSON.toJson(obj, output);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return BlueprintJson.parse(text.json());
    }

    private static void checkShape(JsonElement element, int depth, BlueprintJson.Budget budget) {
        budget.value(depth);
        if (element == null) return;
        if (element.isJsonArray()) {
            for (var item : element.getAsJsonArray()) checkShape(item, depth + 1, budget);
        } else if (element.isJsonObject()) {
            for (var entry : element.getAsJsonObject().entrySet()) checkShape(entry.getValue(), depth + 1, budget);
        }
    }

    private static final class BoundedText extends Writer {
        private final StringBuilder content = new StringBuilder();

        private void reserve(int count) {
            if (count > WorkflowBlueprint.MAX_JSON_LENGTH - content.length()) {
                throw new BlueprintJson.JsonSyntaxException("Blueprint JSON exceeds the 2 MiB limit");
            }
        }

        @Override
        public void write(char[] chars, int start, int count) {
            reserve(count);
            content.append(chars, start, count);
        }

        @Override
        public void write(String text, int start, int count) {
            reserve(count);
            content.append(text, start, start + count);
        }

        @Override
        public void write(int c) {
            reserve(1);
            content.append((char) c);
        }

        @Override public void flush() {}
        @Override public void close() {}

        private String json() {
            String result = content.toString();
            if (!WorkflowBlueprint.fitsJsonBudget(result)) {
                throw new BlueprintJson.JsonSyntaxException("Invalid UTF-8 blueprint JSON or exceeds the 2 MiB limit");
            }
            return result;
        }
    }
}
