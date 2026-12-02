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
        var lenient = WorkflowBlueprint.decode("{schemaVersion:1,nodes:[],edges:[]}");
        helper.assertFalse(lenient.isSuccess(), "reject unquoted property names in clipboard JSON");
        var nested = "{\"schemaVersion\":1,\"nodes\":[],\"edges\":[],\"extra\":"
                + "[".repeat(40) + "null" + "]".repeat(40) + "}";
        var tooDeep = WorkflowBlueprint.decode(nested);
        helper.assertFalse(tooDeep.isSuccess(), "clipboard JSON has a bounded nesting depth");
        helper.assertValueEqual(tooDeep.errors().getFirst().code(), ErrorCode.INVALID_JSON, "structured depth error");
        helper.succeed();
    }
}
