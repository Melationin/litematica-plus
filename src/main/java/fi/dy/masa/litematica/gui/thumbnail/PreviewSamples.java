package fi.dy.masa.litematica.gui.thumbnail;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RecursiveAction;
import java.util.function.BooleanSupplier;
import fi.dy.masa.litematica.schematic.LitematicReader;

/** Stratified 4x4 grid. Each prefix of four covers all quadrants. */
final class PreviewSamples {
    private final boolean thumbnail;
    private static final ForkJoinPool POOL=new ForkJoinPool(
            4,pool->{
                var worker=ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(pool);
                worker.setName("Plus DDA "+worker.getPoolIndex());
                worker.setPriority(Thread.MIN_PRIORITY);
                return worker;
            },null,true);
    static int parallelism() { return POOL.getParallelism(); }
    private static final int[] ORDER={5,11,12,2, 10,4,3,13, 1,15,8,6, 14,0,7,9};
    final JavaPreview.Frame scene;
    final double s,c,t,h,step,horizontal,cx,cy;
    final int side,mip;
    final byte[] rgba;
    private short[] sums;
    private double[] depth;
    private final Bounds[] bounds;
    private int count, gpuCount;
    int readbacks;
    long gpuNs,copyNs;
    static final boolean PROFILE=Boolean.getBoolean("plus.previewProfile");
    long setupNs,submitNs,waitNs,readNs,accumulateNs,resolveNs,activeNs;
    final long[] passes=PROFILE?new long[16]:null;

    static byte[] thumbnail(Path file, BooleanSupplier cancel, PreviewAtlas atlas) throws IOException {
        var scene=JavaPreview.prepare(LitematicReader.preview(file),cancel,atlas,JavaPreview.SIDE);
        if (scene==null || cancel.getAsBoolean()) return null;
        var view=new PreviewSamples(scene,Math.toRadians(40),Math.toRadians(30),JavaPreview.SIDE,1,true);
        try (var device=new PreviewDevice(false)) {
            var image=view.render(device,16,cancel);
            return image==null?null:image.rgba();
        }
    }

    ThumbnailRequest.Pixels render(PreviewDevice device,int target,BooleanSupplier cancel) {
        if (cancel.getAsBoolean()) return null;
        int level=mip;
        // CPU and GPU track separate histories. A mid-frame GPU failure
        // restarts on the CPU without mixing partial results.
        if (device.draw(this,gpuCount,target,level,cancel)) {
            if (cancel.getAsBoolean()) return null;
            gpuCount=target;
            if (!thumbnail) return new ThumbnailRequest.Pixels(side,rgba.clone());
            for(int i=3;i<rgba.length;i+=4) if(rgba[i]!=0)
                return new ThumbnailRequest.Pixels(side,rgba.clone());
            return null;
        }
        if (depth==null) depth=new double[side*side];
        if (target==0) {
            cpu(.5,.5,level,cancel,device.parallel);
            return cancel.getAsBoolean()?null:new ThumbnailRequest.Pixels(side,rgba.clone());
        }
        if (sums==null) sums=new short[rgba.length];
        while(count<target) {
            if (cancel.getAsBoolean()) return null;
            long begin=PROFILE?System.nanoTime():0;
            int cell=ORDER[count];
            double ox=((cell&3)+.5)*.25, oy=((cell>>2)+.5)*.25;
            cpu(ox,oy,mip,cancel,device.parallel);
            if (cancel.getAsBoolean()) return null;
            long drawn=PROFILE?System.nanoTime():0;
            for(int i=0;i<rgba.length;i+=4) if(rgba[i+3]!=0) {
                int alpha=rgba[i+3]&255;
                for(int j=0;j<3;j++) sums[i+j]+=((rgba[i+j]&255)*alpha+127)/255;
                sums[i+3]+=alpha;
            }
            if (PROFILE) {
                long now=System.nanoTime();
                accumulateNs+=now-drawn;
                passes[count]=now-begin;
            }
            count++;
        }
        long resolve=PROFILE?System.nanoTime():0;
        byte[] result=new byte[rgba.length];
        boolean hit=false;
        for(int i=0;i<result.length;i+=4) {
            int n=sums[i+3];
            if(n==0) continue;
            hit=true;
            for(int j=0;j<3;j++) result[i+j]=(byte)(Math.min(255,(255*sums[i+j]+n/2)/n));
            result[i+3]=(byte)((n+count/2)/count);
        }
        if (PROFILE) resolveNs+=System.nanoTime()-resolve;
        return hit || !thumbnail ? new ThumbnailRequest.Pixels(side,result):null;
    }

    private record Bounds(double x,double y,double halfWidth,double halfHeight) {}
    private static double nonzero(double v) { return Math.abs(v)<1e-12?1e-12:v; }

    PreviewSamples(JavaPreview.Frame scene,double yaw,double pitch,int side,double aspect,boolean thumbnail) {
        this(scene,yaw,pitch,side,aspect,thumbnail,1,0,0);
    }

    PreviewSamples(JavaPreview.Frame scene,double yaw,double pitch,int side,double aspect,boolean thumbnail,
                   double zoom,double offsetX,double offsetY) {
        this.thumbnail=thumbnail; this.scene=scene; this.side=side;
        s=nonzero(Math.sin(yaw)); c=nonzero(Math.cos(yaw));
        t=nonzero(Math.sin(pitch)); h=nonzero(Math.cos(pitch));
        double left=Double.POSITIVE_INFINITY, top=left, right=-left, bottom=-top;
        var regions=scene.regions();
        bounds=new Bounds[regions.size()];
        for (int i=0;i<regions.size();i++) {
            var r=regions.get(i);
            double x=r.x()+r.w()*.5, y=r.y()+r.h()*.5, z=r.z()+r.d()*.5;
            double a=c*x-s*z, b=t*(s*x+c*z)-h*y;
            double w=(Math.abs(c)*r.w()+Math.abs(s)*r.d())*.5;
            double v=(Math.abs(t*s)*r.w()+Math.abs(t*c)*r.d()+h*r.h())*.5;
            bounds[i]=new Bounds(a,b,w,v);
            left=Math.min(left,a-w);
            right=Math.max(right,a+w);
            top=Math.min(top,b-v);
            bottom=Math.max(bottom,b+v);
        }

        // Encode the rectangular projection in a square texture. Blitting it to
        // the panel restores equal world-space scale along both screen axes.
        double fit=thumbnail ? scene.scale() : Math.max((right-left)/aspect,bottom-top)/(side*.94);
        cx=(left+right)*.5+offsetX*fit*side*aspect;
        cy=(top+bottom)*.5+offsetY*fit*side;
        step=fit/zoom;
        horizontal=step*aspect;
        mip=Integer.highestOneBit(Math.clamp((int)(4/Math.max(step,horizontal)),1,16));
        rgba=new byte[side*side*4];
    }

    private void cpu(double ox,double oy,int mip,BooleanSupplier cancel,boolean parallel) {
        if (!parallel || POOL.getParallelism()==1) {
            rows(0,side,ox,oy,mip,cancel);
            return;
        }
        // A worker owns its entire scanline range across all overlapping regions.
        class Strip extends RecursiveAction {
            final int first,last;
            Strip(int first,int last) { this.first=first; this.last=last; }
            @Override protected void compute() {
                if (cancel.getAsBoolean()) return;
                if (last-first<=8) rows(first,last,ox,oy,mip,cancel);
                else {
                    int mid=(first+last)>>>1;
                    invokeAll(new Strip(first,mid),new Strip(mid,last));
                }
            }
        }
        POOL.invoke(new Strip(0,side));
    }

    private void rows(int first,int last,double ox,double oy,int mip,BooleanSupplier cancel) {
        var regions=scene.regions();
        Arrays.fill(depth,first*side,last*side,Double.NEGATIVE_INFINITY);
        Arrays.fill(rgba,first*side*4,last*side*4,(byte)0);

        for (int i=0;i<regions.size();i++) {
            var r=regions.get(i);
            var box=bounds[i];
            int x0=Math.max(0,(int)((box.x-box.halfWidth-cx)/horizontal+side/2));
            int x1=Math.min(side,1+(int)((box.x+box.halfWidth-cx)/horizontal+side/2));
            int y0=Math.max(first,(int)((box.y-box.halfHeight-cy)/step+side/2));
            int y1=Math.min(last,1+(int)((box.y+box.halfHeight-cy)/step+side/2));
            for (int py=y0;py<y1;py++) {
                if (cancel.getAsBoolean()) return;
                double b=cy+(py+oy-side/2)*step;
                for (int px=x0;px<x1;px++) {
                    double a=cx+(px+ox-side/2)*horizontal;
                    JavaPreview.trace(r,a*c+b*t*s-r.x(),-b*h-r.y(),-a*s+b*t*c-r.z(),
                            py*side+px,depth,rgba,mip,s*h,t,c*h,Double.POSITIVE_INFINITY);
                }
            }
        }

        // Only translucent first hits need further intersections. Search all
        // regions by depth, since file order has no relation to camera order.
        for (int py=first;py<last;py++) {
            if (cancel.getAsBoolean()) return;
            for (int px=0;px<side;px++) {
                int pixel=py*side+px, i=pixel*4;
                if (rgba[i+3]==0 || rgba[i+3]==-1) continue;
                double a=cx+(px+ox-side/2)*horizontal, b=cy+(py+oy-side/2)*step;
                double x=a*c+b*t*s, y=-b*h, z=-a*s+b*t*c;
                float red=0, green=0, blue=0, remain=1;
                while (rgba[i+3]!=0) {
                    float w=remain*((rgba[i+3]&255)/255f);
                    red+=w*(rgba[i]&255);
                    green+=w*(rgba[i+1]&255);
                    blue+=w*(rgba[i+2]&255);
                    remain-=w;
                    if (remain<.05f) break;
                    double limit=depth[pixel];
                    depth[pixel]=Double.NEGATIVE_INFINITY;
                    rgba[i+3]=0;
                    for (var r:regions)
                        JavaPreview.trace(r,x-r.x(),y-r.y(),z-r.z(),pixel,depth,rgba,mip,s*h,t,c*h,limit);
                }
                float coverage=1-remain;
                rgba[i]=(byte)Math.round(red/coverage);
                rgba[i+1]=(byte)Math.round(green/coverage);
                rgba[i+2]=(byte)Math.round(blue/coverage);
                rgba[i+3]=(byte)Math.round(255*coverage);
            }
        }
    }
}
