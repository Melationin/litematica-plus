package fi.dy.masa.litematica.schematic;

import java.nio.file.Path;
import java.io.*;
import java.nio.ByteBuffer;
import fi.dy.masa.litematica.schematic.container.PackedWords;

public final class SerialPreview {
    public static LitematicReader.Preview decode(Path file, boolean custom) throws IOException {
        return LitematicReader.preview(file,true,custom ? LitematicReader.Decoder.SCHEMATIC : LitematicReader.Decoder.JDK);
    }
    public static void checkPages() throws IOException {
        // Multiple slot rotations, sparse pages, byte order and a partial final page.
        try (var pipeline = new PackedWords.Pipeline()) {
            for (int size : new int[]{1, 255, 256, 257, 32768, 524301}) {
                var data = ByteBuffer.allocate(size * Long.BYTES);
                for (int i=0; i<size; i++)
                    data.putLong(i%773==0 || i==size-1 ? 0x123456789abcdef0L ^ i : 0);
                var actual = pipeline.read(new DataInputStream(new ByteArrayInputStream(data.array())),size);
                for (int i=0; i<size; i++)
                    if (actual.get(i)!=data.getLong(i*8)) throw new AssertionError("Wrong word "+i);
            }
            try {
                pipeline.read(new DataInputStream(new ByteArrayInputStream(new byte[300000])),50000);
                throw new AssertionError("Accepted a truncated array");
            } catch (EOFException expected) {}
        }
        try (var pipeline = new PackedWords.Pipeline()) {
            Thread.currentThread().interrupt();
            try {
                pipeline.read(new DataInputStream(InputStream.nullInputStream()),1);
                throw new AssertionError("Ignored interrupt");
            } catch (InterruptedIOException expected) {
                if (!Thread.interrupted()) throw new AssertionError("Lost interrupt");
            }
        }
    }

    public static LitematicReader.Preview read(Path file) throws IOException {
        return LitematicReader.preview(file, false);
    }
}
