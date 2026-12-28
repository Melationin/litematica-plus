import fi.dy.masa.litematica.schematic.SchematicGzip;
import java.io.*;
import java.util.*;
import java.util.zip.*;

public class DeflateCheck {
    static byte[] encode(byte[] data,int level) throws IOException {
        var out=new ByteArrayOutputStream();
        try(var g=new GZIPOutputStream(out,true) {{def.setLevel(level);}}) {
            int split=data.length/2;
            g.write(data,0,split);
            g.flush();
            g.write(data,split,data.length-split);
        }
        return out.toByteArray();
    }
    static byte[] read(byte[] compressed) throws IOException {
        try(var stream=new SchematicGzip(new ByteArrayInputStream(compressed))) {
            return stream.readAllBytes();
        }
    }
    public static void main(String[] args) throws Exception {
        // Exercise optional extra, name, comment and header checksum fields.
        byte[] plain={1,2,3}, member=encode(plain,6);
        var optional=new ByteArrayOutputStream();
        member[3]=30;
        optional.write(member,0,10);
        optional.write(new byte[]{2,0,1,2,65,0,66,0});
        CRC32 crc=new CRC32();
        crc.update(optional.toByteArray());
        optional.write((int)crc.getValue());
        optional.write((int)(crc.getValue()>>>8));
        optional.write(member,10,member.length-10);
        if(!Arrays.equals(read(optional.toByteArray()),plain)) throw new AssertionError();
        Random r=new Random(20);
        for(int i=0;i<150;i++) {
            byte[] data=new byte[i<10?i:r.nextInt(1000000)];
            if(i%3!=0) r.nextBytes(data);
            if(i%3==1) for(int j=16;j<data.length;j++) data[j]=data[j%16];
            byte[] compressed=encode(data,i%10);
            if(!Arrays.equals(read(compressed),data)) throw new AssertionError(i);
            if(i<15) {
                var concat=new ByteArrayOutputStream();
                concat.write(compressed);
                concat.write(encode(new byte[0],5));
                if(!Arrays.equals(read(concat.toByteArray()),data)) throw new AssertionError();
                compressed[compressed.length-8]^=1;
                try {read(compressed);throw new AssertionError();} catch(ZipException ok) {}
                try {read(Arrays.copyOf(compressed,compressed.length-7));throw new AssertionError();} catch(EOFException ok) {}
            }
        }
        if(args.length>0) {
            byte[] a=new byte[65536],b=new byte[65536];
            int errors=0;
            try(var files=java.nio.file.Files.walk(java.nio.file.Path.of(args[0]))) {
                for(var p: files.filter(f->f.toString().endsWith(".litematic")).sorted().toList()) {
                    long size=0;
                    try(var first=new GZIPInputStream(java.nio.file.Files.newInputStream(p),65536);
                        var second=new SchematicGzip(java.nio.file.Files.newInputStream(p))) {
                        for(;;) {
                            int n=first.readNBytes(a,0,a.length);
                            if(second.readNBytes(b,0,b.length)!=n || Arrays.mismatch(a,0,n,b,0,n)!=-1)
                                throw new AssertionError(p+" at "+size);
                            if(n==0) break;
                            size+=n;
                        }
                        System.out.println("MATCH "+size+" "+p.getFileName());
                    } catch(IOException e) { errors++; System.out.println("ERROR "+p+" "+e); }
                }
            }
            if(errors!=0) throw new AssertionError(errors);
        }
        System.out.println("PASS");
    }
}