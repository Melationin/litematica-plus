package fi.dy.masa.litematica.render.schematic;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.pipeline.BindGroupLayout;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.shaders.UniformType;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.DynamicUniformStorage;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;

/** Portable instanced overlay. No native API handles or generated overlay vertices. */
final class BlazeProjectionBackend extends QueuedProjectionBackend<BlazeProjectionBackend.Slot>
{
    private static final RenderPipeline DEPTH = pipeline(false), THROUGH = pipeline(true);
    private final ByteBuffer scratch = ByteBuffer.allocateDirect(4096 * 4).order(ByteOrder.nativeOrder());
    private final BitSet writes = new BitSet(4096);
    private DynamicUniformStorage<Params> uniforms;
    private long allocated, patchWrites;

    private static RenderPipeline pipeline(boolean through)
    {
        var shader = Identifier.fromNamespaceAndPath("litematica", "projection_overlay");
        return RenderPipeline.builder()
                .withLocation(shader.withSuffix(through ? "_through" : "_depth"))
                .withVertexShader(shader).withFragmentShader(shader)
                .withBindGroupLayout(BindGroupLayout.builder().withUniform("Overlay", UniformType.UNIFORM_BUFFER).build())
                .withVertexBinding(0, VertexFormat.builder(1).addAttribute("Cell", GpuFormat.R32_UINT).build())
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
                .withDepthStencilState(through ? Optional.empty() : Optional.of(OVERLAY_DEPTH))
                .withCull(true).build();
    }

    private record Params(Frame frame, float x, float y, float z) implements DynamicUniformStorage.DynamicUniform
    {
        @Override public void write(ByteBuffer buffer)
        {
            var floats = buffer.asFloatBuffer();
            frame.viewProjection().get(floats);
            floats.position(16).put(frame.colors()).put(x).put(y).put(z).put(frame.width()).put(frame.fill() ? 1f : 0f);
        }
    }

    @Override protected String mode() { return "instanced"; }
    @Override protected long allocatedBytes() { return allocated; }
    @Override public String stats() { return super.stats() + " / gpuPatchBytes " + patchWrites; }

    // Same six halo planes and priority rule as overlay_common.glsl.
    private static int pack(byte[] data, int i, boolean reduce)
    {
        int kind = data[i];
        if (kind == 0) return 0;
        int mask = 63;
        if (reduce)
        {
            int x = i & 15, y = i >> 8, z = i >> 4 & 15;
            int xz = i & 255, xy = x + 16 * y, zy = i >> 4;
            mask = 0;
            if (kind > data[y == 0  ? 4096 + xz : i - 256]) mask |= 1;
            if (kind > data[y == 15 ? 4352 + xz : i + 256]) mask |= 2;
            if (kind > data[z == 0  ? 4608 + xy : i - 16])  mask |= 4;
            if (kind > data[z == 15 ? 4864 + xy : i + 16])  mask |= 8;
            if (kind > data[x == 0  ? 5120 + zy : i - 1])   mask |= 16;
            if (kind > data[x == 15 ? 5376 + zy : i + 1])   mask |= 32;
        }
        return mask == 0 ? 0 : i | mask << 12 | kind << 18;
    }

    final class Slot implements AutoCloseable
    {
        // One-based reverse index. Removing a cell only moves the last live instance.
        final short[] inverse = new short[4096];
        int[] entries = new int[16];
        GpuBuffer buffer;
        int size;
        boolean reduce;

        void update(int cell, int item)
        {
            int at = inverse[cell] - 1;
            if (item == 0)
            {
                if (at < 0) return;
                inverse[cell] = 0;
                if (at == --size) return;
                item = entries[size];
                inverse[item & 4095] = (short) (at + 1);
            }
            else if (at < 0)
            {
                if (size == entries.length) entries = Arrays.copyOf(entries, size * 2);
                at = size++;
                inverse[cell] = (short) (at + 1);
            }
            else if (entries[at] == item) return;
            entries[at] = item;
            writes.set(at);
        }

        void upload(boolean reset)
        {
            if (size == 0) return;
            if (buffer == null || size * 4L > buffer.size())
            {
                close();
                buffer = RenderSystem.getDevice().createBuffer(() -> "Litematica/overlay",
                        GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, entries.length * 4L);
                allocated += buffer.size();
                writes.set(0, size);
            }
            var encoder = RenderSystem.getDevice().createCommandEncoder();
            for (int i = writes.nextSetBit(0); i >= 0 && i < size; )
            {
                int end = Math.min(size, writes.nextClearBit(i));
                int bytes = (end - i) * 4;
                scratch.clear().asIntBuffer().put(entries, i, end - i);
                encoder.writeToBuffer(buffer.slice(4L * i, bytes), scratch.limit(bytes));
                if (!reset) patchWrites += bytes;
                i = writes.nextSetBit(end);
            }
        }

        @Override public void close()
        {
            if (buffer == null) return;
            allocated -= buffer.size();
            buffer.close();
            buffer = null;
        }
    }

    @Override protected void sync(OverlayField field, boolean reduce)
    {
        var slot = slots.computeIfAbsent(field, ignored -> new Slot());
        writes.clear();
        boolean reset = field.full || slot.reduce != reduce;
        if (reset)
        {
            slot.reduce = reduce;
            Arrays.fill(slot.inverse, (short) 0);
            slot.size = 0;
            for (int i = 0; i < OverlayField.CELLS; ++i)
                if (field.data[i] != 0) slot.update(i, pack(field.data, i, reduce));
        }
        else
        {
            for (int i = field.affected.nextSetBit(0); i >= 0; i = field.affected.nextSetBit(i + 1))
                slot.update(i, pack(field.data, i, reduce));
        }
        slot.upload(reset);
    }

    @Override public void drawOverlay(List<ProjectionRenderer.Tile> visible, Vec3 eye, Frame frame)
    {
        if (pending() != 0) flush(frame.reduce());
        if (visible.isEmpty() || slots.isEmpty()) return;
        if (uniforms == null) uniforms = new DynamicUniformStorage<>("Litematica/overlay", 192, 128);
        var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        try (var pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                () -> "Litematica/overlay", target.getColorTextureView(), Optional.empty(),
                target.getDepthTextureView(), OptionalDouble.empty()))
        {
            pass.setPipeline(frame.through() ? THROUGH : DEPTH);
            for (int i = visible.size() - 1; i >= 0; --i)
            {
                var tile = visible.get(i);
                var slot = slots.get(tile.field);
                if (slot == null || slot.size == 0) continue;
                var pos = tile.origin;
                var params = new Params(frame, (float) (pos.getX() - eye.x), (float) (pos.getY() - eye.y),
                        (float) (pos.getZ() - eye.z));
                pass.setUniform("Overlay", uniforms.writeUniform(params));
                pass.setVertexBuffer(0, slot.buffer.slice());
                pass.draw(36, slot.size, 0, 0);
            }
        }
        finally { uniforms.endFrame(); }
    }

    @Override public void close()
    {
        super.close();
        if (uniforms != null) uniforms.close();
        uniforms = null;
    }
}
