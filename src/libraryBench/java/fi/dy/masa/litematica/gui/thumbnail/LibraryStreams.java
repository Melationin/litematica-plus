package fi.dy.masa.litematica.gui.thumbnail;

import java.io.*;

public final class LibraryStreams implements InflateBenchmark.Factory {
    public InputStream open(InputStream in,int mode) throws IOException {
        return switch(mode) {
            case 3 -> new com.jcraft.jzlib.GZIPInputStream(in,65536,true);
            case 4 -> new io.nayuki.deflate.GzipInputStream(new BufferedInputStream(in,65536));
            default -> throw new IllegalArgumentException();
        };
    }
}
