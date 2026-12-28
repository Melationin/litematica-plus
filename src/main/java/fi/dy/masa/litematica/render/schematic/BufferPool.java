package fi.dy.masa.litematica.render.schematic;

import java.nio.ByteBuffer;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.systems.RenderSystem;
import org.lwjgl.system.MemoryUtil;

/** Each allocation belongs to one mesh layer or one placement's index list. */
final class BufferPool
{
    private final int usage;
    long resident, uploads;

    BufferPool(int usage) { this.usage = usage; }

    GpuBuffer upload(byte[] bytes)
    {
        ByteBuffer direct = MemoryUtil.memAlloc(bytes.length);
        try
        {
            var buffer = RenderSystem.getDevice().createBuffer(() -> "Litematica/projection", usage, direct.put(bytes).flip());
            resident += buffer.size();
            ++uploads;
            return buffer;
        }
        finally { MemoryUtil.memFree(direct); }
    }

    void release(GpuBuffer buffer)
    {
        resident -= buffer.size();
        buffer.close();
    }
}
