package dev.autoui.canvas.blueprint;

import dev.autoui.canvas.blueprint.WorkflowBlueprint.ErrorCode;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

@GameTestHolder("autoui")
@PrefixGameTestTemplate(false)
public final class BlueprintGameTests {
    @GameTest(template = "line_test")
    public static void clipboardJsonStaysStrictWithGsonOnTheGameClasspath(GameTestHelper helper) {
        var lenient = WorkflowBlueprint.decode("{schemaVersion:12,nodes:[],edges:[]}");
        helper.assertFalse(lenient.isSuccess(), "reject unquoted property names in clipboard JSON");
        var nested = "{\"schemaVersion\":12,\"nodes\":[],\"edges\":[],\"extra\":"
                + "[".repeat(40) + "null" + "]".repeat(40) + "}";
        var tooDeep = WorkflowBlueprint.decode(nested);
        helper.assertFalse(tooDeep.isSuccess(), "clipboard JSON has a bounded nesting depth");
        helper.assertValueEqual(tooDeep.errors().getFirst().code(), ErrorCode.INVALID_JSON, "structured depth error");
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void legacyBlueprintIsExplicitlyRefusedWithGsonOnTheGameClasspath(GameTestHelper helper) {
        var old = com.google.gson.JsonParser.parseString("""
                {"schemaVersion":1,"name":"Old","nodes":[{"id":"n1","kind":"SOURCE","x":0,"y":0}],"edges":[]}
                """).getAsJsonObject();
        var decoded = WorkflowBlueprint.fromGsonObject(old);
        helper.assertFalse(decoded.isSuccess(), "v1 must not be interpreted as an executable graph");
        helper.assertValueEqual(decoded.errors().getFirst().code(), ErrorCode.LEGACY_VERSION, "explicit old version error");
        var v2 = com.google.gson.JsonParser.parseString("""
                {"schemaVersion":2,"nodes":[],"edges":[],"media":[]}
                """).getAsJsonObject();
        var legacy = WorkflowBlueprint.fromGsonObject(v2);
        helper.assertFalse(legacy.isSuccess(), "v2 must not be interpreted as an executable graph");
        helper.assertValueEqual(legacy.errors().getFirst().code(), ErrorCode.LEGACY_VERSION, "v2 uses the same legacy error");
        helper.succeed();
    }
}
