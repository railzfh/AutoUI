package dev.autoui.client.highlight;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.autoui.AutoUi;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.lwjgl.opengl.GL11;

import java.util.List;
import java.util.OptionalDouble;

@EventBusSubscriber(modid = AutoUi.ID, value = Dist.CLIENT)
public final class WorldHighlighter {
    private static final double REACH_RADIUS = 2.5;
    private static final long PULSE_PERIOD_MS = 1_400;
    private static final HighlightManager HIGHLIGHTS = new HighlightManager(Util::getMillis);
    private static final RenderType OUTLINE = RenderType.create("autoui_device_highlight",
            DefaultVertexFormat.POSITION_COLOR_NORMAL, VertexFormat.Mode.LINES, 1536,
            RenderType.CompositeState.builder()
                    .setShaderState(RenderStateShard.RENDERTYPE_LINES_SHADER)
                    .setLineState(new RenderStateShard.LineStateShard(OptionalDouble.of(3.0)))
                    .setTransparencyState(RenderStateShard.TRANSLUCENT_TRANSPARENCY)
                    .setDepthTestState(RenderStateShard.NO_DEPTH_TEST)
                    .setWriteMaskState(RenderStateShard.COLOR_WRITE)
                    .setCullState(RenderStateShard.NO_CULL)
                    .createCompositeState(false));

    private static ClientLevel lastLevel;

    private WorldHighlighter() {}

    public static void showRegistry(List<HighlightTarget> targets) {
        updateLevel(Minecraft.getInstance().level);
        HIGHLIGHTS.showRegistry(targets);
    }

    /** Pins a device for 15 seconds in the current client world. */
    public static void locate(ResourceLocation dimension, BlockPos pos, HighlightTarget.Kind kind, String label) {
        var client = Minecraft.getInstance();
        var level = client.level;
        if (level == null) return;

        var target = new HighlightTarget(dimension.toString(), pos.getX(), pos.getY(), pos.getZ(), kind, label, 0);
        client.execute(() -> {
            if (client.level != level) return;
            updateLevel(level);
            HIGHLIGHTS.pin(target);
        });
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        var client = Minecraft.getInstance();
        updateLevel(client.level);
        if (HIGHLIGHTS.isEmpty()) return;

        HIGHLIGHTS.pruneExpired();
        var player = client.player;
        if (lastLevel != null && player != null) {
            HIGHLIGHTS.pruneReached(lastLevel.dimension().location().toString(),
                    player.getX(), player.getY(), player.getZ(), REACH_RADIUS);
        }
    }

    @SubscribeEvent
    public static void onRenderLevel(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_LEVEL || HIGHLIGHTS.isEmpty()) return;
        var client = Minecraft.getInstance();
        var level = client.level;
        if (level == null || level != lastLevel) return;

        var targets = HIGHLIGHTS.activeForDimension(level.dimension().location().toString());
        if (targets.isEmpty()) return;

        var camera = event.getCamera().getPosition();
        double phase = Math.floorMod(Util.getMillis(), PULSE_PERIOD_MS) * (2.0 * Math.PI / PULSE_PERIOD_MS);
        double pulse = 0.5 + 0.5 * Math.cos(phase);
        double padding = 0.015 + 0.04 * pulse;
        float alpha = (float) (0.50 + 0.45 * pulse);

        var poses = event.getPoseStack();
        var buffers = client.renderBuffers().bufferSource();
        var vertices = buffers.getBuffer(OUTLINE);
        poses.pushPose();
        try {
            // At AFTER_LEVEL vanilla has already popped the camera rotation from the model-view stack.
            poses.mulPose(event.getModelViewMatrix());
            for (var target : targets) {
                double x = target.x() - camera.x;
                double y = target.y() - camera.y;
                double z = target.z() - camera.z;
                int rgb = target.rgb();
                LevelRenderer.renderLineBox(poses, vertices, x - padding, y - padding, z - padding,
                        x + 1 + padding, y + 1 + padding, z + 1 + padding,
                        (rgb >> 16 & 0xFF) / 255.0f, (rgb >> 8 & 0xFF) / 255.0f, (rgb & 0xFF) / 255.0f, alpha);
            }
        } finally {
            poses.popPose();
        }

        // In this version NO_DEPTH_TEST leaves the depth-test state unchanged.
        boolean depthWasEnabled = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        RenderSystem.disableDepthTest();
        try {
            buffers.endBatch(OUTLINE);
        } finally {
            if (depthWasEnabled) RenderSystem.enableDepthTest();
        }
    }

    private static void updateLevel(ClientLevel level) {
        if (level == lastLevel) return;
        HIGHLIGHTS.clear();
        lastLevel = level;
    }
}
