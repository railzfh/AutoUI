package dev.autoui.client;

import com.google.gson.JsonParser;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.StringReader;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UiShaderResourcesTest {
    @Test
    void coreShaderDescriptorMatchesThePackagedStagesAndPositionFormat() throws IOException {
        var descriptor = JsonParser.parseReader(new StringReader(
                resource(ResourceLocation.parse("autoui:ui_shape"), ".json"))).getAsJsonObject();
        var vertex = resource(ResourceLocation.parse(descriptor.get("vertex").getAsString()), ".vsh");
        var fragment = resource(ResourceLocation.parse(descriptor.get("fragment").getAsString()), ".fsh");

        assertTrue(vertex.startsWith("#version 150"));
        assertTrue(fragment.startsWith("#version 150"));
        assertEquals(Map.of("Position", "vec3"), declarations(vertex, "in"));
        assertEquals(declarations(vertex, "out"), declarations(fragment, "in"));
        assertEquals(Map.of("fragColor", "vec4"), declarations(fragment, "out"));
        assertTrue(descriptor.getAsJsonArray("samplers").isEmpty(), "The GUI pass does not sample a texture");

        Map<String, String> stageUniforms = new HashMap<>(declarations(vertex, "uniform"));
        declarations(fragment, "uniform").forEach((name, type) -> {
            var previous = stageUniforms.put(name, type);
            if (previous != null) assertEquals(previous, type, name);
        });
        var declaredUniforms = new HashMap<String, String>();
        for (var entry : descriptor.getAsJsonArray("uniforms")) {
            var uniform = entry.getAsJsonObject();
            String name = uniform.get("name").getAsString();
            int count = uniform.get("count").getAsInt();
            int values = uniform.getAsJsonArray("values").size();
            assertTrue(values == 1 || values == count, name + " has the wrong default size");
            String type = switch (uniform.get("type").getAsString()) {
                case "matrix4x4" -> {
                    assertEquals(16, count, name);
                    yield "mat4";
                }
                case "float" -> count == 1 ? "float" : "vec" + count;
                default -> throw new AssertionError("Unexpected uniform type: " + uniform);
            };
            declaredUniforms.put(name, type);
        }
        assertEquals(stageUniforms, declaredUniforms);
        assertEquals(Map.of("ModelViewMat", "mat4", "ProjMat", "mat4", "PoseMat", "mat4", "ScreenSize", "vec2",
                "Bounds", "vec4", "Shape", "vec2", "FillColor", "vec4", "EdgeColor", "vec4",
                "ColorModulator", "vec4"), declaredUniforms);
        assertTrue(Pattern.compile("\\bfwidth\\s*\\(").matcher(fragment).find());
        assertTrue(Pattern.compile("\\bsmoothstep\\s*\\(").matcher(fragment).find());
    }

    private static Map<String, String> declarations(String source, String qualifier) {
        var result = new HashMap<String, String>();
        var matcher = Pattern.compile("(?m)^" + qualifier + "\\s+(\\w+)\\s+(\\w+)\\s*;").matcher(source);
        while (matcher.find()) result.put(matcher.group(2), matcher.group(1));
        return result;
    }

    private static String resource(ResourceLocation shader, String extension) throws IOException {
        String path = "/assets/" + shader.getNamespace() + "/shaders/core/" + shader.getPath() + extension;
        try (var input = UiShaderResourcesTest.class.getResourceAsStream(path)) {
            assertNotNull(input, path);
            return new String(input.readAllBytes(), UTF_8);
        }
    }
}
