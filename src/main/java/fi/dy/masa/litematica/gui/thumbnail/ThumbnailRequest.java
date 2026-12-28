package fi.dy.masa.litematica.gui.thumbnail;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.visitors.CollectFields;
import net.minecraft.nbt.visitors.FieldSelector;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.lang3.tuple.Pair;

import fi.dy.masa.litematica.Litematica;
import fi.dy.masa.litematica.schematic.LitematicaSchematic;
import fi.dy.masa.litematica.schematic.SchematicMetadata;
import fi.dy.masa.litematica.schematic.SchematicSchema;
import fi.dy.masa.litematica.util.FileType;
import fi.dy.masa.malilib.util.data.tag.converter.DataConverterNbt;

/** One request per visible file. The worker never holds a screen, a widget or a GPU texture. */
public final class ThumbnailRequest implements AutoCloseable
{
    static final Path ROOT = FabricLoader.getInstance().getGameDir().resolve(".cache/litematica_plus/thumbnails");
    private static final Path CACHE = ROOT.resolve("vanilla-26.2-v6-16spp");
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    // Each clear replaces this future before scheduling any I/O. Old workers may
    // finish rendering, but only the current generation can publish files.
    private static volatile CompletableFuture<Boolean> cacheReady = CompletableFuture.completedFuture(true);
    // Keep large compressed schematics from occupying all workers and memory.
    private static final ExecutorService MEDIUM = Executors.newFixedThreadPool(2,
            Thread.ofPlatform().daemon().name("Plus medium preview ",0).priority(Thread.MIN_PRIORITY).factory());
    private static final ExecutorService LARGE = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("Plus large preview").priority(Thread.MIN_PRIORITY).factory());
    private static final ExecutorService RENDER = Executors.newFixedThreadPool(
            Math.clamp(Runtime.getRuntime().availableProcessors()/3, 1, 4),
            Thread.ofPlatform().daemon().name("Litematica DDA").priority(Thread.MIN_PRIORITY).factory());
    // A large schematic must not block metadata checks or indexed disk hits.
    private static final ExecutorService LOOKUP = Executors.newFixedThreadPool(2,
            Thread.ofPlatform().daemon().name("Litematica thumbnail lookup ", 0).factory());
    private static final ExecutorService READ = Executors.newFixedThreadPool(2,
            Thread.ofPlatform().daemon().name("Litematica schematic reader ", 0).priority(Thread.MIN_PRIORITY).factory());

    public enum State { LOADING, RESIDENT, EMBEDDED, CACHED, RENDERED, UNAVAILABLE }

    public record Stamp(long size, FileTime modified, FileTime created)
    {
        public static Stamp read(Path path) throws IOException
        {
            var attrs = Files.readAttributes(path, BasicFileAttributes.class);
            if (!attrs.isRegularFile()) throw new IOException("Not a file: " + path);
            return new Stamp(attrs.size(), attrs.lastModifiedTime(), attrs.creationTime());
        }
    }

    public final Path file;
    private final PreviewAtlas atlas;
    private final long started = System.nanoTime();
    private final CompletableFuture<Boolean> generation = cacheReady;
    private final Future<?> job;
    private volatile boolean closed;
    private volatile State state = State.LOADING;

    private volatile Future<?> read, render;
    private volatile boolean invalidated;

    private Stamp stamp;
    private Pixels pixels;

    public record Pixels(int side, byte[] rgba)
    {
        public static Pixels embedded(int[] argb)
        {
            if (argb == null || argb.length == 0 || argb.length > 1024*1024) return null;
            int side = (int) Math.sqrt(argb.length);
            if (side * side != argb.length) return null;
            byte[] rgba = new byte[Math.multiplyExact(argb.length, 4)];
            int i = 0;
            for (int pixel : argb)
            {
                rgba[i++] = (byte) (pixel >> 16);
                rgba[i++] = (byte) (pixel >> 8);
                rgba[i++] = (byte) pixel;
                rgba[i++] = (byte) (pixel >> 24);
            }
            return new Pixels(side, rgba);
        }
    }

    public ThumbnailRequest(Path file, Stamp previous, PreviewAtlas atlas)
    {
        this.file = file;
        this.atlas = atlas;

        this.stamp = previous;
        job = generation.thenRunAsync(() -> lookup(previous), LOOKUP);
    }

    /** Called on the render thread. Only disk workers take the publication lock. */
    public static CompletableFuture<Boolean> clearCache()
    {
        if (!cacheReady.isDone()) return cacheReady;
        var ready = new CompletableFuture<Boolean>();
        cacheReady = ready;
        LOOKUP.execute(() ->
        {
            boolean success = false;
            try
            {
                synchronized (CACHE)
                {
                    var legacy=ROOT.resolve("vanilla-26.2-v3");
                    success = deleteEntries(CACHE, ".rgba") & deleteEntries(CACHE.resolve("index"), ".ref")
                            & deleteEntries(legacy,".rgba") & deleteEntries(legacy.resolve("index"),".ref");
                }
            }
            catch (RuntimeException e) { Litematica.LOGGER.warn("Cannot clear thumbnail cache", e); }
            finally { ready.complete(success); }
        });
        return ready;
    }

    private static boolean deleteEntries(Path directory, String suffix)
    {
        if (Files.notExists(directory)) return true;
        if (!Files.isDirectory(directory.getParent(), LinkOption.NOFOLLOW_LINKS) ||
                !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return false;
        boolean success = true;
        try (var files = Files.newDirectoryStream(directory, "*" + suffix))
        {
            for (Path path : files)
            {
                String name = path.getFileName().toString();
                if (!HASH.matcher(name.substring(0, name.length() - suffix.length())).matches() ||
                        !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
                try { Files.deleteIfExists(path); }
                catch (IOException e)
                {
                    success = false;
                    Litematica.LOGGER.warn("Cannot delete thumbnail cache entry {}", path, e);
                }
            }
        }
        catch (IOException e)
        {
            Litematica.LOGGER.warn("Cannot list thumbnail cache {}", directory, e);
            return false;
        }
        return success;
    }

    public State state() { return state; }
    public Stamp stamp() { return stamp; }


    public boolean takeInvalidation()
    {
        if (!invalidated) return false;
        invalidated = false;
        return true;
    }

    public Pixels takePixels()
    {
        if (state == State.LOADING || pixels == null) return null;
        // A replacement can complete between the grid's invalidation poll and this read.
        // Installing it already replaces the old texture with the same identifier.
        invalidated = false;
        Pixels result = pixels;
        pixels = null;
        return result;
    }

    @Override public void close()
    {
        closed = true;
        job.cancel(false);
        Future<?> reader = read;
        if (reader != null) reader.cancel(true);
        Future<?> pending = render;
        if (pending != null) pending.cancel(true);
    }

    // Do not materialize Regions or the BlockStates long arrays for a browser preview.
    public static Pair<SchematicSchema, SchematicMetadata> readMetadata(Path file) throws IOException
    {
        String name = file.getFileName().toString();
        if (FileType.fromName(name) != FileType.LITEMATICA_SCHEMATIC)
            return LitematicaSchematic.readMetadataAndVersionFromFile(file.getParent(), name);

        var fields = new CollectFields(new FieldSelector(IntTag.TYPE, "Version"),
                new FieldSelector(IntTag.TYPE, "MinecraftDataVersion"), new FieldSelector(CompoundTag.TYPE, "Metadata"));
        NbtIo.parseCompressed(file, fields, NbtAccounter.create(16L << 20));
        if (!(fields.getResult() instanceof CompoundTag root)) return null;
        int version = root.getIntOr("Version", -1);
        if (version < 1 || version > LitematicaSchematic.SCHEMATIC_VERSION) return null;
        var meta = new SchematicMetadata();
        meta.readData(DataConverterNbt.fromVanillaCompound(root.getCompoundOrEmpty("Metadata")));
        meta.setFileType(FileType.LITEMATICA_SCHEMATIC);
        return Pair.of(new SchematicSchema(version, root.getIntOr("MinecraftDataVersion", -1)), meta);
    }

    private void lookup(Stamp previous)
    {
        try
        {
            stamp = Stamp.read(file);
            if (stamp.equals(previous))
            {
                state = State.RESIDENT;
                return;
            }
            if (previous != null)
            {

                invalidated = true;
            }
            if (closed) return;

            // Each hint contains the SHA-256 of the compressed file and the image side.
            // The stamp is only a shortcut. Renamed files still share the content cache.
            String identity = file.toAbsolutePath().normalize() + "\n" + stamp;
            Path hint = CACHE.resolve("index").resolve(DigestUtils.sha256Hex(identity) + ".ref");
            if (Files.isRegularFile(hint))
            {
                try (var input = Files.newInputStream(hint))
                {
                    byte[] ref = input.readNBytes(37);
                    if (ref.length == 36)
                    {
                        Path cache = CACHE.resolve(HexFormat.of().formatHex(ref, 0, 32) + ".rgba");
                        if (loadPixels(cache, ByteBuffer.wrap(ref).getInt(32))) return;
                    }
                }
                catch (IOException ignored) { /* Rebuild the index on a cache miss. */ }
            }
            // Partition by input size before hashing so even a folder of
            // oversized files cannot block small previews or disk hits.
            ExecutorService queue = stamp.size() >= (12L << 20) ? LARGE :
                    stamp.size() >= (512L << 10) ? MEDIUM : READ;
            if (!closed) read = queue.submit(() -> resolve(hint));
        }
        catch (Exception e)
        {
            invalidated = previous != null;
            if (!closed) Litematica.LOGGER.warn("Cannot check thumbnail for {}", file, e);
        }
        finally
        {
            if (read == null && state == State.LOADING) state = State.UNAVAILABLE;
        }
    }

    private void resolve(Path hint)
    {
        try
        {
            if (closed) return;
            byte[] digest;
            try (var in = Files.newInputStream(file)) { digest = DigestUtils.sha256(in); }
            if (closed) return;
            Path cache = CACHE.resolve(HexFormat.of().formatHex(digest) + ".rgba");
            if (loadPixels(cache, JavaPreview.SIDE))
            {
                remember(hint, digest, JavaPreview.SIDE);
                return;
            }
            // The full reader already streams through Regions. Avoid a second
            // gzip pass just to find a possible embedded preview.
            if (FileType.fromName(file.getFileName().toString()) == FileType.LITEMATICA_SCHEMATIC) {
                if (stamp.size() >= (512L << 10)) renderMissing(hint, digest, cache);
                else render = RENDER.submit(() -> renderMissing(hint, digest, cache));
                return;
            }
            var metadata = plus.MetadataCache.read(file);
            if (closed) return;
            if (metadata != null && metadata.getRight() != null)
            {
                SchematicMetadata meta = metadata.getRight();
                var embedded = Pixels.embedded(meta.getPreviewImagePixelData());
                if (embedded != null)
                {

                    finish(hint, digest, cache, embedded, State.EMBEDDED);
                    return;
                }
            }

        }
        catch (Exception e)
        {
            if (!closed) Litematica.LOGGER.warn("Cannot read preview for {}", file, e);
        }
        finally
        {
            if (render == null && state == State.LOADING) state = State.UNAVAILABLE;
        }
    }

    private void renderMissing(Path hint, byte[] digest, Path cache)
    {
        try
        {
            if (closed) return;
            if (loadPixels(cache, JavaPreview.SIDE))
            {
                remember(hint, digest, JavaPreview.SIDE);
                return;
            }
            byte[] pixels = PreviewSamples.thumbnail(file, () -> closed, atlas);
            if (pixels != null && !closed) finish(hint, digest, cache, new Pixels(JavaPreview.SIDE, pixels), State.RENDERED);
        }
        catch (Exception | LinkageError e)
        {
            if (!closed) Litematica.LOGGER.warn("Cannot render preview for {}", file, e);
        }
        finally
        {
            if (state == State.LOADING) state = State.UNAVAILABLE;
        }
    }

    private void finish(Path hint, byte[] digest, Path cache, Pixels data, State result) throws IOException
    {
        if (closed || !stamp.equals(Stamp.read(file))) return;
        pixels = data;
        state = result;
        report(result);
        try
        {
            store(cache, data.rgba());
            remember(hint, digest, data.side());
        }
        catch (IOException e) { Litematica.LOGGER.warn("Cannot cache thumbnail for {}", file, e); }
    }

    private void report(State source)
    {
        if (Boolean.getBoolean("plus.previewProfile"))
            Litematica.LOGGER.info("Preview {} {} {} ms", file.getFileName(), source, (System.nanoTime()-started)/1_000_000);
    }

    private void store(Path target, byte[] bytes) throws IOException
    {
        synchronized (CACHE)
        {
            if (generation == cacheReady) publish(target, bytes);
        }
    }

    private void remember(Path hint, byte[] digest, int side)
    {
        try { store(hint, ByteBuffer.allocate(36).put(digest).putInt(side).array()); }
        catch (IOException e) { Litematica.LOGGER.debug("Cannot save thumbnail index {}", hint, e); }
    }

    private boolean loadPixels(Path path, int side)
    {
        if (side <= 0 || side > 1024) return false;
        int size = side * side * 4;
        try (var in = Files.newInputStream(path))
        {
            byte[] bytes = new byte[size];
            if (in.readNBytes(bytes, 0, size) != size || in.read() != -1) return false;
            pixels = new Pixels(side, bytes);
            state = State.CACHED;
            report(state);
            return true;
        }
        catch (IOException ignored) { return false; }
    }

    static void publish(Path target, byte[] bytes) throws IOException
    {
        Path tmp = Files.createTempFile(Files.createDirectories(target.getParent()), "thumb-", ".tmp");
        try
        {
            Files.write(tmp, bytes);
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
        finally { Files.deleteIfExists(tmp); }
    }
}
