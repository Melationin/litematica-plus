package fi.dy.masa.litematica.schematic;

import java.io.*;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Objects;
import java.util.zip.CRC32;
import java.util.zip.ZipException;

/** Streaming RFC 1951 decoder with an RFC 1952 envelope. Lookahead includes
 * trailer bytes, so headers, stored blocks and trailers all use the same cursor. */
public final class SchematicGzip extends InputStream {
    private static final int HISTORY = 32768;
    private static final VarHandle LE = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final int[] ORDER = {16,17,18,0,8,7,9,6,10,5,11,4,12,3,13,2,14,1,15};
    private static final int[] LENGTH = {3,4,5,6,7,8,9,10,11,13,15,17,19,23,27,31,35,43,51,59,67,83,99,115,131,163,195,227,258};
    private static final Tree FIXED = new Tree(), FIXED_DIST = new Tree();
    static {
        int[] lengths = new int[288];
        Arrays.fill(lengths,0,144,8);
        Arrays.fill(lengths,144,256,9);
        Arrays.fill(lengths,256,280,7);
        Arrays.fill(lengths,280,288,8);
        try {
            FIXED.build(lengths,0,288,false);
            Arrays.fill(lengths,5);
            FIXED_DIST.build(lengths,0,32,false);
        } catch (ZipException e) { throw new ExceptionInInitializerError(e); }
    }

    // Low four bits store the code length. Zero entries denote invalid codes.
    private static final class Tree {
        private final int[] counts = new int[16], next = new int[16];
        private int[] table = new int[0];
        private int mask;
        void build(int[] lengths, int start, int n, boolean alphabet) throws ZipException {
            Arrays.fill(counts,0);
            int max=0;
            for (int i=start;i<start+n;i++) {
                int len=lengths[i];
                if (len!=0) counts[len]++;
                max=Math.max(max,len);
            }
            int code=0;
            for (int i=1;i<=max;i++) {
                code=(code+counts[i-1])<<1;
                next[i]=code;
                if (code+counts[i] > (1<<i)) throw new ZipException("Oversubscribed tree");
            }
            if ((max>1 || alphabet) && code+counts[max]!=(1<<max)) throw new ZipException("Incomplete tree");
            mask=(1<<max)-1;
            if (table.length<=mask) table=new int[mask+1];
            if (max<=1) Arrays.fill(table,0,mask+1,0);
            for (int i=0;i<n;i++) {
                int len=lengths[start+i];
                if (len==0) continue;
                int reversed=Integer.reverse(next[len]++) >>> (32-len);
                for (int j=reversed;j<=mask;j+=1<<len) table[j]=(i<<4)|len;
            }
        }
    }

    private final InputStream source;
    private final byte[] input=new byte[65536], window=new byte[HISTORY+262144];
    private final CRC32 crc=new CRC32();
    private final int[] lengths=new int[320];
    private final Tree lit=new Tree(), dist=new Tree(), alphabet=new Tree();
    private Tree literals, distances;
    private int cursor, limit, availableBits, pos, end, stored;
    private long bits, size;
    private boolean last, finished, closed;

    public SchematicGzip(InputStream source) throws IOException {
        this.source=source;
        header();
    }

    private int nextByte() throws IOException {
        if (cursor>=limit) {
            limit=source.read(input);
            cursor=0;
            if (limit<=0) return -1;
        }
        return input[cursor++]&255;
    }

    private void ensure(int n) throws IOException {
        if (availableBits>=n) return;
        if (limit-cursor>=4) {
            bits|=Integer.toUnsignedLong((int)LE.get(input,cursor))<<availableBits;
            cursor+=4;
            availableBits+=32;
        } else while (availableBits<n) {
            int b=nextByte();
            if (b<0) throw new EOFException("Truncated gzip stream");
            bits|=(long)b<<availableBits;
            availableBits+=8;
        }
    }

    private void drop(int n) { bits>>>=n; availableBits-=n; }
    private int take(int n) throws IOException {
        ensure(n);
        int v=(int)bits&((1<<n)-1);
        drop(n);
        return v;
    }

    private int symbol(Tree tree) throws IOException {
        ensure(15);
        int entry=tree.table[(int)bits&tree.mask];
        if (entry==0) throw new ZipException("Invalid Huffman code");
        drop(entry&15);
        return entry>>>4;
    }

    private int headerByte() throws IOException {
        int b=take(8);
        crc.update(b);
        return b;
    }

    private void header() throws IOException {
        crc.reset();
        if (headerByte()!=31 || headerByte()!=139 || headerByte()!=8) throw new ZipException("Invalid gzip header");
        int flags=headerByte();
        if ((flags&224)!=0) throw new ZipException("Reserved flags");
        for (int i=0;i<6;i++) headerByte();
        if ((flags&4)!=0) {
            int n=headerByte()|(headerByte()<<8);
            while (n-->0) headerByte();
        }
        if ((flags&8)!=0) while (headerByte()!=0) {}
        if ((flags&16)!=0) while (headerByte()!=0) {}
        if ((flags&2)!=0 && take(16)!=(crc.getValue()&65535)) throw new ZipException("Bad header CRC");
        crc.reset();
        size=0;
        last=false;
    }

    private void trailer() throws IOException {
        drop(availableBits&7);
        int check=take(16)|(take(16)<<16), bytes=take(16)|(take(16)<<16);
        if (check!=(int)crc.getValue() || bytes!=(int)size) throw new ZipException("Bad gzip CRC or length");
        if (availableBits==0) {
            int b=nextByte();
            if (b<0) { finished=true; return; }
            bits=b;
            availableBits=8;
        }
        header();
    }

    private void block() throws IOException {
        last=take(1)!=0;
        int type=take(2);
        if (type==0) {
            drop(availableBits&7);
            stored=take(16);
            if ((stored^take(16))!=65535) throw new ZipException("Bad stored length");
            return;
        }
        if (type==1) { literals=FIXED; distances=FIXED_DIST; return; }
        if (type==3) throw new ZipException("Reserved block type");
        int n=257+take(5), m=1+take(5), k=4+take(4);
        if (n>286 || m>30) throw new ZipException("Invalid tree sizes");
        Arrays.fill(lengths,0,19,0);
        for (int i=0;i<k;i++) lengths[ORDER[i]]=take(3);
        alphabet.build(lengths,0,19,true);
        for (int i=0;i<n+m;) {
            int s=symbol(alphabet);
            if (s<16) { lengths[i++]=s; continue; }
            if (s==16 && i==0) throw new ZipException("Missing previous length");
            int count=s==16?3+take(2):s==17?3+take(3):11+take(7);
            if (i+count>n+m) throw new ZipException("Length repeat overflow");
            Arrays.fill(lengths,i,i+count,s==16?lengths[i-1]:0);
            i+=count;
        }
        if (lengths[256]==0) throw new ZipException("Missing end code");
        lit.build(lengths,0,n,false);
        dist.build(lengths,n,m,false);
        literals=lit;
        distances=dist;
    }

    private void decode() throws IOException {
        byte[] out=window;
        int p=end;
        while (p<=out.length-258) {
            ensure(15);
            int entry=literals.table[(int)bits&literals.mask];
            if (entry==0) throw new ZipException("Bad literal");
            int prefix=(int)bits, width=entry&15;
            drop(width);
            int s=entry>>>4;
            if (s<256) { out[p++]=(byte)s; continue; }
            if (s==256) { literals=null; break; }
            if (s>285) throw new ZipException("Invalid length");
            int len=LENGTH[s-257];
            if (s>=265 && s<285) len+=take((s-261)>>2);
            ensure(15);
            int d=distances.table[(int)bits&distances.mask];
            if (d==0 || (d>>>4)>=30) throw new ZipException("Bad distance");
            drop(d&15);
            int code=d>>>4, extra=(code>>1)-1;
            int distance=code<4?code+1:1+((2+(code&1))<<extra)+take(extra);
            if (distance>size+p-HISTORY) throw new ZipException("Distance before history");
            if (distance==1) {
                // Repeated (258,1) pairs encode long constant runs. Consume identical
                // complete pairs only, without speculating across a block boundary.
                // prefix was captured with at least 15 bits of lookahead.
                int pair=width+(d&15);
                if (s==285 && pair<=8) {
                    int mask=(1<<pair)-1;
                    while (len+258<=out.length-p) {
                        ensure(pair);
                        if ((((int)bits^prefix)&mask)!=0) break;
                        drop(pair);
                        len+=258;
                    }
                }
                Arrays.fill(out,p,p+len,out[p-1]);
            } else {
                // An overlapping LZ match repeats the already expanded prefix.
                int copied=Math.min(distance,len);
                System.arraycopy(out,p-distance,out,p,copied);
                while (copied<len) {
                    int n=Math.min(copied,len-copied);
                    System.arraycopy(out,p,out,p+copied,n);
                    copied+=n;
                }
            }
            p+=len;
        }
        end=p;
    }

    private boolean refill() throws IOException {
        if (closed) throw new IOException("Stream closed");
        if (pos<end) return true;
        if (finished) return false;
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
        if (end!=0) System.arraycopy(window,end-HISTORY,window,0,HISTORY);
        pos=end=HISTORY;
        while (end<=window.length-258) {
            if (stored!=0) {
                while (availableBits>=8 && stored>0) { window[end++]=(byte)take(8); stored--; }
                while (stored>0 && end<window.length) {
                    if (cursor>=limit) { window[end++]=(byte)take(8); stored--; continue; }
                    int n=Math.min(Math.min(limit-cursor,stored),window.length-end);
                    System.arraycopy(input,cursor,window,end,n);
                    cursor+=n;
                    stored-=n;
                    end+=n;
                }
            } else if (literals!=null) decode();
            else if (last) {
                if (end>pos) break;
                trailer();
                if (finished) return false;
            } else block();
        }
        crc.update(window,pos,end-pos);
        size+=end-pos;
        return true;
    }

    @Override public int read() throws IOException {
        return refill()?window[pos++]&255:-1;
    }

    @Override public int read(byte[] dst,int off,int len) throws IOException {
        Objects.checkFromIndexSize(off,len,dst.length);
        if (len==0) return 0;
        if (!refill()) return -1;
        int n=Math.min(len,end-pos);
        System.arraycopy(window,pos,dst,off,n);
        pos+=n;
        return n;
    }

    @Override public void close() throws IOException {
        closed=true;
        source.close();
    }
}
