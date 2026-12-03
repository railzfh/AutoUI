package dev.autoui.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.shaders.Uniform;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.logging.LogUtils;
import dev.autoui.AutoUi;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Unit;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.GlStateBackup;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.lwjgl.system.MemoryStack;
import org.slf4j.Logger;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import static dev.autoui.client.UiTheme.Color.*;

@EventBusSubscriber(modid = AutoUi.ID, value = Dist.CLIENT)
public final class UiShaders {
    private static final Logger LOG = LogUtils.getLogger();
    private static final ResourceLocation SHAPE_SHADER = ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "ui_shape");
    private static final LoadSlot<ShapeProgram> SHADER = new LoadSlot<>();

    // Values are shared with ui_shape.fsh.
    private enum Shape { ROUND, FRAME, CRISP_FRAME, DOT, PULSE }

    private UiShaders() {}

    @SubscribeEvent
    public static void registerReloadListener(RegisterClientReloadListenersEvent event) {
        event.registerReloadListener((barrier, resources, preparing, applying, worker, render) -> {
            SHADER.begin();
            return barrier.wait(Unit.INSTANCE).thenAccept(ignored -> {});
        });
    }

    @SubscribeEvent
    public static void registerShader(RegisterShadersEvent event) {
        var publish = SHADER.begin();
        ShaderInstance shader = null;
        boolean registered = false;
        try {
            shader = new ShaderInstance(event.getResourceProvider(), SHAPE_SHADER, DefaultVertexFormat.POSITION);
            if (GlStateManager.glGetProgrami(shader.getId(), GL20.GL_LINK_STATUS) != GL11.GL_TRUE
                    || !hasShapeUniforms(shader) || !linkedUniformsMatch(shader)) {
                throw new IOException("SDF shader failed to link or has incompatible uniforms");
            }
            var contrastSurfaces = contrastSurfaces();
            event.registerShader(shader, loaded -> publish.accept(new ShapeProgram(loaded, contrastSurfaces)));
            registered = true;
        } catch (IOException | RuntimeException e) {
            LOG.warn("AutoUI SDF shader is unavailable; using CPU shapes for this reload", e);
        } finally {
            if (shader != null && !registered) shader.close();
        }
    }

    private static boolean hasShapeUniforms(ShaderInstance shader) {
        return matches(shader.MODEL_VIEW_MATRIX, Uniform.UT_MAT4, 16)
                && matches(shader.PROJECTION_MATRIX, Uniform.UT_MAT4, 16)
                && matches(shader.SCREEN_SIZE, Uniform.UT_FLOAT2, 2)
                && matches(shader.COLOR_MODULATOR, Uniform.UT_FLOAT4, 4)
                && matches(shader.getUniform("PoseMat"), Uniform.UT_MAT4, 16)
                && matches(shader.getUniform("Bounds"), Uniform.UT_FLOAT4, 4)
                && matches(shader.getUniform("Shape"), Uniform.UT_FLOAT2, 2)
                && matches(shader.getUniform("FillColor"), Uniform.UT_FLOAT4, 4)
                && matches(shader.getUniform("EdgeColor"), Uniform.UT_FLOAT4, 4);
    }

    private static boolean matches(Uniform uniform, int type, int count) {
        return uniform != null && uniform.getType() == type && uniform.getCount() == count;
    }

    // A pack can override just the GLSL; the descriptor alone does not describe the linked GL program.
    private static boolean linkedUniformsMatch(ShaderInstance shader) {
        int program = shader.getId();
        int count = GlStateManager.glGetProgrami(program, GL20.GL_ACTIVE_UNIFORMS);
        try (var stack = MemoryStack.stackPush()) {
            var size = stack.mallocInt(1);
            var type = stack.mallocInt(1);
            for (int i = 0; i < count; i++) {
                String name = GL20.glGetActiveUniform(program, i, size, type);
                var uniform = shader.getUniform(name);
                if (uniform == null || size.get(0) != 1) return false;
                boolean compatible = switch (type.get(0)) {
                    case GL20.GL_FLOAT_MAT4 -> matches(uniform, Uniform.UT_MAT4, 16);
                    case GL20.GL_FLOAT_VEC2 -> matches(uniform, Uniform.UT_FLOAT2, 2);
                    case GL20.GL_FLOAT_VEC4 -> matches(uniform, Uniform.UT_FLOAT4, 4);
                    default -> false;
                };
                if (!compatible) return false;
            }
            return true;
        }
    }

    private static Set<Integer> contrastSurfaces() {
        // The existing painter takes colors rather than a theme. Match the reload's resolved contrast surfaces.
        return UiTheme.available(Minecraft.getInstance().getResourceManager()).stream()
                .filter(theme -> theme.id().equals(UiTheme.CONTRAST))
                .findFirst()
                .map(theme -> Set.copyOf(List.of(theme.get(BACKGROUND), theme.get(CANVAS), theme.get(PANEL),
                        theme.get(SURFACE), theme.get(HOVER))))
                .orElseGet(Set::of);
    }

    static boolean round(GuiGraphics graphics, int x, int y, int width, int height, int radius, int color) {
        return box(graphics, x, y, width, height, radius, Shape.ROUND, color, 0);
    }

    static boolean frame(GuiGraphics graphics, int x, int y, int width, int height, int radius,
                         int border, int background) {
        return box(graphics, x, y, width, height, radius, Shape.FRAME, background, border);
    }

    private static boolean box(GuiGraphics graphics, int x, int y, int width, int height, int radius,
                               Shape kind, int fill, int edge) {
        var program = SHADER.loaded();
        if (program == null) return false;
        if (kind == Shape.FRAME && (width < 18 || height < 16 || program.contrastSurfaces.contains(fill | 0xff000000))) {
            kind = Shape.CRISP_FRAME;
        }
        float halfWidth = width * 0.5f, halfHeight = height * 0.5f;
        draw(graphics, program.shader, x + halfWidth, y + halfHeight, halfWidth, halfHeight,
                UiShapes.clampRadius(width, height, radius), kind, fill, edge);
        return true;
    }

    static boolean dot(GuiGraphics graphics, int x, int y, int radius, int color) {
        return circle(graphics, x, y, radius + 0.5f, Shape.DOT, color, 0);
    }

    static boolean pulse(GuiGraphics graphics, double x, double y, int glow, int core) {
        return circle(graphics, x, y, 4.5f, Shape.PULSE, core, glow);
    }

    private static boolean circle(GuiGraphics graphics, double x, double y, float radius,
                                  Shape kind, int fill, int edge) {
        var program = SHADER.loaded();
        if (program == null) return false;
        draw(graphics, program.shader, (float) (x + 0.5), (float) (y + 0.5), radius, radius, radius, kind, fill, edge);
        return true;
    }

    private static void draw(GuiGraphics graphics, ShaderInstance shader, float x, float y,
                             float halfWidth, float halfHeight, float radius, Shape kind, int fill, int edge) {
        var state = new GlStateBackup();
        RenderSystem.backupGlState(state);
        var previousShader = RenderSystem.getShader();
        // RenderSystem's chosen shader and the currently bound GL program are independent.
        int previousProgram = GlStateManager._getInteger(GL20.GL_CURRENT_PROGRAM);
        int activeTexture = GlStateManager._getActiveTexture();
        var textures = new int[GlStateManager.TEXTURE_COUNT];
        for (int i = 0; i < textures.length; i++) textures[i] = RenderSystem.getShaderTexture(i);
        try {
            // Only queued draws before this shape may use the current scissor and GUI ordering.
            graphics.flush();
            RenderSystem.enableDepthTest();
            RenderSystem.depthFunc(GL11.GL_LEQUAL);
            RenderSystem.depthMask(false);
            RenderSystem.disableColorLogicOp();
            RenderSystem.enableBlend();
            RenderSystem.blendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA,
                    GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA, GlStateManager.SourceFactor.ONE,
                    GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
            RenderSystem.setShader(() -> shader);
            shader.setDefaultUniforms(VertexFormat.Mode.QUADS, RenderSystem.getModelViewMatrix(),
                    RenderSystem.getProjectionMatrix(), Minecraft.getInstance().getWindow());
            shader.getUniform("PoseMat").set(graphics.pose().last().pose());
            shader.getUniform("Bounds").set(x, y, halfWidth, halfHeight);
            shader.getUniform("Shape").set(radius, (float) kind.ordinal());
            setColor(shader.getUniform("FillColor"), fill);
            setColor(shader.getUniform("EdgeColor"), edge);

            try {
                shader.apply();
                var quad = Tesselator.getInstance().begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION);
                quad.addVertex(1, 1, 0);
                quad.addVertex(1, -1, 0);
                quad.addVertex(-1, -1, 0);
                quad.addVertex(-1, 1, 0);
                BufferUploader.draw(quad.buildOrThrow());
            } finally {
                shader.clear();
            }
        } finally {
            for (int i = 0; i < textures.length; i++) RenderSystem.setShaderTexture(i, textures[i]);
            RenderSystem.activeTexture(activeTexture);
            RenderSystem.setShader(() -> previousShader);
            GlStateManager._glUseProgram(previousProgram);
            RenderSystem.restoreGlState(state);
        }
    }

    private static void setColor(Uniform uniform, int argb) {
        uniform.set((argb >> 16 & 0xff) / 255f, (argb >> 8 & 0xff) / 255f,
                (argb & 0xff) / 255f, (argb >>> 24) / 255f);
    }

    private record ShapeProgram(ShaderInstance shader, Set<Integer> contrastSurfaces) {}

    static final class LoadSlot<T> {
        private volatile Attempt<T> current = new Attempt<>();

        Consumer<T> begin() {
            var next = new Attempt<T>();
            current = next;
            return value -> next.loaded = value;
        }

        T loaded() { return current.loaded; }

        private static final class Attempt<T> {
            private volatile T loaded;
        }
    }
}
