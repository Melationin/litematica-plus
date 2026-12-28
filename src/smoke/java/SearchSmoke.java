package smoke;

import java.nio.file.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.client.Minecraft;
import plus.SchematicIndex;

final class SearchSmoke {
    static void start(Minecraft mc) {
        Thread.startVirtualThread(() -> {
            try {
                Path root=Files.createDirectories(mc.gameDirectory.toPath().resolve("index-test"));
                for(int i=0;i<100;i++) {
                    Path dir=Files.createDirectories(root.resolve("dir"+i));
                    for(int j=0;j<100;j++) {
                        Path file=dir.resolve("黄金岛-"+i+"-"+j+".litematic");
                        if (!Files.exists(file)) Files.createFile(file);
                    }
                }
                AtomicInteger visits=new AtomicInteger();
                long start=System.nanoTime();
                try (var index=new SchematicIndex(root,p -> {
                    visits.incrementAndGet();
                    return p.toString().endsWith(".litematic");
                })) {
                    await(index,"",100);
                    long first=System.nanoTime();
                    await(index,"黄",10000);
                    long full=System.nanoTime();
                    int before=visits.get();
                    long[] times=new long[100];
                    for(int i=0;i<times.length;i+=5) {
                        times[i]=await(index,"黄金岛-1",1100);
                        times[i+1]=await(index,"黄金岛-12-",100);
                        times[i+2]=await(index,"黄金岛-12-5",11);
                        times[i+3]=await(index,"黄金岛-12-5|dir",111);
                        times[i+4]=await(index,"黄金",10000);
                    }
                    java.util.Arrays.sort(times);
                    System.out.printf("SEARCH first=%.2f full=%.2f ms, median=%.3f p95=%.3f ms visits=%d extra=%d%n",
                            (first-start)/1e6,(full-start)/1e6,times[50]/1e6,times[94]/1e6,before,visits.get()-before);
                    if(visits.get()!=before) throw new AssertionError("Rescanned during search");
                    index.search("黄");
                    index.search("dir");
                    await(index,"needle",0);
                    Path sub=Files.createTempDirectory(root,"new");
                    Path file=Files.createFile(sub.resolve("NEEDLE.litematic"));
                    await(index,"needle",1);
                    Files.move(file,sub.resolve("other.litematic"));
                    await(index,"needle",0);
                    await(index,"other",1);
                    Files.delete(sub.resolve("other.litematic"));
                    await(index,"other",0);
                    Files.delete(sub);
                    await(index,"",100);
                    System.out.println("SEARCH PASS");
                }
            } catch(Throwable e) { e.printStackTrace(); }
            finally { mc.execute(mc::stop); }
        });
    }
    static long await(SchematicIndex index,String query,int count) {
        long start=System.nanoTime();
        index.search(query);
        while (true) {
            var r=index.current();
            if (r!=null && r.entries().size()==count) return System.nanoTime()-start;
            if (System.nanoTime()-start>15_000_000_000L)
                throw new AssertionError(query+" expected "+count+" got "+(r==null?-1:r.entries().size()));
            LockSupport.parkNanos(50000);
        }
    }
}
