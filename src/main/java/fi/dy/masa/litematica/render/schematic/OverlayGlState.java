package fi.dy.masa.litematica.render.schematic;

import static org.lwjgl.opengl.GL43C.*;

/** Restore every binding touched by the native pass before Blaze3D resumes.
 * The GL state cache must see the same state it had before this pass. */
final class OverlayGlState implements AutoCloseable
{
    private final int program = glGetInteger(GL_CURRENT_PROGRAM);
    private final int vao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
    private final int array = glGetInteger(GL_ARRAY_BUFFER_BINDING);
    private final int frame = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
    private final int[] viewport = new int[4];
    private final int active = glGetInteger(GL_ACTIVE_TEXTURE);
    private final int texture, sampler;
    private final int alignment = glGetInteger(GL_UNPACK_ALIGNMENT);
    private final int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
    private final int row = glGetInteger(GL_UNPACK_ROW_LENGTH);
    private final int rows = glGetInteger(GL_UNPACK_SKIP_ROWS);
    private final int pixels = glGetInteger(GL_UNPACK_SKIP_PIXELS);
    private final boolean depth = glIsEnabled(GL_DEPTH_TEST), cull = glIsEnabled(GL_CULL_FACE);
    private final boolean blend = glIsEnabled(GL_BLEND), offset = glIsEnabled(GL_POLYGON_OFFSET_FILL);
    private final boolean depthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
    private final int depthFunc = glGetInteger(GL_DEPTH_FUNC), cullFace = glGetInteger(GL_CULL_FACE_MODE);
    private final int src = glGetInteger(GL_BLEND_SRC_RGB), dst = glGetInteger(GL_BLEND_DST_RGB);
    private final int srcA = glGetInteger(GL_BLEND_SRC_ALPHA), dstA = glGetInteger(GL_BLEND_DST_ALPHA);
    private final int eq = glGetInteger(GL_BLEND_EQUATION_RGB), eqA = glGetInteger(GL_BLEND_EQUATION_ALPHA);
    private final float factor = glGetFloat(GL_POLYGON_OFFSET_FACTOR), units = glGetFloat(GL_POLYGON_OFFSET_UNITS);
    private final boolean compute;
    private int indirect, storage, indexed;
    private long start, length;

    OverlayGlState(boolean compute)
    {
        this.compute = compute;
        if (compute)
        {
            indirect = glGetInteger(GL_DRAW_INDIRECT_BUFFER_BINDING);
            storage = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
            indexed = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 0);
            if (indexed != 0)
            {
                start = glGetInteger64i(GL_SHADER_STORAGE_BUFFER_START, 0);
                length = glGetInteger64i(GL_SHADER_STORAGE_BUFFER_SIZE, 0);
            }
        }
        glGetIntegerv(GL_VIEWPORT, viewport);
        glActiveTexture(GL_TEXTURE0);
        texture = glGetInteger(GL_TEXTURE_BINDING_2D);
        sampler = glGetInteger(GL_SAMPLER_BINDING);
        glBindSampler(0, 0);
        glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
        glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
        glPixelStorei(GL_UNPACK_SKIP_ROWS, 0);
        glPixelStorei(GL_UNPACK_SKIP_PIXELS, 0);
    }

    private static void enable(int cap, boolean enabled)
    {
        if (enabled) glEnable(cap); else glDisable(cap);
    }

    @Override public void close()
    {
        if (compute)
        {
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, indirect);
            if (length > 0) glBindBufferRange(GL_SHADER_STORAGE_BUFFER, 0, indexed, start, length);
            else glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, indexed);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, storage);
        }
        glUseProgram(program);
        glBindVertexArray(vao);
        glBindBuffer(GL_ARRAY_BUFFER, array);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, frame);
        glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
        glBindTexture(GL_TEXTURE_2D, texture);
        glBindSampler(0, sampler);
        glActiveTexture(active);
        glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
        glPixelStorei(GL_UNPACK_ALIGNMENT, alignment);
        glPixelStorei(GL_UNPACK_ROW_LENGTH, row);
        glPixelStorei(GL_UNPACK_SKIP_ROWS, rows);
        glPixelStorei(GL_UNPACK_SKIP_PIXELS, pixels);
        enable(GL_DEPTH_TEST, depth);
        enable(GL_BLEND, blend);
        enable(GL_CULL_FACE, cull);
        enable(GL_POLYGON_OFFSET_FILL, offset);
        glDepthMask(depthMask);
        glDepthFunc(depthFunc);
        glCullFace(cullFace);
        glBlendFuncSeparate(src, dst, srcA, dstA);
        glBlendEquationSeparate(eq, eqA);
        glPolygonOffset(factor, units);
    }
}
