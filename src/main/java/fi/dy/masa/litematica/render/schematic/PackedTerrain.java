package fi.dy.masa.litematica.render.schematic;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Optional;
import org.joml.Matrix4f;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.GpuFormat;
import net.minecraft.resources.Identifier;

/** Tile-local XYZ at 1/1024 block precision, two light bytes, UV and RGBA.
 * Only the worker touches the unpacked model stream. */
final class PackedTerrain
{
    private static final VertexFormat FORMAT = VertexFormat.builder(0)
            .addAttribute("LocalLight", GpuFormat.RGBA16_SINT)
            .addAttribute("AtlasUV", GpuFormat.RG16_SINT)
            .addAttribute("Color", GpuFormat.RGBA8_UNORM).build();

    private static final VertexFormat COMPACT = VertexFormat.builder(0)
            .addAttribute("Packed", GpuFormat.RG32_UINT).build();

    static RenderPipeline pipeline(RenderPipeline source, boolean compact)
    {
        VertexFormat[] bindings = new VertexFormat[com.mojang.blaze3d.systems.RenderPass.MAX_VERTEX_BUFFERS];
        bindings[0] = compact ? COMPACT : FORMAT;
        var settings = new RenderPipeline.Snippet(
                Optional.of(Identifier.fromNamespaceAndPath("litematica", compact ? "compact_terrain" : "packed_terrain")),
                Optional.of(source.getFragmentShader()), Optional.of(source.getShaderDefines()),
                Optional.of(source.getBindGroupLayouts()), source.getColorTargetStates(), 1,
                Optional.ofNullable(source.getDepthStencilState()),
                Optional.of(source.getPolygonMode()), Optional.of(source.isCull()),
                bindings, Optional.of(source.getPrimitiveTopology()));
        return RenderPipeline.builder(settings).withLocation(Identifier.fromNamespaceAndPath("litematica",
                (compact ? "compact/" : "packed/") + source.getLocation().getPath())).build();
    }

    record Encoded(byte[] bytes, Matrix4f palette) {}

    // Preserve the 16-bit atlas coordinates. XYZ uses 9 bits per axis in
    // sixteenths, leaving room for offsets outside the section. Only use
    // this layout if it reproduces every original quantized coordinate.
    private static Encoded compact(ByteBuffer input, int stride, int position, int color, int uv, int light)
    {
        long[] keys = new long[8];
        int count = 0;
        var out = ByteBuffer.allocate(input.remaining() / stride * 8).order(ByteOrder.nativeOrder());
        for (int i = input.position(); i < input.limit(); i += stride)
        {
            int xyz = 0;
            for (int axis = 0; axis < 3; axis++)
            {
                int v = Math.round(input.getFloat(i + position + axis * 4) * 1024f) + 8192;
                if ((v & ~0x7fc0) != 0) return null;
                xyz |= (v >>> 6) << (axis * 9);
            }
            long key = Integer.toUnsignedLong(input.getInt(i + color))
                    | (input.getShort(i + light) & 255L) << 32 | (input.getShort(i + light + 2) & 255L) << 40;
            int slot = 0;
            while (slot < count && keys[slot] != key) slot++;
            if (slot == keys.length) return null;
            if (slot == count) keys[count++] = key;
            out.putInt(xyz | (slot << 27));
            out.putShort((short) Math.round(input.getFloat(i + uv) * 65535f));
            out.putShort((short) Math.round(input.getFloat(i + uv + 4) * 65535f));
        }
        // Terrain doesn't use TextureMat. Two exact 24-bit integers per
        // entry fit the existing per-draw uniform, with no extra binding.
        var palette = new Matrix4f().zero();
        for (int i = 0; i < count; i++)
        {
            palette.set(i / 2, (i % 2) * 2, keys[i] & 0xffffff);
            palette.set(i / 2, (i % 2) * 2 + 1, keys[i] >>> 24);
        }
        return new Encoded(out.array(), palette);
    }

    static Encoded encode(ByteBuffer input, VertexFormat format)
    {
        int stride = format.getVertexSize();
        int position = format.getElement("Position").offset();
        int color = format.getElement("Color").offset();
        int uv = format.getElement("UV0").offset();
        int light = format.getElement("UV2").offset();
        if (stride <= 0 || input.remaining() % stride != 0 || (position | color | uv | light) < 0)
            throw new IllegalArgumentException("Invalid projection input layout " + format);
        input.order(ByteOrder.nativeOrder());
        if (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN && input.remaining() / stride >= 32)
        {
            var compact = compact(input, stride, position, color, uv, light);
            if (compact != null) return compact;
        }
        var out = ByteBuffer.allocate(input.remaining() / stride * 16).order(ByteOrder.nativeOrder());
        for (int i = input.position(); i < input.limit(); i += stride)
        {
            for (int j = 0; j < 12; j += 4)
                out.putShort((short) Math.round(input.getFloat(i + position + j) * 1024f));
            int block = input.getShort(i + light) & 255, sky = input.getShort(i + light + 2) & 255;
            out.putShort((short) (block | sky << 8));
            out.putShort((short) Math.round(input.getFloat(i + uv) * 65535f));
            out.putShort((short) Math.round(input.getFloat(i + uv + 4) * 65535f));
            out.putInt(input.getInt(i + color));
        }
        return new Encoded(out.array(), null);
    }
}
