package fi.dy.masa.litematica.gui.thumbnail;

import java.lang.foreign.*;
import java.util.*;
import static java.lang.foreign.ValueLayout.*;

/** Mirror sparse 256-word pages and raw atlas levels once, outside both timed loops. */
final class PackedBenchmark {
    private final Arena arena;
    private final Map<PreviewAtlas.Face,MemorySegment> faces = new IdentityHashMap<>();

    private PackedBenchmark(Arena arena) { this.arena=arena; }

    private MemorySegment face(PreviewAtlas.Face f) {
        if (f==null) return MemorySegment.NULL;
        if (faces.containsKey(f)) return faces.get(f);
        var ptr=arena.allocate(24,8);
        ptr.set(ADDRESS,0,arena.allocateFrom(JAVA_INT,f.pixels()));
        ptr.set(ADDRESS,8,face(f.under()));
        ptr.set(JAVA_INT,16,f.tint());
        faces.put(f,ptr);
        return ptr;
    }

    private void region(MemorySegment out, JavaPreview.Region r) {
        int[] fields={r.x(),r.y(),r.z(),r.w(),r.h(),r.d(),r.bits(),r.colors().length};
        MemorySegment.copy(fields,0,out,JAVA_INT,0,8);
        var words=r.words();
        var pages=arena.allocate(ADDRESS,Math.ceilDiv(words.length(),256));
        long[] tmp=new long[256];
        for (int i=0;i<words.length();i+=256) {
            long mask=0;
            for (int j=0;j<Math.min(256,words.length()-i);j++) mask|=(tmp[j]=words.get(i+j));
            if (mask!=0) pages.setAtIndex(ADDRESS,i/256,arena.allocateFrom(JAVA_LONG,tmp));
        }
        out.set(ADDRESS,32,pages);
        var palette=arena.allocate(ADDRESS,3L*r.colors().length);
        int index=0;
        for (var m:r.colors()) {
            if (m!=null) {
                palette.setAtIndex(ADDRESS,index,face(m.top()));
                palette.setAtIndex(ADDRESS,index+1,face(m.east()));
                palette.setAtIndex(ADDRESS,index+2,face(m.south()));
            }
            index+=3;
        }
        out.set(ADDRESS,40,palette);
    }

    static void run(String name, JavaPreview.Frame frame) throws Throwable {
        try (var arena=Arena.ofConfined()) {
            var mirror=new PackedBenchmark(arena);
            int count=frame.regions().size();
            var regions=arena.allocate(count*48L,8);
            for (int i=0;i<count;i++) mirror.region(regions.asSlice(i*48L,48),frame.regions().get(i));
            var view=arena.allocateFrom(JAVA_DOUBLE,JavaPreview.S,JavaPreview.C,JavaPreview.H,
                    frame.centerX(),frame.centerY(),frame.scale(),frame.side(),frame.mip());
            var pixels=arena.allocate(frame.side()*frame.side()*4L);
            for (int round=0;round<=5;round++) {
                byte[][] results=new byte[2][];
                for (int i=0;i<2;i++) {
                    int mode=(round+i)%2;
                    long start=System.nanoTime();
                    if (mode==0) results[0]=JavaPreview.draw(frame,()->false);
                    else {
                        TuffRenderer.Library.PACKED.invokeExact(regions,count,view,pixels);
                        results[1]=pixels.toArray(JAVA_BYTE);
                    }
                    double ms=(System.nanoTime()-start)/1e6;
                    System.out.printf(Locale.ROOT,"KERNEL %s %d %s %.4f%n",name,round,mode==0?"java":"cpp",ms);
                }
                int mismatch=Arrays.mismatch(results[0],results[1]);
                if (mismatch>=0) throw new AssertionError("Mismatch at byte "+mismatch);
            }
        }
    }
}
