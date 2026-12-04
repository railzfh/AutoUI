package dev.autoui.client;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.RelativeNeed;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.registry.RelativeFace;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import org.junit.jupiter.api.Test;

import java.util.List;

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
        assertTrue(layout.subtitleWidth(true) >= 170);
    }

    @Test
    void previewShowsTheExactFeedbackPriorityAndThresholdBeforeBinding() {
        var edge = new DagGraph.Edge(12, 7, 31, List.of(), false, -1, MediaType.FLUID, 2, 0,
                EdgeRole.FEEDBACK, 3, new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.PERCENT, 50));
        var labels = BlueprintPreviewScreen.policyLabels(edge);

        assertEquals("#12: #7 > #31", labels.getFirst().getString());
        var policy = translation(labels.get(2), "autoui.dag.policy.summary");
        translation((Component) policy.getArgs()[0], "autoui.dag.policy.role.feedback");
        assertEquals(3, policy.getArgs()[1]);
        var threshold = translation(labels.get(3), "autoui.dag.policy.threshold_summary");
        translation((Component) threshold.getArgs()[0], "autoui.dag.policy.mode.target_below");
        assertEquals(50, threshold.getArgs()[1]);
        translation((Component) threshold.getArgs()[2], "autoui.dag.policy.percent");
        var out = translation(labels.get(4), "autoui.blueprint.scan.port_output");
        var in = translation(labels.get(5), "autoui.blueprint.scan.port_input");
        translation((Component) out.getArgs()[1], "autoui.dag.face.left");
        translation((Component) in.getArgs()[1], "autoui.dag.face.front");
    }

    @Test
    void rejectsLegacyClipboardWithItsDedicatedLocalizedMessage() {
        var legacy = WorkflowBlueprint.decode("{\"schemaVersion\":1,\"nodes\":[],\"edges\":[]}");
        var sidecar = WorkflowBlueprint.decode("{\"schemaVersion\":2,\"nodes\":[],\"edges\":[]}");
        var typed = WorkflowBlueprint.decode("{\"schemaVersion\":3,\"nodes\":[],\"edges\":[]}");
        var feedback = WorkflowBlueprint.decode("{\"schemaVersion\":4,\"nodes\":[],\"edges\":[]}");
        var previous = WorkflowBlueprint.decode("{\"schemaVersion\":7,\"nodes\":[],\"edges\":[]}");
        var generic = WorkflowBlueprint.decode("{}");

        assertEquals("autoui.blueprint.legacy_version",
                ((TranslatableContents) BlueprintPreviewScreen.clipboardError(legacy).getContents()).getKey());
        assertEquals("autoui.blueprint.legacy_version",
                ((TranslatableContents) BlueprintPreviewScreen.clipboardError(sidecar).getContents()).getKey());
        assertEquals("autoui.blueprint.legacy_version",
                ((TranslatableContents) BlueprintPreviewScreen.clipboardError(typed).getContents()).getKey());
        assertEquals("autoui.blueprint.legacy_version",
                ((TranslatableContents) BlueprintPreviewScreen.clipboardError(feedback).getContents()).getKey());
        assertEquals("autoui.blueprint.legacy_version",
                ((TranslatableContents) BlueprintPreviewScreen.clipboardError(previous).getContents()).getKey());
        assertEquals("autoui.blueprint.scan.invalid_clipboard",
                ((TranslatableContents) BlueprintPreviewScreen.clipboardError(generic).getContents()).getKey());
    }

    @Test
    void previewPreservesMediaAndDistinguishesEachFaceRole() {
        assertFace(new RelativeNeed(MediaType.ITEM, RelativeFace.LEFT, true, false, false), "port_input", "item", "left");
        assertFace(new RelativeNeed(MediaType.FLUID, RelativeFace.FRONT, false, true, false), "port_output", "fluid", "front");
        assertFace(new RelativeNeed(MediaType.FLUID, RelativeFace.UP, true, true, false), "port_both", "fluid", "up");
        assertFace(new RelativeNeed(MediaType.ENERGY, RelativeFace.RIGHT, false, false, false), "port_unused", "energy", "right");
    }

    private static void assertFace(RelativeNeed port, String role, String type, String direction) {
        var content = assertInstanceOf(TranslatableContents.class, BlueprintPreviewScreen.portLabel(port).getContents());
        assertEquals("autoui.blueprint.scan." + role, content.getKey());
        assertEquals(2, content.getArgs().length);
        var media = assertInstanceOf(Component.class, content.getArgs()[0]);
        assertEquals("autoui.dag.layer." + type, assertInstanceOf(TranslatableContents.class, media.getContents()).getKey());
        var face = assertInstanceOf(Component.class, content.getArgs()[1]);
        assertEquals("autoui.dag.face." + direction, assertInstanceOf(TranslatableContents.class, face.getContents()).getKey());
    }

    private static TranslatableContents translation(Component component, String key) {
        var translation = assertInstanceOf(TranslatableContents.class, component.getContents());
        assertEquals(key, translation.getKey());
        return translation;
    }
}
