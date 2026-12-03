package dev.autoui.client;

import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.media.MediaLinkSpec;
import dev.autoui.logistics.media.MediaSnapshot;
import dev.autoui.logistics.model.Availability;
import dev.autoui.logistics.telemetry.LineTelemetry.RateSnapshot;
import net.minecraft.network.chat.contents.TranslatableContents;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import java.util.List;

class BlueprintPreviewScreenTest {
    @Test
    void copyingAReplacedMediaDeviceFailsWithoutWritingTheClipboard() {
        var replaced = new MediaSnapshot.Port(new MediaLinkSpec.Endpoint(1, 2, 3, MediaLinkSpec.Side.UP),
                WorkflowBlueprint.RELAY_BLOCK, Availability.MISSING, -1, -1);
        var energy = new MediaSnapshot.Link(MediaKind.ENERGY, replaced, MediaSnapshot.EMPTY.energy().target(),
                MediaKind.ENERGY.defaultBudget(), null, false, null, 0, 0, 0);
        var state = new LiveLineNetwork.Snapshot(new LiveLineNetwork.LineSelection("line-1", "Line 1", 0, 1, false),
                false, false, LiveLineNetwork.BlockingReason.EMPTY_GRAPH, -1, -1, List.of(), List.of(), 0, RateSnapshot.EMPTY,
                List.of(), new MediaSnapshot(energy, MediaSnapshot.EMPTY.fluid()), null, false, false);
        // No Minecraft client is attached: touching the clipboard would itself throw.
        assertDoesNotThrow(() -> new FactoryScreen().copyBlueprint(state));
    }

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
