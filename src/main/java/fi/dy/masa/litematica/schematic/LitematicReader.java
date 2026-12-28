package fi.dy.masa.litematica.schematic;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.Channels;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;

import fi.dy.masa.litematica.schematic.container.PackedWords;
import fi.dy.masa.malilib.util.data.tag.BaseData;
import fi.dy.masa.malilib.util.data.tag.CompoundData;
import fi.dy.masa.malilib.util.data.tag.util.SizeTracker;
import net.minecraft.nbt.Tag;

/** Stream the large payloads directly into their final storage. Version and
 * Metadata may follow Regions, so defer palette conversion until EOF. */
public final class LitematicReader
{
    final Map<String, PackedWords> blocks = new HashMap<>();
    private final boolean metadataOnly;
    private boolean preview;
    private PackedWords.Pipeline pipeline;
    private boolean parallel;
    enum Decoder { AUTO, JDK, SCHEMATIC }
    private Decoder decoder = Decoder.JDK;

    public record Preview(CompoundData regions, Map<String, PackedWords> words) {}

    public static Preview preview(Path file) throws IOException
    {
        return preview(file, Runtime.getRuntime().availableProcessors() > 1);
    }

    static Preview preview(Path file, boolean parallel) throws IOException
    {
        return preview(file, parallel, plus.PlusConfig.Generic.CUSTOM_GZIP.getBooleanValue() ? Decoder.AUTO : Decoder.JDK);
    }

    static Preview preview(Path file, boolean parallel, Decoder decoder) throws IOException
    {
        var reader = new LitematicReader(false);
        reader.decoder = decoder;
        reader.parallel = parallel;
        reader.preview = true;
        try { return new Preview(reader.read(file).getCompound("Regions"), reader.blocks); }
        finally { if (reader.pipeline != null) reader.pipeline.close(); }
    }


    LitematicReader(boolean metadataOnly)
    {
        this.metadataOnly = metadataOnly;
    }

    private final byte[] scratch = new byte[65536];
    private final SizeTracker tags = new SizeTracker(1L << 31);
    private long remaining = 1L << 32;

    private boolean useSchematicDecoder(FileChannel file) throws IOException
    {
        if (decoder != Decoder.AUTO) return decoder == Decoder.SCHEMATIC;
        long compressed = file.size();
        if (compressed < 65536) return false;
        // ISIZE wraps at 4 GiB and describes only the last member. Use it solely
        // as a performance hint, never as an allocation size or a validity check.
        var footer = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
        if (file.read(footer, compressed - 4) != 4) return false;
        long expanded = Integer.toUnsignedLong(footer.getInt(0));
        return expanded >= (4L << 20) && expanded / 4 >= compressed;
    }

    CompoundData read(Path file) throws IOException
    {
        try (var channel = FileChannel.open(file);
             var raw = new BufferedInputStream(Channels.newInputStream(channel), 65536))
        {
            raw.mark(2);
            boolean gzip = raw.read() == 0x1f && raw.read() == 0x8b;
            raw.reset();
            var payload = !gzip ? raw : useSchematicDecoder(channel)
                    ? new SchematicGzip(raw) : new GZIPInputStream(raw, 65536);
            try (var in = new DataInputStream(new BufferedInputStream(payload, 65536)))
            {
                if (in.readUnsignedByte() != Tag.TAG_COMPOUND) throw new IOException("Expected a compound root");
                in.readUTF();
                CompoundData root = compound(in, 0, null);
                if (gzip && in.read() != -1) throw new IOException("Trailing data after root");
                return root;
            }
        }
    }

    private CompoundData compound(DataInputStream in, int depth, String region) throws IOException
    {
        var result = new CompoundData();
        for (int type; (type = in.readUnsignedByte()) != Tag.TAG_END; )
        {
            String key = in.readUTF();
            plus.VersionCompat.increment(tags,32 + 2 * key.length());
            if (depth == 2 && key.equals("BlockStates"))
            {
                if (type != Tag.TAG_LONG_ARRAY) throw new IOException("Invalid BlockStates tag");
                int count = in.readInt();
                if (count < 0 || (remaining -= 8L * count) < 0) throw new IOException("Invalid or oversized BlockStates");
                if (metadataOnly) in.skipNBytes(8L * count);
                else if (parallel && count >= (4 << 20) / Long.BYTES)
                {
                    if (pipeline == null) pipeline = new PackedWords.Pipeline();
                    blocks.put(region, pipeline.read(in, count));
                }
                else blocks.put(region, PackedWords.read(in, count, scratch));
            }
            else if ((depth == 0 && key.equals("Regions")) || depth == 1)
            {
                if (type != Tag.TAG_COMPOUND || result.contains(key, type)) throw new IOException("Invalid region " + key);
                var child = compound(in, depth + 1, key);
                if (!metadataOnly) result.put(key, child);
            }
            else if (preview && !(depth == 2 && (key.equals("Position") || key.equals("Size") || key.equals("BlockStatePalette"))))
                net.minecraft.nbt.TagTypes.getType(type).skip(in, net.minecraft.nbt.NbtAccounter.create(32L << 20));
            else if (metadataOnly && (depth != 0 || !key.equals("Metadata") && !key.equals("Version") && !key.equals("MinecraftDataVersion")))
                net.minecraft.nbt.TagTypes.getType(type).skip(in, net.minecraft.nbt.NbtAccounter.create(16L << 20));
            else result.put(key, BaseData.createTag(type, in, depth + 1, tags));
        }
        return result;
    }
}
