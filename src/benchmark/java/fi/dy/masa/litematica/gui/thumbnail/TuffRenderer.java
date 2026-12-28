package fi.dy.masa.litematica.gui.thumbnail;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.net.JarURLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import net.minecraft.client.Minecraft;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Benchmark only. */
final class TuffRenderer
{
    static final int SIDE = 256;
    static final int BYTES = SIDE * SIDE * 4;
    static class Library
    {
        static final MethodHandle RENDER, PACKED;
        static final String ASSETS;

        static
        {
            try
            {

                var asset = Minecraft.class.getResource("/assets/minecraft/textures/block/stone.png");
                if (asset == null || !(asset.openConnection() instanceof JarURLConnection jar))
                    throw new IOException("Cannot locate Minecraft client JAR");
                ASSETS = Path.of(jar.getJarFileURL().toURI()).toString();

                Path dll = Path.of("../aligned/litematica_thumbnail.dll");
                var library = SymbolLookup.libraryLookup(dll.toAbsolutePath(), Arena.global());
                PACKED = Linker.nativeLinker().downcallHandle(library.findOrThrow("packed"),
                        FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, ADDRESS, ADDRESS));
                RENDER = Linker.nativeLinker().downcallHandle(library.findOrThrow("render_aligned"),
                        FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS));
            }
            catch (Exception e) { throw new ExceptionInInitializerError(e); }
        }
    }

    static byte[] render(Path file, double[] data) throws IOException
    {
        try (Arena arena = Arena.ofConfined())
        {
            MemorySegment path = arena.allocateFrom(file.toAbsolutePath().toString(), StandardCharsets.UTF_16LE);
            MemorySegment jar = arena.allocateFrom(Library.ASSETS, StandardCharsets.UTF_16LE);
            MemorySegment pixels = arena.allocate(BYTES, 4);
            MemorySegment error = arena.allocate(1024);
            var metrics = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_DOUBLE, data);
            int result = (int) Library.RENDER.invokeExact(path, jar, pixels, BYTES, error, 1024, metrics);
            System.arraycopy(metrics.toArray(java.lang.foreign.ValueLayout.JAVA_DOUBLE),0,data,0,10);
            if (result == 0 && data[4] == 0) return null;
            if (result != 0) throw new IOException("TuffViewer: " + error.getString(0));
            for (int i = 3; i < BYTES; i += 4)
                if (pixels.get(JAVA_BYTE, i) != 0) return pixels.toArray(JAVA_BYTE);
            throw new IOException("No visible blocks");
        }
        catch (Error | IOException e) { throw e; }
        catch (Throwable t) { throw new IOException("Native thumbnail call failed", t); }
    }
}
