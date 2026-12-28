package fi.dy.masa.litematica.gui.thumbnail;

import java.nio.file.Path;
import java.nio.file.Files;
import java.util.List;
import fi.dy.masa.litematica.schematic.LitematicReader;
import net.minecraft.client.Minecraft;

public final class PreviewBenchmark {
    public static void start(Minecraft mc) {
        var atlas = PreviewAtlas.get();
        Thread.ofPlatform().name("Preview benchmark").start(() -> {
            try {
                Path directory = Path.of("../client-browserWorld/schematics");
                List<Path> files = List.of(Path.of("../../src/smoke/mixed.litematic"),
                        directory.resolve("01 黄金岛.litematic"), directory.resolve("03 遗落之境.litematic"),
                        directory.resolve("02 故宫.litematic"));
                if (Boolean.getBoolean("plus.comparePreview")) {
                    for (Path file : files) PreviewComparison.run(file,atlas);
                    System.out.println("COMPARE PASS");
                    mc.execute(mc::stop);
                    return;
                }
                if (Boolean.getBoolean("plus.inflateBench")) {
                    InflateBenchmark.run(files,atlas);
                    System.out.println("INFLATE PASS");
                    mc.execute(mc::stop);
                    return;
                }
                if (Boolean.getBoolean("plus.pipelineBench"))
                    fi.dy.masa.litematica.schematic.SerialPreview.checkPages();
                for (var file : files) {
                    if (!Files.isRegularFile(file)) throw new IllegalArgumentException(file.toString());
                    if (Boolean.getBoolean("plus.pipelineBench")) {
                        compare(file, atlas);
                        continue;
                    }
                    var view = new double[10];
                    PackedBenchmark.run(file.getFileName().toString(),
                            JavaPreview.prepare(LitematicReader.preview(file),()->false,atlas,256));
                    var names = new String[]{"java","cpp1","cpp3","gzipJ","gzipC"};
                    for (int round=0; round<=5; round++) {
                        byte[][] images = new byte[3][];
                        long bytes = 0;
                        for (int i=0; i<5; i++) {
                            int mode = (i+round)%5;
                            var data = java.util.Arrays.copyOf(view,10);
                            data[4] = mode==1 ? 1 : mode==2 ? 3 : 0;
                            long start = System.nanoTime();
                            if (mode==3) {
                                try (var in = new java.util.zip.GZIPInputStream(
                                        new java.io.BufferedInputStream(Files.newInputStream(file),65536),65536)) {
                                    data[9]=in.transferTo(java.io.OutputStream.nullOutputStream());
                                }
                            } else if (mode==4) TuffRenderer.render(file,data);
                            else if (mode==0) {
                                var input=LitematicReader.preview(file);
                                data[6]=(System.nanoTime()-start)/1e6;
                                var frame=JavaPreview.prepare(input,()->false,atlas,256);
                                long draw=System.nanoTime();
                                data[5]=(draw-start)/1e6;
                                data[7]=data[5]-data[6];
                                images[0]=JavaPreview.draw(frame,()->false);
                                data[8]=(System.nanoTime()-draw)/1e6;
                                if (round==0) {
                                    view[0]=frame.centerX();
                                    view[1]=frame.centerY();
                                    view[2]=frame.scale()*128;
                                    view[3]=Double.NEGATIVE_INFINITY;
                                    for (var r:frame.regions()) view[3]=Math.max(view[3],10+
                                            (r.x()+(double)r.w())*JavaPreview.X+(r.y()+(double)r.h())*JavaPreview.Y+
                                            (r.z()+(double)r.d())*JavaPreview.Z);
                                }
                            } else images[mode]=TuffRenderer.render(file,data);
                            double ms = (System.nanoTime()-start)/1e6;
                            if (mode>=3) {
                                if (bytes!=0 && bytes!=(long)data[9]) throw new AssertionError("gzip length");
                                bytes=(long)data[9];
                            }
                            System.out.printf(java.util.Locale.ROOT,"PERF %s %d %s %.4f %.4f %.4f %.4f %.4f %.0f%n",
                                    file.getFileName(),round,names[mode],ms,data[5],data[6],data[7],data[8],data[9]);
                        }
                        if (!java.util.Arrays.equals(images[1],images[2])) throw new AssertionError("Thread mismatch");
                        int union=0, both=0;
                        for (int j=3; j<256*256*4; j+=4) {
                            boolean a=images[0][j]!=0, b=images[1][j]!=0;
                            if (a||b) union++;
                            if (a&&b) both++;
                        }
                        System.out.println("MASK " + file.getFileName() + " " + both + "/" + union);
                        if (both==0) throw new AssertionError("No overlap");
                    }
                }
                System.out.println("BENCH PASS");
                mc.execute(mc::stop);
            } catch (Throwable e) {
                e.printStackTrace();
                mc.execute(() -> { throw new AssertionError(e); });
            }
        });
    }

    private static void compare(Path file, PreviewAtlas atlas) throws Exception {
        byte[] reference = null;
        for (int round=0;round<=6;round++) {
            for (int i=0;i<2;i++) {
                boolean parallel = ((i+round)&1)!=0;
                long start=System.nanoTime();
                var input=parallel ? LitematicReader.preview(file)
                        : fi.dy.masa.litematica.schematic.SerialPreview.read(file);
                long loaded=System.nanoTime();
                var frame=JavaPreview.prepare(input,()->false,atlas,256);
                byte[] pixels=JavaPreview.draw(frame,()->false);
                long end=System.nanoTime();
                if (pixels==null || reference!=null && !java.util.Arrays.equals(pixels,reference))
                    throw new AssertionError("Preview mismatch "+file);
                reference=pixels;
                System.out.printf(java.util.Locale.ROOT,"PIPE %s %d %s %.4f %.4f%n",file.getFileName(),round,
                        parallel?"parallel":"serial",(loaded-start)/1e6,(end-start)/1e6);
            }
        }
    }
}
