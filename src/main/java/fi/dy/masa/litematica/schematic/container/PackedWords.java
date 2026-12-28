package fi.dy.masa.litematica.schematic.container;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.util.Arrays;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Pages of the original packed NBT words. Zero means palette index zero,
 * irrespective of which block the palette assigns to that index. */
public final class PackedWords
{
    private static final int SHIFT = 8, PAGE = 1 << SHIFT;
    private final int length;
    private final long[][] pages;
    // Large files would otherwise allocate hundreds of thousands of live 2 KiB
    // arrays during a dimension transition. Keep only sparse page IDs on heap.
    private static final int SLAB_SHIFT = 15, SLAB_WORDS = 1 << SLAB_SHIFT;
    private final LongBuffer[] slabs;
    private final int[] ids;
    private int used;

    private PackedWords(int length)
    {
        this.length = length;
        int slots = Math.ceilDiv(length, PAGE);
        if (length < 4 * SLAB_WORDS)
        {
            pages = new long[slots][];
            ids = null;
            slabs = null;
        }
        else
        {
            pages = null;
            ids = new int[slots];
            slabs = new LongBuffer[Math.ceilDiv(length, SLAB_WORDS)];
        }
    }

    private int allocatePage(int slot)
    {
        int start = used << SHIFT;
        if ((start & (SLAB_WORDS - 1)) == 0)
            slabs[start >>> SLAB_SHIFT] = ByteBuffer.allocateDirect(SLAB_WORDS * Long.BYTES)
                    .order(ByteOrder.nativeOrder()).asLongBuffer();
        ids[slot] = ++used;
        return start;
    }

    public static PackedWords read(DataInputStream in, int length, byte[] scratch) throws IOException
    {
        if (length < 0 || scratch.length == 0 || scratch.length % (PAGE * 8) != 0) throw new IOException("Invalid packed array");
        PackedWords result = new PackedWords(length);
        ByteBuffer bytes = ByteBuffer.wrap(scratch);
        var words = bytes.asLongBuffer();
        for (int base = 0; base < length; )
        {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
            int count = Math.min(length - base, words.capacity());
            in.readFully(scratch, 0, count * Long.BYTES);
            result.unpack(scratch, words, base, count);
            base += count;
        }
        return result;
    }

    private static final byte[] ZERO = new byte[PAGE * Long.BYTES];

    private void unpack(byte[] data, LongBuffer words, int base, int count)
    {
        for (int i = 0; i < count; i += PAGE)
        {
            int n = Math.min(PAGE, count - i);
            int from = i * Long.BYTES;
            if (Arrays.mismatch(data, from, from + n * Long.BYTES, ZERO, 0, n * Long.BYTES) < 0) continue;
            int slot = (base + i) >>> SHIFT;
            if (pages != null)
            {
                long[] page = new long[n];
                words.get(i, page);
                pages[slot] = page;
            }
            else
            {
                int start = allocatePage(slot);
                slabs[start >>> SLAB_SHIFT].put(start & (SLAB_WORDS - 1), words, i, n);
            }
        }
    }

    /** One ordered consumer per large thumbnail. The caller owns the gzip stream.
     * A slot cannot be refilled until its previous unpack has completed. */
    public static final class Pipeline implements AutoCloseable
    {
        private static final int BYTES = 512 * 1024;
        private final java.util.concurrent.ExecutorService worker = Executors.newSingleThreadExecutor(
                Thread.ofPlatform().daemon().name("Plus preview unpack").priority(Thread.MIN_PRIORITY).factory());
        private final Slot[] slots = { new Slot(), new Slot() };

        private static final class Slot
        {
            final byte[] data = new byte[BYTES];
            final LongBuffer words = ByteBuffer.wrap(data).asLongBuffer();
            Future<?> pending;

            void await() throws IOException
            {
                if (pending == null) return;
                try { pending.get(); }
                catch (InterruptedException e)
                {
                    Thread.currentThread().interrupt();
                    throw new java.io.InterruptedIOException();
                }
                catch (ExecutionException e)
                {
                    if (e.getCause() instanceof Error error) throw error;
                    throw new IOException("Cannot unpack BlockStates", e.getCause());
                }
                pending = null;
            }
        }

        public PackedWords read(DataInputStream in, int length) throws IOException
        {
            if (length < 0) throw new IOException("Invalid packed array");
            PackedWords result = new PackedWords(length);
            int next = 0;
            for (int base = 0; base < length; )
            {
                if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
                Slot slot = slots[next++ % slots.length];
                slot.await();
                int offset = base;
                int count = Math.min(length - base, slot.words.capacity());
                in.readFully(slot.data, 0, count * Long.BYTES);
                slot.pending = worker.submit(() -> result.unpack(slot.data, slot.words, offset, count));
                base += count;
            }
            for (Slot slot : slots) slot.await();
            return result;
        }

        @Override public void close()
        {
            worker.shutdownNow();
        }
    }

    public boolean hasPage(int page) {
        return pages == null ? ids[page] != 0 : pages[page] != null;
    }

    public int length() { return length; }

    public long get(int index)
    {
        if (pages == null)
        {
            int id = ids[index >>> SHIFT];
            if (id == 0) return 0;
            int at = ((id - 1) << SHIFT) + (index & (PAGE - 1));
            return slabs[at >>> SLAB_SHIFT].get(at & (SLAB_WORDS - 1));
        }
        long[] page = pages[index >>> SHIFT];
        return page == null ? 0 : page[index & (PAGE - 1)];
    }

    void set(int index, long value)
    {
        int slot = index >>> SHIFT;
        if (pages == null)
        {
            int id = ids[slot];
            if (id == 0 && value == 0) return;
            int start = id == 0 ? allocatePage(slot) : (id - 1) << SHIFT;
            int at = start + (index & (PAGE - 1));
            slabs[at >>> SLAB_SHIFT].put(at & (SLAB_WORDS - 1), value);
            return;
        }
        long[] page = pages[slot];
        if (page == null)
        {
            if (value == 0) return;
            pages[slot] = page = new long[Math.min(PAGE, length - (slot << SHIFT))];
        }
        page[index & (PAGE - 1)] = value;
    }

    long[] toArray()
    {
        long[] data = new long[length];
        if (pages == null)
        {
            for (int i = 0; i < ids.length; ++i)
            {
                if (ids[i] == 0) continue;
                int start = (ids[i] - 1) << SHIFT;
                int target = i << SHIFT;
                slabs[start >>> SLAB_SHIFT].get(start & (SLAB_WORDS - 1), data, target, Math.min(PAGE, length - target));
            }
            return data;
        }
        for (int i = 0; i < pages.length; i++)
            if (pages[i] != null) System.arraycopy(pages[i], 0, data, i << SHIFT, pages[i].length);
        return data;
    }
}
