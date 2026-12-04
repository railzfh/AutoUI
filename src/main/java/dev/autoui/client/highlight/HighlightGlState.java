package dev.autoui.client.highlight;

import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryStack;

import java.nio.IntBuffer;

import static org.lwjgl.opengl.ARBDrawBuffersBlend.glBlendEquationSeparateiARB;
import static org.lwjgl.opengl.ARBDrawBuffersBlend.glBlendFuncSeparateiARB;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL14.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.opengl.GL40.glBlendEquationSeparatei;
import static org.lwjgl.opengl.GL40.glBlendFuncSeparatei;

/** Captures actual GL values, without reading or changing Minecraft's cached render state. */
record HighlightGlState(int program, int vertexArray, int arrayBuffer, boolean depthTest, int depthFunc,
                        boolean depthMask, boolean culling, boolean logicOp, boolean blending,
                        BlendApi blendApi, Blend blend, IntBuffer colorMasks) {
    static HighlightGlState capture(MemoryStack stack) {
        var rgba = stack.malloc(4);
        var masks = stack.mallocInt(glGetInteger(GL_MAX_DRAW_BUFFERS));
        for (int slot = 0; slot < masks.capacity(); slot++) {
            if (slot != 0 && glGetInteger(GL_DRAW_BUFFER0 + slot) == GL_NONE) {
                masks.put(slot, -1);
                continue;
            }
            glGetBooleani_v(GL_COLOR_WRITEMASK, slot, rgba);
            int mask = 0;
            for (int i = 0; i < 4; i++) {
                if (rgba.get(i) != 0) mask |= 1 << i;
            }
            masks.put(slot, mask);
        }
        var caps = GL.getCapabilities();
        var api = caps.OpenGL40 ? BlendApi.CORE : caps.GL_ARB_draw_buffers_blend ? BlendApi.ARB : BlendApi.GLOBAL;
        return new HighlightGlState(glGetInteger(GL_CURRENT_PROGRAM), glGetInteger(GL_VERTEX_ARRAY_BINDING),
                glGetInteger(GL_ARRAY_BUFFER_BINDING), glIsEnabled(GL_DEPTH_TEST), glGetInteger(GL_DEPTH_FUNC),
                glGetBoolean(GL_DEPTH_WRITEMASK), glIsEnabled(GL_CULL_FACE), glIsEnabled(GL_COLOR_LOGIC_OP),
                glIsEnabledi(GL_BLEND, 0), api, Blend.capture(api), masks);
    }

    void begin() {
        glDepthMask(false);
        glDisable(GL_CULL_FACE);
        glDisable(GL_COLOR_LOGIC_OP);
        glEnablei(GL_BLEND, 0);
        Blend.ALPHA.apply(blendApi);
        glColorMaski(0, true, true, true, true);
        // This shader writes only output zero; preserve any other active MRT attachments.
        for (int slot = 1; slot < colorMasks.capacity(); slot++) {
            if (colorMasks.get(slot) >= 0) glColorMaski(slot, false, false, false, false);
        }
    }

    void restore() {
        for (int slot = 0; slot < colorMasks.capacity(); slot++) {
            int mask = colorMasks.get(slot);
            if (mask >= 0) glColorMaski(slot, (mask & 1) != 0, (mask & 2) != 0, (mask & 4) != 0, (mask & 8) != 0);
        }
        blend.apply(blendApi);
        if (blending) glEnablei(GL_BLEND, 0);
        else glDisablei(GL_BLEND, 0);
        setEnabled(GL_COLOR_LOGIC_OP, logicOp);
        setEnabled(GL_CULL_FACE, culling);
        glDepthMask(depthMask);
        glDepthFunc(depthFunc);
        setEnabled(GL_DEPTH_TEST, depthTest);
        glBindBuffer(GL_ARRAY_BUFFER, arrayBuffer);
        glBindVertexArray(vertexArray);
        glUseProgram(program);
    }

    private static void setEnabled(int capability, boolean enabled) {
        if (enabled) glEnable(capability);
        else glDisable(capability);
    }

    enum BlendApi {
        GLOBAL, CORE, ARB;

        int get(int parameter) {
            return this == GLOBAL ? glGetInteger(parameter) : glGetIntegeri(parameter, 0);
        }
    }

    record Blend(int rgbEquation, int alphaEquation, int rgbSrc, int rgbDst, int alphaSrc, int alphaDst) {
        private static final Blend ALPHA = new Blend(GL_FUNC_ADD, GL_FUNC_ADD, GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA,
                GL_ONE, GL_ONE_MINUS_SRC_ALPHA);

        static Blend capture(BlendApi api) {
            return new Blend(api.get(GL_BLEND_EQUATION_RGB), api.get(GL_BLEND_EQUATION_ALPHA),
                    api.get(GL_BLEND_SRC_RGB), api.get(GL_BLEND_DST_RGB), api.get(GL_BLEND_SRC_ALPHA), api.get(GL_BLEND_DST_ALPHA));
        }

        void apply(BlendApi api) {
            switch (api) {
                case GLOBAL -> {
                    glBlendEquationSeparate(rgbEquation, alphaEquation);
                    glBlendFuncSeparate(rgbSrc, rgbDst, alphaSrc, alphaDst);
                }
                case CORE -> {
                    glBlendEquationSeparatei(0, rgbEquation, alphaEquation);
                    glBlendFuncSeparatei(0, rgbSrc, rgbDst, alphaSrc, alphaDst);
                }
                case ARB -> {
                    glBlendEquationSeparateiARB(0, rgbEquation, alphaEquation);
                    glBlendFuncSeparateiARB(0, rgbSrc, rgbDst, alphaSrc, alphaDst);
                }
            }
        }
    }
}
