package fi.dy.masa.litematica.render.schematic;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.core.BlockPos;
import org.joml.Matrix4f;

import fi.dy.masa.litematica.Litematica;

/** Temporary backing for one geometry. Only workers touch the file or its directory. */
final class MeshStorage
{
    private record Slice(long offset, int length) {}
    private final Map<BlockPos, Slice> directory = new HashMap<>();
    private FileChannel file;
    private volatile boolean closed;
    private volatile boolean failed;

    private synchronized byte[] read(BlockPos offset) throws IOException
    {
        var slice = directory.get(offset);
        if (closed || slice == null) return null;
        var bytes = ByteBuffer.allocate(slice.length());
        file.position(slice.offset());
        while (bytes.hasRemaining()) if (file.read(bytes) < 0) throw new EOFException();
        return bytes.array();
    }

    private synchronized void append(BlockPos offset, ByteBuffer bytes) throws IOException
    {
        if (closed || failed) return;
        if (file == null)
        {
            var path = Files.createTempFile("litematica-mesh-", ".tmp");
            file = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE);
        }
        long start = file.size();
        file.position(start);
        int length = bytes.remaining();
        while (bytes.hasRemaining()) file.write(bytes);
        directory.put(offset, new Slice(start, length));
    }

    Map<ChunkSectionLayer, MeshPlan.Layer> load(BlockPos offset)
    {
        try
        {
            var bytes = read(offset);
            if (bytes == null) return null;
            var layers = new EnumMap<ChunkSectionLayer, MeshPlan.Layer>(ChunkSectionLayer.class);
            try (var in = new DataInputStream(new BufferedInputStream(new InflaterInputStream(new ByteArrayInputStream(bytes)))))
            {
                for (int n = in.readUnsignedByte(); n > 0; --n)
                {
                    var type = ChunkSectionLayer.values()[in.readUnsignedByte()];
                    byte[] vertices = new byte[in.readInt()];
                    in.readFully(vertices);
                    short[] owners = new short[in.readInt()];
                    for (int i = 0; i < owners.length; ++i) owners[i] = in.readShort();
                    Matrix4f palette = null;
                    if (in.readBoolean())
                    {
                        float[] values = new float[16];
                        for (int i = 0; i < 16; ++i) values[i] = Float.intBitsToFloat(in.readInt());
                        palette = new Matrix4f().set(values);
                    }
                    layers.put(type, new MeshPlan.Layer(vertices, owners, palette));
                }
            }
            return layers;
        }
        catch (IOException e)
        {
            Litematica.LOGGER.warn("Cannot read projection mesh, rebuilding section", e);
            return null;
        }
    }

    void save(BlockPos offset, Map<ChunkSectionLayer, MeshPlan.Layer> layers)
    {
        if (closed || failed) return;
        var bytes = new ByteArrayOutputStream();
        try (var codec = new Deflater(Deflater.BEST_SPEED))
        {
            try (var out = new DataOutputStream(new BufferedOutputStream(new DeflaterOutputStream(bytes, codec))))
            {
                out.writeByte(layers.size());
                for (var entry : layers.entrySet())
                {
                    var layer = entry.getValue();
                    out.writeByte(entry.getKey().ordinal());
                    out.writeInt(layer.vertices().length);
                    out.write(layer.vertices());
                    out.writeInt(layer.owners().length);
                    for (short cell : layer.owners()) out.writeShort(cell);
                    out.writeBoolean(layer.palette() != null);
                    if (layer.palette() != null)
                        for (float f : layer.palette().get(new float[16])) out.writeInt(Float.floatToRawIntBits(f));
                }
            }
            append(offset, ByteBuffer.wrap(bytes.toByteArray()));
        }
        catch (IOException | SecurityException e)
        {
            if (!failed) Litematica.LOGGER.warn("Cannot cache projection meshes, uncached sections will rebuild on return", e);
            failed = true;
        }
    }

    void close()
    {
        closed = true;
        CompletableFuture.runAsync(this::dispose);
    }

    private synchronized void dispose()
    {
        directory.clear();
        if (file != null)
        {
            try { file.close(); }
            catch (IOException e) { Litematica.LOGGER.warn("Cannot close projection mesh cache", e); }
        }
    }
}
