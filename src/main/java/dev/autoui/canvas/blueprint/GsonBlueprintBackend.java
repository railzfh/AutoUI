package dev.autoui.canvas.blueprint;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Gson-backed JSON codec used whenever NeoForge's built-in Gson library is on the classpath.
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

    static Object parse(String json) {
        try {
            var reader = new JsonReader(new StringReader(json));
            reader.setLenient(false);
            JsonElement root = JsonParser.parseReader(reader);
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new BlueprintJson.JsonSyntaxException("Trailing content after JSON root");
            }
            return toJavaValue(root);
        } catch (JsonParseException | IOException | IllegalStateException | NumberFormatException ex) {
            throw new BlueprintJson.JsonSyntaxException(ex.getMessage());
        }
    }

    static String stringify(Map<String, Object> root, boolean pretty) {
        JsonObject obj = toJsonObject(root);
        return (pretty ? PRETTY_GSON : COMPACT_GSON).toJson(obj);
    }

    static JsonObject toJsonObject(Map<String, Object> map) {
        var obj = new JsonObject();
        for (var entry : map.entrySet()) {
            obj.add(entry.getKey(), toJsonElement(entry.getValue()));
        }
        return obj;
    }

    static Object fromJsonObject(JsonObject obj) {
        return toJavaValue(obj);
    }

    private static Object toJavaValue(JsonElement element) {
        if (element == null || element.isJsonNull()) return null;
        if (element.isJsonPrimitive()) {
            JsonPrimitive primitive = element.getAsJsonPrimitive();
            if (primitive.isBoolean()) return primitive.getAsBoolean();
            if (primitive.isString()) return primitive.getAsString();
            if (primitive.isNumber()) {
                double val = primitive.getAsDouble();
                if (!Double.isFinite(val)) {
                    throw new BlueprintJson.JsonSyntaxException("Non-finite number in JSON");
                }
                return val;
            }
            throw new BlueprintJson.JsonSyntaxException("Unsupported JSON primitive");
        }
        if (element.isJsonArray()) {
            JsonArray arr = element.getAsJsonArray();
            var list = new ArrayList<Object>(arr.size());
            for (var item : arr) {
                list.add(toJavaValue(item));
            }
            return list;
        }
        if (element.isJsonObject()) {
            JsonObject obj = element.getAsJsonObject();
            var map = new LinkedHashMap<String, Object>(obj.size());
            for (var entry : obj.entrySet()) {
                map.put(entry.getKey(), toJavaValue(entry.getValue()));
            }
            return map;
        }
        throw new BlueprintJson.JsonSyntaxException("Unsupported JSON element");
    }

    @SuppressWarnings("unchecked")
    private static JsonElement toJsonElement(Object value) {
        if (value == null) return JsonNull.INSTANCE;
        if (value instanceof String s) return new JsonPrimitive(s);
        if (value instanceof Boolean b) return new JsonPrimitive(b);
        if (value instanceof Number n) return new JsonPrimitive(n);
        if (value instanceof Map<?, ?> map) {
            var obj = new JsonObject();
            for (var entry : ((Map<String, Object>) map).entrySet()) {
                obj.add(entry.getKey(), toJsonElement(entry.getValue()));
            }
            return obj;
        }
        if (value instanceof List<?> list) {
            var arr = new JsonArray();
            for (var item : list) {
                arr.add(toJsonElement(item));
            }
            return arr;
        }
        throw new IllegalArgumentException("Unsupported blueprint JSON value: " + value.getClass());
    }
}
