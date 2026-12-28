package fi.dy.masa.litematica.gui.thumbnail;

import java.nio.file.Path;

import java.util.concurrent.*;
import fi.dy.masa.litematica.Litematica;
import fi.dy.masa.litematica.schematic.LitematicReader;

/** One selected file, one in-flight frame. Mouse events only change the desired camera. */
public final class OrbitPreview implements AutoCloseable {
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("Plus orbit preview").priority(Thread.MIN_PRIORITY).factory());
    static final int SIDE=1080;
    private final Path path;
    private final PreviewAtlas atlas = PreviewAtlas.get();
    private JavaPreview.Frame scene; // worker only
    private Future<ThumbnailRequest.Pixels> pending;
    private final PreviewDevice device = new PreviewDevice(true);
    private PreviewSamples view;
    private volatile long revision;
    private long lastMotion;
    private int submitted, displayed;
    private long submittedRevision;
    private volatile boolean closed;
    private boolean readingFile;
    private double yaw=40, pitch=30, zoom=1, offsetX, offsetY;
    private boolean dirty=true, dragging, failed;

    public OrbitPreview(Path path) {
        this.path=path;
        // Queue parsing immediately, independently of the metadata panel.
        pending=WORKER.submit(()->{
            synchronized (this) {
                if (closed) return null;
                readingFile=true;
            }
            LitematicReader.Preview input;
            try { input=LitematicReader.preview(path); }
            finally { synchronized (this) { readingFile=false; } }
            if (!closed) scene=JavaPreview.prepare(input,()->closed,atlas,SIDE);
            return null;
        });
    }
    public boolean failed() { return failed; }

    private void invalidate() {
        revision++;
        dirty=true;
        displayed=0;
    }

    public int samples() { return displayed; }

    public void reset() {
        yaw=40;
        pitch=30;
        zoom=1;
        offsetX=offsetY=0;
        dragging=false;
        invalidate();
    }

    /** Anchor the point under the cursor, in fractions of the fitted view. */
    public void zoom(double delta,double x,double y) {
        double next=Math.clamp(zoom*Math.pow(1.2,delta),1,64);
        if (next==zoom) return;
        double shift=1/zoom-1/next;
        double limit=(1-1/next)*.5;
        offsetX=Math.clamp(offsetX+x*shift,-limit,limit);
        offsetY=Math.clamp(offsetY+y*shift,-limit,limit);
        zoom=next;
        lastMotion=System.nanoTime();
        dragging=true;
        invalidate();
    }

    public void drag(double dx,double dy) {
        yaw=((yaw-dx*1.5)%360+360)%360;
        pitch=Math.clamp(pitch+dy,-89.99,89.99);
        lastMotion=System.nanoTime();
        dragging=true;
        invalidate();
    }

    public void release() {
        if (dragging) invalidate();
        dragging=false;
    }

    @Override public synchronized void close() {
        closed=true;
        // Interrupt only our own file channel. The vanilla ZIP channel is shared
        // with all resource consumers and must never be closed by interruption.
        if (pending!=null) pending.cancel(readingFile);
        pending=null;
        WORKER.execute(device::close);
    }

    private double aspect;
    private long beginNs;
    private final long[] levels=new long[5];

    public ThumbnailRequest.Pixels poll(int width,int height) {
        if (dragging && displayed==1 && System.nanoTime()-lastMotion>350_000_000L) release();
        double ratio=(double)width/height;
        if (aspect!=ratio) {
            aspect=ratio;
            invalidate();
        }
        ThumbnailRequest.Pixels ready=null;
        if (pending!=null && pending.isDone()) {
            try {
                ready=pending.get();
                if (submittedRevision==revision) {
                    displayed=submitted;
                    if (PreviewSamples.PROFILE && displayed>0) {
                        long elapsed=System.nanoTime()-beginNs;
                        if (dragging) System.out.println("MOVENS "+path.getFileName()+" "+elapsed+" "+view.activeNs);
                        else {
                            levels[Integer.numberOfTrailingZeros(displayed)]=elapsed;
                            if (displayed==16 && view.readbacks>0) System.out.println("GPU_LEVELS_NS "+path.getFileName()+" "+
                                    view.setupNs+" "+view.activeNs+" "+view.gpuNs+" "+view.copyNs+" "+view.readNs+" "+
                                    view.readbacks+" "+java.util.Arrays.toString(levels));
                            else if (displayed==16) System.out.println("SPPNS "+path.getFileName()+" "+view.activeNs+" "+
                                    view.submitNs+" "+view.waitNs+" "+view.readNs+" "+view.accumulateNs+" "+
                                    view.resolveNs+" "+java.util.Arrays.toString(levels)+" "+java.util.Arrays.toString(view.passes));
                        }
                    }
                    failed=ready==null && submitted==16;
                } else if (submitted>1) ready=null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException e) {
                Litematica.LOGGER.warn("Preview unavailable for {}",path,e.getCause());
                failed=true;
                dirty=false;
                submitted=16;
            }
            pending=null;
        }
        if (pending==null && scene!=null && (dirty || (!dragging && submitted<16))) {
            double a=Math.toRadians(yaw), b=Math.toRadians(pitch);
            double scale=zoom, x=offsetX, y=offsetY;
            boolean moving=dragging, restart=dirty;
            int side=SIDE;
            int target=restart ? 1 : Math.min(16,submitted*2);
            long token=revision;
            if (restart && PreviewSamples.PROFILE) beginNs=System.nanoTime();
            submittedRevision=token;
            submitted=target;
            dirty=false;
            pending=WORKER.submit(()->{
                if (closed) return null;
                long start=PreviewSamples.PROFILE?System.nanoTime():0;
                if (restart) view=new PreviewSamples(scene,a,b,side,ratio,false,scale,x,y);
                // Finish a moving frame even if newer input arrived. Abort stale refinements.
                var pixels=view.render(device,moving?0:target,()->closed || (!moving && token!=revision));
                if (PreviewSamples.PROFILE) view.activeNs+=System.nanoTime()-start;
                return pixels;
            });
        }
        return ready;
    }
}
