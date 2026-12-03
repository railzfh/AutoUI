package dev.autoui.client;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Need;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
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
        var sidecar = WorkflowBlueprint.decode("{\"schemaVersion\":2,\"nodes\":[],\"edges\":[]}");
        var generic = WorkflowBlueprint.decode("{}");

        assertEquals("autoui.blueprint.legacy_version",
                ((TranslatableContents) BlueprintPreviewScreen.clipboardError(legacy).getContents()).getKey());
        assertEquals("autoui.blueprint.legacy_version",
                ((TranslatableContents) BlueprintPreviewScreen.clipboardError(sidecar).getContents()).getKey());
        assertEquals("autoui.blueprint.scan.invalid_clipboard",
                ((TranslatableContents) BlueprintPreviewScreen.clipboardError(generic).getContents()).getKey());
    }

    @Test
    void previewPreservesMediaAndDistinguishesEachFaceRole() {
        assertFace(new Need(MediaType.ITEM, Direction.EAST, true, false), "port_input", "item", "east");
        assertFace(new Need(MediaType.FLUID, Direction.NORTH, false, true), "port_output", "fluid", "north");
        assertFace(new Need(MediaType.FLUID, Direction.UP, true, true), "port_both", "fluid", "up");
        assertFace(new Need(MediaType.ENERGY, Direction.WEST, false, false), "port_unused", "energy", "west");
    }

    private static void assertFace(Need port, String role, String type, String direction) {
        var content = assertInstanceOf(TranslatableContents.class, BlueprintPreviewScreen.portLabel(port).getContents());
        assertEquals("autoui.blueprint.scan." + role, content.getKey());
        assertEquals(2, content.getArgs().length);
        var media = assertInstanceOf(Component.class, content.getArgs()[0]);
        assertEquals("autoui.dag.layer." + type, assertInstanceOf(TranslatableContents.class, media.getContents()).getKey());
        var face = assertInstanceOf(Component.class, content.getArgs()[1]);
        assertEquals("autoui.live.side." + direction, assertInstanceOf(TranslatableContents.class, face.getContents()).getKey());
    }
}
