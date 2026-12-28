package fi.dy.masa.litematica.gui.thumbnail;

import java.nio.*;
import java.util.IdentityHashMap;
import java.util.function.BooleanSupplier;
import fi.dy.masa.litematica.Litematica;
import static fi.dy.masa.litematica.gui.thumbnail.PreviewAtlas.*;

/** Optional, worker-only compute. Keep one uploaded scene across camera changes. */
final class PreviewDevice implements AutoCloseable {
    private static VulkanPreview shared;
    private static boolean unavailable;
    private static long reserved, generation;
    private static final long BUDGET=640L<<20;
    private boolean enabled;
    private VulkanPreview.Storage storage;
    private int bytes;

    final boolean parallel;
    PreviewDevice(boolean enabled) { this(enabled,true); }
    PreviewDevice(boolean enabled, boolean parallel) {
        this.enabled=enabled;
        this.parallel=parallel;
    }

    boolean draw(PreviewSamples view,int first,int target,int mip,BooleanSupplier cancelled) {
        if (!enabled || view.side>OrbitPreview.SIDE) return false;
        try {
            if (storage==null) {
                long start=PreviewSamples.PROFILE?System.nanoTime():0;
                var layout=new Layout(view.scene,cancelled);
                synchronized (PreviewDevice.class) {
                    if (unavailable || reserved+layout.size*4L>BUDGET) {
                        enabled=false;
                        return false;
                    }
                    if (shared==null) {
                        unavailable=true;
                        shared=new VulkanPreview();
                        unavailable=false;
                    }
                    bytes=layout.size*4;
                    storage=shared.allocate(bytes);
                    reserved+=bytes;
                    generation++;
                }
                layout.upload(storage.mapped().asIntBuffer(),cancelled);
                if (PreviewSamples.PROFILE) view.setupNs=System.nanoTime()-start;
                if (Boolean.getBoolean("plus.previewProfile"))
                    Litematica.LOGGER.info("GPU preview uploaded {} bytes, {} px",bytes,view.side);
            }
            if (!cancelled.getAsBoolean()) shared.dispatch(storage,view,first,target,mip);
            return true;
        } catch (java.util.concurrent.CancellationException e) {
            close();
            return true;
        } catch (Exception | LinkageError e) {
            enabled=false;
            close();
            synchronized (PreviewDevice.class) { retireIfIdle(); }
            Litematica.LOGGER.warn("Falling back to CPU preview: {}",e.toString());
            return false;
        }
    }

    @Override public void close() {
        if (storage!=null) synchronized (PreviewDevice.class) {
            shared.release(storage);
            reserved-=bytes;
            storage=null;
            retireIfIdle();
        }
    }

    private static void retireIfIdle() {
        if (reserved!=0 || shared==null) return;
        long ticket=++generation;
        java.util.concurrent.CompletableFuture.delayedExecutor(10,java.util.concurrent.TimeUnit.SECONDS).execute(()->{
            synchronized (PreviewDevice.class) {
                if (ticket==generation && reserved==0 && shared!=null) {
                    shared.close();
                    shared=null;
                }
            }
        });
    }

    static final int PIXELS=OrbitPreview.SIDE*OrbitPreview.SIDE;
    private static final int HEADER=3*PIXELS;
    // Reserve full-resolution RGBA and two packed accumulation words per pixel, then region records, sparse page tables,
    // little-endian word pairs, palette offsets and pre-tinted mip chains.
    private static final class Layout {
        final JavaPreview.Frame frame;
        final java.util.ArrayList<short[]> sizes=new java.util.ArrayList<>();
        final IdentityHashMap<Faces,Integer> materials=new IdentityHashMap<>();
        final IdentityHashMap<Face,Integer> textures=new IdentityHashMap<>();
        int size;
        Layout(JavaPreview.Frame frame, BooleanSupplier cancelled) {
            this.frame=frame;
            if (frame.regions().size()>512) throw new IllegalArgumentException("Too many regions");
            size=HEADER+1+frame.regions().size()*10;
            for (var r:frame.regions()) {
                if (r.w()+ (long)r.h()+r.d()>32768 || (long)r.w()*r.h()*r.d()>0xffffffffL)
                    throw new IllegalArgumentException("Preview exceeds GPU traversal budget");
                var words=r.words();
                int pages=Math.ceilDiv(words.length(),256);
                reserve(pages+r.colors().length);
                short[] lengths=new short[pages];
                sizes.add(lengths);
                for(int page=0;page<pages;page++) {
                    if ((page&255)==0 && cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
                    if (!words.hasPage(page)) continue;
                    int n=pageSize(r,page);
                    lengths[page]=(short)n;
                    reserve(n);
                }
            }
            for (var r:frame.regions()) {
                for(var m:r.colors()) if (m!=null && !materials.containsKey(m)) {
                    materials.put(m,reserve(6));
                    for(var face:faces(m)) textures.computeIfAbsent(face,f->reserve(341));
                }
            }
        }
        // Repeating palette IDs are periodic in the packed stream even when
        // the air ID isn't zero or a block straddles two 64-bit words.
        private static int period(JavaPreview.Region r) {
            return r.bits()/Integer.lowestOneBit(r.bits());
        }
        private static int pageSize(JavaPreview.Region r,int page) {
            var words=r.words();
            int start=page*256, limit=Math.min(words.length(),start+256);
            int period=period(r), changed=0;
            if (limit-start<period) return 512;
            int ref=start;
            for(int j=start+period;j<limit;j++) {
                if(words.get(j)!=words.get(ref)) changed++;
                if(++ref==start+period) ref=start;
            }
            return Math.min(512,16+2*(period+changed));
        }

        private int reserve(int n) {
            int start=size;
            size=Math.addExact(size,n);
            if (size-HEADER>128*1024*1024) throw new IllegalArgumentException("Preview exceeds 512 MiB");
            return start;
        }
        private static Face[] faces(Faces m) {
            return new Face[]{m.east(),m.top(),m.south(),m.west(),m.bottom(),m.north()};
        }
        void upload(IntBuffer dst,BooleanSupplier cancelled) {
            int base=HEADER+1, regionIndex=0;
            int[] tmp=new int[512];
            dst.put(HEADER,frame.regions().size());
            int at=base+frame.regions().size()*10;
            for(var r:frame.regions()) {
                var words=r.words();
                int pages=Math.ceilDiv(words.length(),256);
                short[] lengths=sizes.get(regionIndex++);
                int palette=at+pages;
                dst.position(base).put(r.x()).put(r.y()).put(r.z()).put(r.w()).put(r.h()).put(r.d())
                        .put(r.bits()).put(at).put(palette).put(r.colors().length);
                int next=palette+r.colors().length;
                for(int i=0;i<pages;i++) {
                    if ((i&255)==0 && cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
                    if (!words.hasPage(i)) {dst.put(at+i,0);continue;}
                    int limit=Math.min(words.length(),(i+1)*256);
                    int start=next;
                    int pageSize=lengths[i];
                    if (pageSize==512) {
                        dst.put(at+i,start);
                        int cursor=0;
                        for(int j=i*256;j<limit;j++) {
                            long value=words.get(j);
                            tmp[cursor++]=(int)value;
                            tmp[cursor++]=(int)(value>>>32);
                        }
                        next+=512;
                    } else {
                        dst.put(at+i,start|Integer.MIN_VALUE);
                        int cursor=16;
                        int period=period(r);
                        for(int j=0;j<period;j++) {
                            long value=words.get(i*256+j);
                            tmp[cursor++]=(int)value; tmp[cursor++]=(int)(value>>>32);
                        }
                        int ref=i*256;
                        for(int group=0;group<8;group++) {
                            int mask=0, first=i*256+group*32;
                            tmp[2*group+1]=start+cursor;
                            for (int j=first;j<Math.min(first+32,limit);j++) {
                                long value=words.get(j);
                                long expected=words.get(ref);
                                if(++ref==i*256+period) ref=i*256;
                                if (value==expected) continue;
                                mask|=1<<(j-first);
                                tmp[cursor++]=(int)value;
                                tmp[cursor++]=(int)(value>>>32);
                            }
                            tmp[2*group]=mask;
                        }
                        next=start+cursor;
                    }
                    if (next-start!=pageSize) throw new IllegalStateException("Page size mismatch");
                    dst.put(start,tmp,0,pageSize);
                }
                dst.position(palette);
                for(var m:r.colors()) dst.put(m==null?0:materials.get(m));
                at=next;
                base+=10;
            }
            materials.forEach((m,index)->{
                dst.position(index);
                for(var face:faces(m)) dst.put(textures.get(face) | (face.glass()?Integer.MIN_VALUE:face.translucent()?0x40000000:0));
            });
            if (at>size) throw new IllegalStateException("Preview layout overflow");
            textures.forEach((face,index)->{
                dst.position(index);
                for(int n=16;n>0;n>>=1) for(int y=0;y<n;y++) for(int x=0;x<n;x++)
                    dst.put(face.sample((x+.5)/n,(y+.5)/n,n));
            });
        }
    }
}
