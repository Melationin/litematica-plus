package fi.dy.masa.litematica.gui.thumbnail;

import java.nio.file.Path;
import java.util.Locale;
import fi.dy.masa.litematica.schematic.LitematicReader;

final class PreviewComparison {
    static void run(Path file,PreviewAtlas atlas) throws Exception {
        long start=System.nanoTime();
        var frame=JavaPreview.prepare(LitematicReader.preview(file),()->false,atlas,JavaPreview.SIDE);
        String name=file.getFileName().toString();
        System.out.println("PARSED "+name+" "+(System.nanoTime()-start)/1e6);
        System.out.println("WORKERS "+PreviewSamples.parallelism());
        try(var gpu=new PreviewDevice(true);var cpu=new PreviewDevice(false,false);var pool=new PreviewDevice(false)) {
            for(int round=0;round<=5;round++) {
                for(int side:new int[]{112,256,192}) {
                    byte[][] images=new byte[3][];
                    for(int i=0;i<3;i++) {
                        int mode=(round+i)%3;
                        boolean hardware=mode==2;
                        var device=hardware?gpu:mode==1?pool:cpu;
                        long begin=System.nanoTime();
                        var v=new PreviewSamples(frame,Math.toRadians(40),Math.toRadians(30),
                                side,side==192?1:160.0/61,side==192);
                        ThumbnailRequest.Pixels result=null;
                        if(side==256) {
                            for(int target=1;target<=16;target*=2) result=v.render(device,target,()->false);
                        } else result=v.render(device,side==112?0:16,()->false);
                        long elapsed=System.nanoTime()-begin;
                        if(result==null || hardware && v.readbacks!=(side==256?5:1))
                            throw new AssertionError("Empty, CPU fallback or wrong readback count");
                        images[mode]=result.rgba();
                        System.out.printf(Locale.ROOT,"TRIO %s %d %d %s %.4f %.4f %.4f %.4f %.4f %.4f %d%n",name,
                                round,side,hardware?"gpu":mode==1?"pool":"cpu",elapsed/1e6,v.setupNs/1e6,v.waitNs/1e6,
                                v.readNs/1e6,v.gpuNs/1e6,v.copyNs/1e6,v.readbacks);
                    }
                    if(!java.util.Arrays.equals(images[0],images[1])) throw new AssertionError("CPU mismatch");
                    long error=0;
                    for(int j=0;j<images[0].length;j++)
                        error+=Math.abs((images[0][j]&255)-(images[2][j]&255));
                    double diff=(double)error/images[0].length;
                    System.out.println("DIFF "+name+" "+round+" "+side+" "+diff);
                    if(diff>1) throw new AssertionError("GPU mismatch "+diff);
                }
            }
        }
    }
}
