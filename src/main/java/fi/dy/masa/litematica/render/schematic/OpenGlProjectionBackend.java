package fi.dy.masa.litematica.render.schematic;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

import com.mojang.blaze3d.opengl.GlConst;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;

import fi.dy.masa.litematica.Litematica;

import static org.lwjgl.opengl.GL43C.*;

/** Native GL fast path for compute dispatch and indirect draw. */
final class OpenGlProjectionBackend extends QueuedProjectionBackend<OpenGlProjectionBackend.Slot>
{
    private int program, compute, vao, fbo, origin, updateCount, updates;
    private boolean failed;
    private ByteBuffer scratch;

    @Override public int pending() { return failed ? 0 : super.pending(); }

    @Override protected String mode()
    {
        return failed ? "disabled" : program == 0 ? "idle" : compute != 0 ? "compute" : "vertex";
    }

    @Override protected long allocatedBytes()
    {
        return slots.size() * (OverlayField.SIZE + (compute != 0 ? 16400L : 8192L));
    }

    static final class Slot implements AutoCloseable
    {
        @Override public void close()
        {
            glDeleteTextures(texture);
            glDeleteBuffers(buffer);
        }

        final int texture = glGenTextures();
        final int buffer = glGenBuffers();
        // Only the 3.3 path needs a CPU list of occupied instance IDs.
        short[] ids, inverse;
        int size;
        boolean reduce;

        Slot(boolean compact)
        {
            glBindTexture(GL_TEXTURE_2D, texture);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_R8UI, 64, OverlayField.SIZE / 64, 0, GL_RED_INTEGER, GL_UNSIGNED_BYTE, 0L);
            if (compact)
            {
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffer);
                glBufferData(GL_SHADER_STORAGE_BUFFER, 16L + 4096L * 4, GL_DYNAMIC_DRAW);
            }
            else
            {
                ids = new short[4096];
                inverse = new short[4096];
                glBindBuffer(GL_ARRAY_BUFFER, buffer);
                glBufferData(GL_ARRAY_BUFFER, 8192L, GL_DYNAMIC_DRAW);
            }
        }

        void updateInstance(int cell, boolean active, ByteBuffer bytes)
        {
            int at = inverse[cell] - 1;
            if (active == (at >= 0)) return;
            if (active)
            {
                at = size++;
                ids[at] = (short) cell;
                inverse[cell] = (short) (at + 1);
            }
            else
            {
                inverse[cell] = 0;
                if (at == --size) return;
                ids[at] = ids[size];
                inverse[ids[at]] = (short) (at + 1);
            }
            glBufferSubData(GL_ARRAY_BUFFER, at * 2L, bytes.clear().putShort(ids[at]).flip());
        }
    }

    private static String source(String file)
    {
        try (var input = OpenGlProjectionBackend.class.getResourceAsStream("/assets/litematica/shaders/" + file))
        {
            if (input == null) throw new IOException(file);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        catch (IOException e) { throw new IllegalStateException(e); }
    }

    private static int link(int[] stages, String... sources)
    {
        int id = glCreateProgram();
        try
        {
            for (int i = 0; i < stages.length; ++i)
            {
                int shader = glCreateShader(stages[i]);
                try
                {
                    glShaderSource(shader, sources[i]);
                    glCompileShader(shader);
                    if (glGetShaderi(shader, GL_COMPILE_STATUS) == 0)
                        throw new IllegalStateException(glGetShaderInfoLog(shader));
                    glAttachShader(id, shader);
                }
                finally { glDeleteShader(shader); }
            }
            glLinkProgram(id);
            if (glGetProgrami(id, GL_LINK_STATUS) == 0) throw new IllegalStateException(glGetProgramInfoLog(id));
            return id;
        }
        catch (RuntimeException e) { glDeleteProgram(id); throw e; }
    }

    private void init()
    {
        String common = source("overlay_common.glsl");
        String vertex = source("overlay.vert") + source("include/overlay_shape.glsl");
        String fragment = source("overlay.frag") + source("include/overlay_color.glsl");
        int[] stages = {GL_VERTEX_SHADER, GL_FRAGMENT_SHADER};
        var caps = GL.getCapabilities();
        Litematica.LOGGER.info("Overlay GL {} / {} / GLSL {} / compute {} SSBO {} indirect {} core43 {}",
                glGetString(GL_VERSION), glGetString(GL_RENDERER), glGetString(GL_SHADING_LANGUAGE_VERSION),
                caps.GL_ARB_compute_shader, caps.GL_ARB_shader_storage_buffer_object, caps.GL_ARB_draw_indirect, caps.OpenGL43);
        boolean core = glGetInteger(GL_MAJOR_VERSION) > 4 || glGetInteger(GL_MAJOR_VERSION) == 4 && glGetInteger(GL_MINOR_VERSION) >= 3;
        boolean extensions = caps.GL_ARB_compute_shader && caps.GL_ARB_shader_storage_buffer_object &&
                caps.GL_ARB_shader_image_load_store && caps.GL_ARB_draw_indirect && caps.GL_ARB_shading_language_420pack;
        if ((core || extensions) && caps.glDispatchCompute != 0 && caps.glDrawArraysIndirect != 0 &&
                caps.glMemoryBarrier != 0 && !Boolean.getBoolean("litematica.overlay.vertexOnly"))
        {
            try
            {
                String prefix = core ? "#version 430 core\n" : "#version 330 core\n" +
                        "#extension GL_ARB_shading_language_420pack : require\n" +
                        "#extension GL_ARB_shader_storage_buffer_object : require\n";
                String cs = core ? prefix : prefix + "#extension GL_ARB_compute_shader : require\n" +
                        "#extension GL_ARB_shader_image_load_store : require\n";
                compute = link(new int[]{GL_COMPUTE_SHADER}, cs + common + source("overlay.comp"));
                program = link(stages, prefix + "#define COMPACT\n" + common + vertex, fragment);
                updateCount = glGetUniformLocation(compute, "updateCount");
                updates = glGetUniformLocation(compute, "updates[0]");
            }
            catch (RuntimeException e)
            {
                if (compute != 0) glDeleteProgram(compute);
                compute = 0;
                Litematica.LOGGER.warn("Compute overlay unavailable, using vertex overlay", e);
            }
        }
        if (program == 0) program = link(stages, "#version 330 core\n" + common + vertex, fragment);
        vao = glGenVertexArrays();
        fbo = glGenFramebuffers();
        origin = glGetUniformLocation(program, "origin");
        scratch = MemoryUtil.memAlloc(8192);
        Litematica.LOGGER.info("Projection overlay initialized: {}", compute != 0 ? "compute + indirect" : "vertex instancing");
    }

    @Override protected void sync(OverlayField field, boolean reduce)
    {
        var slot = slots.computeIfAbsent(field, ignored -> new Slot(compute != 0));
        glBindTexture(GL_TEXTURE_2D, slot.texture);
        if (field.full)
        {
            scratch.clear().put(field.data).flip();
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 64, OverlayField.SIZE / 64, GL_RED_INTEGER, GL_UNSIGNED_BYTE, scratch);
        }
        else
        {
            // Merge neighbouring texels without expanding a point edit to a row.
            for (int i = field.changed.nextSetBit(0); i >= 0; )
            {
                int end = Math.min(field.changed.nextClearBit(i), (i | 63) + 1);
                glTexSubImage2D(GL_TEXTURE_2D, 0, i & 63, i >> 6, end - i, 1, GL_RED_INTEGER, GL_UNSIGNED_BYTE,
                        scratch.clear().put(field.data, i, end - i).flip());
                i = field.changed.nextSetBit(end);
            }
        }
        if (compute != 0)
        {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, slot.buffer);
            if (field.full || slot.reduce != reduce)
            {
                glUniform1i(updateCount, 0);
                glDispatchCompute(1, 1, 1);
            }
            else
            {
                var edits = scratch.clear().asIntBuffer();
                int i = field.affected.nextSetBit(0);
                while (i >= 0)
                {
                    edits.clear();
                    while (i >= 0 && edits.position() < 128)
                    {
                        edits.put(i);
                        i = field.affected.nextSetBit(i + 1);
                    }
                    glUniform1i(updateCount, edits.position());
                    glUniform1iv(updates, edits.flip());
                    glDispatchCompute(1, 1, 1);
                    if (i >= 0) glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
                }
            }
            slot.reduce = reduce;
        }
        else
        {
            glBindBuffer(GL_ARRAY_BUFFER, slot.buffer);
            if (field.full)
            {
                int size = 0;
                for (int i = 0; i < 4096; i++)
                {
                    if (field.data[i] == 0) slot.inverse[i] = 0;
                    else
                    {
                        slot.ids[size++] = (short) i;
                        slot.inverse[i] = (short) size;
                    }
                }
                slot.size = size;
                var ids = scratch.clear().asShortBuffer().put(slot.ids, 0, size).flip();
                glBufferSubData(GL_ARRAY_BUFFER, 0, ids);
            }
            else for (int i = field.changed.nextSetBit(0); i >= 0 && i < 4096; i = field.changed.nextSetBit(i + 1))
                slot.updateInstance(i, field.data[i] != 0, scratch);
        }
    }

    @Override public void drawOverlay(List<ProjectionRenderer.Tile> visible, Vec3 eye, Frame frame)
    {
        if (failed || (visible.isEmpty() && pending() == 0)) return;
        var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        if (!(target.getColorTexture() instanceof GlTexture color))
        {
            failed = true;
            Litematica.LOGGER.warn("The procedural overlay needs an OpenGL render target");
            return;
        }
        try
        {
            if (program == 0) init();
            try (var state = new OverlayGlState(compute != 0))
            {
                if (pending() != 0)
                {
                    if (compute != 0)
                    {
                        glUseProgram(compute);
                        glUniform1i(glGetUniformLocation(compute, "reduceSides"), frame.reduce() ? 1 : 0);
                    }
                    flush(frame.reduce());
                    if (compute != 0) glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT | GL_COMMAND_BARRIER_BIT);
                }
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
                glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, color.glId(), 0);
                int depth = target.getDepthTexture() instanceof GlTexture tex ? tex.glId() : 0;
                glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, depth, 0);
                if (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
                    throw new IllegalStateException("Incomplete projection overlay framebuffer");
                glViewport(0, 0, color.getWidth(0), color.getHeight(0));
                render(visible, eye, frame);
            }
        }
        catch (RuntimeException e)
        {
            failed = true;
            Litematica.LOGGER.error("Projection overlay failed", e);
        }
    }

    private void render(List<ProjectionRenderer.Tile> visible, Vec3 eye, Frame frame)
    {
        boolean through = frame.through();
        glEnable(GL_BLEND);
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        glBlendEquation(GL_FUNC_ADD);
        glEnable(GL_CULL_FACE);
        glCullFace(GL_BACK);
        if (through) glDisable(GL_DEPTH_TEST); else glEnable(GL_DEPTH_TEST);
        glDepthFunc(GlConst.toGl(OVERLAY_DEPTH.depthTest()));
        glDepthMask(!through && OVERLAY_DEPTH.writeDepth());
        glEnable(GL_POLYGON_OFFSET_FILL);
        glPolygonOffset(OVERLAY_DEPTH.depthBiasScaleFactor(), OVERLAY_DEPTH.depthBiasConstant());
        glUseProgram(program);
        glBindVertexArray(vao);
        if (compute == 0)
        {
            glEnableVertexAttribArray(0);
            glVertexAttribDivisor(0, 1);
        }
        glUniformMatrix4fv(glGetUniformLocation(program, "viewProjection"), false, frame.viewProjection().get(new float[16]));
        glUniform1i(glGetUniformLocation(program, "reduceSides"), frame.reduce() ? 1 : 0);
        glUniform1f(glGetUniformLocation(program, "lineWidth"), frame.width());
        glUniform1i(glGetUniformLocation(program, "fill"), frame.fill() ? 1 : 0);
        glUniform4fv(glGetUniformLocation(program, "colors[0]"), frame.colors());
        for (int i = visible.size() - 1; i >= 0; --i)
        {
            var tile = visible.get(i);
            var field = tile.field;
            var slot = slots.get(field);
            if (slot == null) continue;
            glBindTexture(GL_TEXTURE_2D, slot.texture);
            glUniform3f(origin, (float) (tile.origin.getX() - eye.x), (float) (tile.origin.getY() - eye.y),
                    (float) (tile.origin.getZ() - eye.z));
            if (compute != 0)
            {
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, slot.buffer);
                glBindBuffer(GL_DRAW_INDIRECT_BUFFER, slot.buffer);
                glDrawArraysIndirect(GL_TRIANGLES, 0L);
            }
            else
            {
                glBindBuffer(GL_ARRAY_BUFFER, slot.buffer);
                glVertexAttribIPointer(0, 1, GL_UNSIGNED_SHORT, 2, 0L);
                glDrawArraysInstanced(GL_TRIANGLES, 0, 36, slot.size);
            }
        }
    }

    @Override public void close()
    {
        super.close();
        if (scratch != null) MemoryUtil.memFree(scratch);
        scratch = null;
        if (program != 0) glDeleteProgram(program);
        if (compute != 0) glDeleteProgram(compute);
        if (vao != 0) glDeleteVertexArrays(vao);
        if (fbo != 0) glDeleteFramebuffers(fbo);
        program = compute = vao = fbo = 0;
        failed = false;
    }
}
