package fi.dy.masa.litematica.gui.thumbnail;

import fi.dy.masa.litematica.schematic.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

final class InflateBenchmark {
    interface Factory { InputStream open(InputStream in, int mode) throws IOException; }
    private static Factory extra;
    private static InputStream open(Path p,int mode) throws IOException {
        var source=Files.newInputStream(p);
        try { return mode>=3 ? extra.open(source,mode) : mode==1 ? new SchematicGzip(source) : new GZIPInputStream(source,65536); }
        catch(IOException failure) {source.close();throw failure;}
    }

    private static long verify(Path p,int mode) throws IOException {
        byte[] a=new byte[65536], b=new byte[a.length];
        long total=0;
        try(var first=open(p,0);var second=open(p,mode)) {
            for(;;) {
                int n=first.readNBytes(a,0,a.length);
                if(second.readNBytes(b,0,b.length)!=n || Arrays.mismatch(a,0,n,b,0,n)!=-1)
                    throw new AssertionError(p+" at "+total);
                if(n==0) return total;
                total+=n;
            }
        }
    }

    static void run(List<Path> originals,PreviewAtlas atlas) throws Exception {
        Path dir=Path.of(System.getProperty("user.home"),"Downloads","投影文件夹");
        var files=new ArrayList<>(originals);
        try(var entries=Files.walk(dir)) {
            entries.filter(p->Set.of("故宫东北2500x2500.litematic","music1.litematic","女武神空间站.litematic","data3.litematic")
                .contains(p.getFileName().toString())).sorted().forEach(files::add);
        }
        byte[] buffer=new byte[65536];
        boolean libraries=Boolean.getBoolean("plus.libraryBench");
        if(libraries) extra=(Factory)Class.forName(InflateBenchmark.class.getPackageName()+".LibraryStreams")
                .getConstructor().newInstance();
        int modes=libraries?5:3;
        for(Path file:files) {
            long bytes=verify(file,1);
            if(libraries) for(int m=3;m<=4;m++) {
                System.out.println("VERIFY "+file.getFileName()+" "+m);
                if(verify(file,m)!=bytes) throw new AssertionError(file);
            }
            for(int round=0;round<=3;round++) for(int i=0;i<modes;i++) {
                int mode=(round+i)%modes;
                long count=0;
                double[] metrics=new double[10];
                long start=System.nanoTime();
                if(mode==2) {
                    TuffRenderer.render(file,metrics);
                    count=(long)metrics[9];
                } else try(var stream=open(file,mode)) {
                    for(int n;(n=stream.read(buffer))>=0;) count+=n;
                }
                double elapsed=(System.nanoTime()-start)/1e6;
                if(count!=bytes) throw new AssertionError(file+" "+count+" vs "+bytes);
                System.out.printf(Locale.ROOT,"INFLATE %s %d %d %d %.3f%n",file.getFileName(),bytes,round,mode,elapsed);
            }
        }
        if(libraries) return;
        for(Path file:originals) {
            byte[] reference=JavaPreview.render(file,()->false,atlas,256);
            if (reference==null) throw new AssertionError(file);
            for(int round=0;round<=4;round++) for(int i=0;i<2;i++) {
                int mode=(round+i)%2;
                long start=System.nanoTime();
                var input=SerialPreview.decode(file,mode==1);
                long decoded=System.nanoTime();
                var frame=JavaPreview.prepare(input,()->false,atlas,256);
                var rgba=JavaPreview.draw(frame,()->false);
                long end=System.nanoTime();
                if(rgba==null || reference!=null && !Arrays.equals(reference,rgba)) throw new AssertionError(file);
                reference=rgba;
                System.out.printf(Locale.ROOT,"IMAGE %s %d %d %.3f %.3f%n",file.getFileName(),round,mode,(decoded-start)/1e6,(end-start)/1e6);
            }
        }
    }
}
