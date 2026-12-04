package dev.autoui.client.highlight;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.mojang.logging.LogUtils;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.slf4j.Logger;

import java.util.function.Consumer;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;

/** A private, untextured triangle batch for depth-tested dots and see-through markers. */
final class WorldHighlightBatch implements AutoCloseable {
    private static final Logger LOG = LogUtils.getLogger();
    private static final VertexFormat FORMAT = DefaultVertexFormat.POSITION_COLOR;
    private static final String VERTEX_SHADER = """
            #version 150
            in vec3 Position;
            in vec4 Color;
            uniform mat4 WorldToClip;
            out vec4 vertexColor;
            void main() {
                gl_Position = WorldToClip * vec4(Position, 1.0);
                vertexColor = Color;
            }
            """;
    private static final String FRAGMENT_SHADER = """
            #version 150
            in vec4 vertexColor;
            out vec4 FragmentColor;
            void main() {
                FragmentColor = vertexColor;
            }
            """;

    private final ByteBufferBuilder storage = new ByteBufferBuilder(8_192);
    private int program, worldToClipUniform, vao, vbo;
    private boolean unavailable;

    void draw(Matrix4f worldToClip, Consumer<HighlightGeometry.VertexSink> depthTested,
              Consumer<HighlightGeometry.VertexSink> throughWalls) {
        if (unavailable) return;
        var builder = new BufferBuilder(storage, VertexFormat.Mode.TRIANGLES, FORMAT);
        var sink = new TriangleSink(builder);
        try {
            depthTested.accept(sink);
            int depthCount = sink.count;
            throughWalls.accept(sink);
            try (var mesh = builder.build()) {
                if (mesh != null) uploadAndDraw(mesh, worldToClip, depthCount);
            }
        } finally {
            storage.clear();
        }
    }

    private void uploadAndDraw(MeshData mesh, Matrix4f worldToClip, int depthCount) {
        try (var stack = MemoryStack.stackPush()) {
            var previous = HighlightGlState.capture(stack);
            // Changing programs would finalize deletion of a pending host program, making restoration impossible.
            if (previous.program() != 0 && glGetProgrami(previous.program(), GL_DELETE_STATUS) == GL_TRUE) return;
            try {
                if (program == 0 && !initialize()) return;
                previous.begin();
                // Do not call ShaderInstance, RenderSystem state setters, or BufferUploader: all cache shared state.
                glUseProgram(program);
                glUniformMatrix4fv(worldToClipUniform, false, worldToClip.get(stack.mallocFloat(16)));
                glBindVertexArray(vao);
                glBindBuffer(GL_ARRAY_BUFFER, vbo);
                glBufferData(GL_ARRAY_BUFFER, mesh.vertexBuffer(), GL_STREAM_DRAW);
                if (depthCount > 0) {
                    glEnable(GL_DEPTH_TEST);
                    glDepthFunc(GL_LEQUAL);
                    glDrawArrays(GL_TRIANGLES, 0, depthCount);
                }
                int count = mesh.drawState().vertexCount();
                if (depthCount < count) {
                    glDisable(GL_DEPTH_TEST);
                    glDrawArrays(GL_TRIANGLES, depthCount, count - depthCount);
                }
            } finally {
                previous.restore();
            }
        }
    }

    private boolean initialize() {
        int vertex = 0;
        int fragment = 0;
        try {
            vertex = compile(GL_VERTEX_SHADER, VERTEX_SHADER);
            fragment = compile(GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
            program = glCreateProgram();
            glAttachShader(program, vertex);
            glAttachShader(program, fragment);
            glBindAttribLocation(program, 0, "Position");
            glBindAttribLocation(program, 1, "Color");
            glBindFragDataLocation(program, 0, "FragmentColor");
            glLinkProgram(program);
            if (glGetProgrami(program, GL_LINK_STATUS) != GL_TRUE) {
                throw new IllegalStateException(glGetProgramInfoLog(program));
            }
            glDetachShader(program, vertex);
            glDetachShader(program, fragment);
            worldToClipUniform = glGetUniformLocation(program, "WorldToClip");
            vao = glGenVertexArrays();
            vbo = glGenBuffers();
            if (worldToClipUniform < 0 || vao == 0 || vbo == 0) {
                throw new IllegalStateException("Missing world highlight uniform or buffer");
            }
            glBindVertexArray(vao);
            glBindBuffer(GL_ARRAY_BUFFER, vbo);
            int stride = FORMAT.getVertexSize();
            glVertexAttribPointer(0, 3, GL_FLOAT, false, stride, (long) FORMAT.getOffset(VertexFormatElement.POSITION));
            glVertexAttribPointer(1, 4, GL_UNSIGNED_BYTE, true, stride, (long) FORMAT.getOffset(VertexFormatElement.COLOR));
            glEnableVertexAttribArray(0);
            glEnableVertexAttribArray(1);
            return true;
        } catch (IllegalStateException e) {
            LOG.warn("AutoUI world highlights are unavailable in this world", e);
            deleteGlResources();
            unavailable = true;
            return false;
        } finally {
            if (vertex != 0) glDeleteShader(vertex);
            if (fragment != 0) glDeleteShader(fragment);
        }
    }

    private static int compile(int stage, String source) {
        int shader = glCreateShader(stage);
        glShaderSource(shader, source);
        glCompileShader(shader);
        if (glGetShaderi(shader, GL_COMPILE_STATUS) == GL_TRUE) return shader;
        String log = glGetShaderInfoLog(shader);
        glDeleteShader(shader);
        throw new IllegalStateException(log);
    }

    private void deleteGlResources() {
        if (vbo != 0) glDeleteBuffers(vbo);
        if (vao != 0) glDeleteVertexArrays(vao);
        if (program != 0) glDeleteProgram(program);
        vbo = vao = program = 0;
    }

    @Override
    public void close() {
        deleteGlResources();
        storage.close();
    }

    private static final class TriangleSink implements HighlightGeometry.VertexSink {
        private final BufferBuilder builder;
        private int count;

        private TriangleSink(BufferBuilder builder) {
            this.builder = builder;
        }

        @Override
        public void vertex(float x, float y, float z, int argb) {
            builder.addVertex(x, y, z).setColor(argb);
            count++;
        }
    }
}
