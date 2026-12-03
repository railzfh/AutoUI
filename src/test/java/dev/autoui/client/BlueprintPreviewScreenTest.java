package dev.autoui.client;

import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import net.minecraft.network.chat.contents.TranslatableContents;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlueprintPreviewScreenTest {
    @Test
    void fourRowsAndBothActionsFitAt1280By720AtGuiScaleThree() {
        var layout = BlueprintPreviewScreen.layout(427, 240);

        assertEquals(4, layout.rows());
        assertTrue(layout.rowY(3) + 25 < layout.footerY(), "last row cannot overlap the actions");
        assertTrue(layout.footerY() + 20 <= 232, "full action height remains above the bottom margin");
        assertTrue(layout.bodyWidth() >= 380, "content fits coordinates separately from slot names");
    }

    @Test
    void minimumVanillaGuiWidthKeepsFooterControlsSeparate() {
        var layout = BlueprintPreviewScreen.layout(320, 240);

        assertTrue(layout.confirmX() + layout.confirmWidth() < layout.backX());
    }

    @Test
    void rejectsLegacyClipboardWithItsDedicatedLocalizedMessage() {
        var legacy = WorkflowBlueprint.decode("{\"schemaVersion\":1,\"nodes\":[],\"edges\":[]}");
        var generic = WorkflowBlueprint.decode("{}");

        assertEquals("autoui.blueprint.legacy_version",
                ((TranslatableContents) BlueprintPreviewScreen.clipboardError(legacy).getContents()).getKey());
        assertEquals("autoui.blueprint.scan.invalid_clipboard",
                ((TranslatableContents) BlueprintPreviewScreen.clipboardError(generic).getContents()).getKey());
    }
}
