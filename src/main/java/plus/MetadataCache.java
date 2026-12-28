package plus;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import org.apache.commons.lang3.tuple.Pair;
import fi.dy.masa.litematica.Litematica;
import fi.dy.masa.litematica.gui.thumbnail.ThumbnailRequest;
import fi.dy.masa.litematica.schematic.SchematicMetadata;
import fi.dy.masa.litematica.schematic.SchematicSchema;

/** Only workers touch the filesystem. Selection never queues behind the thumbnail renderer. */
public final class MetadataCache {
    private static final java.util.concurrent.Executor SELECT = Executors.newFixedThreadPool(2,
            Thread.ofPlatform().daemon().name("Plus metadata ", 0).factory());
    private record Key(Path file, ThumbnailRequest.Stamp stamp) {}
    private record Value(Pair<SchematicSchema, SchematicMetadata> info, long bytes) {}
    private static final LinkedHashMap<Key, Value> CACHE = new LinkedHashMap<>(32, 0.75f, true);
    private static long bytes, generation;

    public static synchronized void clear() {
        generation++;
        CACHE.clear();
        bytes = 0;
    }

    public static Pair<SchematicSchema, SchematicMetadata> read(Path file) throws IOException {
        var key = new Key(file.toAbsolutePath().normalize(), ThumbnailRequest.Stamp.read(file));
        long epoch;
        synchronized (MetadataCache.class) {
            var value = CACHE.get(key);
            if (value != null) return value.info;
            epoch = generation;
        }
        var info = ThumbnailRequest.readMetadata(file);
        if (!key.stamp.equals(ThumbnailRequest.Stamp.read(file))) return null;
        var image = info == null || info.getRight() == null ? null : info.getRight().getPreviewImagePixelData();
        long weight = image == null ? 0 : 4L * image.length;
        synchronized (MetadataCache.class) {
            if (generation == epoch && !CACHE.containsKey(key)) {
                CACHE.put(key, new Value(info, weight));
                bytes += weight;
                while (CACHE.size() > 512 || bytes > (16L << 20)) bytes -= CACHE.pollFirstEntry().getValue().bytes;
            }
        }
        return info;
    }

    public record Selection(Pair<SchematicSchema, SchematicMetadata> info, ThumbnailRequest.Pixels preview) {}

    public static CompletableFuture<Selection> request(Path file) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                var info = read(file);
                var preview = info != null && info.getRight() != null && file.getFileName().toString().endsWith(".litematic")
                        ? ThumbnailRequest.Pixels.embedded(info.getRight().getPreviewImagePixelData()) : null;
                return new Selection(info, preview);
            }
            catch (IOException | RuntimeException e) {
                Litematica.LOGGER.warn("Cannot read metadata for {}", file, e);
                return null;
            }
        }, SELECT);
    }
}
