package fi.dy.masa.litematica.schematic.container;

import java.util.Arrays;
import java.util.stream.LongStream;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import io.netty.buffer.ByteBuf;
import org.apache.commons.lang3.Validate;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.PrimitiveCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

public class LitematicaBitArray
{
    public static final Codec<LitematicaBitArray> CODEC = RecordCodecBuilder.create(
            inst -> inst.group(
                    PrimitiveCodec.INT.fieldOf("BitsPerEntry").forGetter(get -> get.bitsPerEntry),
                    PrimitiveCodec.LONG.fieldOf("Size").forGetter(get -> get.arraySize),
                    PrimitiveCodec.LONG_STREAM.fieldOf("Array").forGetter(
                            get -> Arrays.stream(get.getBackingLongArray()))
            ).apply(inst, LitematicaBitArray::new)
    );
    public static final StreamCodec<ByteBuf, LitematicaBitArray> PACKET_CODEC = new StreamCodec<>()
    {
        @Override
        public void encode(@Nonnull ByteBuf buf, LitematicaBitArray value)
        {
            ByteBufCodecs.INT.encode(buf, value.bitsPerEntry);
            ByteBufCodecs.LONG.encode(buf, value.arraySize);
            ByteBufCodecs.LONG_ARRAY.encode(buf, value.getBackingLongArray());
        }

        @Override
        public @Nonnull LitematicaBitArray decode(@Nonnull ByteBuf buf)
        {
            return new LitematicaBitArray(
                    ByteBufCodecs.INT.decode(buf),
                    ByteBufCodecs.LONG.decode(buf),
                    ByteBufCodecs.LONG_ARRAY.decode(buf)
            );
        }
    };
    /** The long array that is used to store the data for this BitArray. */
    private final long[] longArray;
    private final PackedWords pages;

    LitematicaBitArray(int bits, long volume, PackedWords data)
    {
        Validate.inclusiveBetween(1, 32, bits);
        if (volume <= 0 || Math.ceilDiv(Math.multiplyExact(volume, bits), 64L) != data.length())
            throw new IllegalArgumentException("BlockStates length does not match region dimensions");
        arraySize = volume;
        bitsPerEntry = bits;
        maxEntryValue = (1L << bits) - 1;
        pages = data;
        longArray = null;
    }

    private long word(int i) { return pages == null ? longArray[i] : pages.get(i); }

    private void word(int i, long value)
    {
        if (pages == null) longArray[i] = value;
        else pages.set(i, value);
    }
    /** Number of bits a single entry takes up */
    private final int bitsPerEntry;
    /**
     * The maximum value for a single entry. This also works as a bitmask for a single entry.
     * For instance, if bitsPerEntry were 5, this value would be 31 (ie, {@code 0b00011111}).
     */
    private final long maxEntryValue;
    /** Number of entries in this array (<b>not</b> the length of the long array that internally backs this array) */
    private final long arraySize;

    public LitematicaBitArray(int bitsPerEntryIn, long arraySizeIn)
    {
        this(bitsPerEntryIn, arraySizeIn, (long[]) null);
    }

    public LitematicaBitArray(int bitsPerEntryIn, long arraySizeIn, @Nullable long[] longArrayIn)
    {
        Validate.inclusiveBetween(1L, 32L, bitsPerEntryIn);
        this.pages = null;
        this.arraySize = arraySizeIn;
        this.bitsPerEntry = bitsPerEntryIn;
        this.maxEntryValue = (1L << bitsPerEntryIn) - 1L;

        if (longArrayIn != null)
        {
            this.longArray = longArrayIn;
        }
        else
        {
            this.longArray = new long[(int) (roundUp(arraySizeIn * bitsPerEntryIn, 64L) / 64L)];
        }
    }

    private LitematicaBitArray(int bitsPerEntryIn, long arraySizeIn, LongStream longArrayIn)
    {
        this(bitsPerEntryIn, arraySizeIn, longArrayIn.toArray());
    }

    public void setAt(long index, int value)
    {
        //Validate.inclusiveBetween(0L, this.arraySize - 1L, index);
        //Validate.inclusiveBetween(0L, this.maxEntryValue, value);
        long startOffset = index * (long) this.bitsPerEntry;
        int startArrIndex = (int) (startOffset >> 6); // startOffset / 64
        int endArrIndex = (int) (((index + 1L) * (long) this.bitsPerEntry - 1L) >> 6);
        int startBitOffset = (int) (startOffset & 0x3F); // startOffset % 64
        word(startArrIndex, word(startArrIndex) & ~(this.maxEntryValue << startBitOffset) | ((long) value & this.maxEntryValue) << startBitOffset);

        if (startArrIndex != endArrIndex)
        {
            int endOffset = 64 - startBitOffset;
            int j1 = this.bitsPerEntry - endOffset;
            word(endArrIndex, word(endArrIndex) >>> j1 << j1 | ((long) value & this.maxEntryValue) >> endOffset);
        }
    }

    public int getAt(long index)
    {
        //Validate.inclusiveBetween(0L, this.arraySize - 1L, index);
        long startOffset = index * (long) this.bitsPerEntry;
        int startArrIndex = (int) (startOffset >> 6); // startOffset / 64
        int endArrIndex = (int) (((index + 1L) * (long) this.bitsPerEntry - 1L) >> 6);
        int startBitOffset = (int) (startOffset & 0x3F); // startOffset % 64

        if (startArrIndex == endArrIndex)
        {
            return (int) (word(startArrIndex) >>> startBitOffset & this.maxEntryValue);
        }
        else
        {
            int endOffset = 64 - startBitOffset;
            return (int) ((word(startArrIndex) >>> startBitOffset | word(endArrIndex) << endOffset) & this.maxEntryValue);
        }
    }

    /** Test a contiguous run without unpacking each air id. */
    boolean isZero(long index, int length)
    {
        long start = index * bitsPerEntry;
        long end = start + (long) length * bitsPerEntry;
        int first = (int) (start >>> 6), last = (int) ((end - 1) >>> 6);
        long lo = -1L << (int) start, hi = -1L >>> (int) -end;
        if (first == last) return (word(first) & lo & hi) == 0;
        if ((word(first) & lo) != 0 || (word(last) & hi) != 0) return false;
        for (int i = first + 1; i < last; ++i) if (word(i) != 0) return false;
        return true;
    }

    public long[] getBackingLongArray()
    {
        return pages == null ? longArray : pages.toArray();
    }

    public long size()
    {
        return this.arraySize;
    }

    public static long roundUp(long value, long interval)
    {
        if (interval == 0L)
        {
            return 0L;
        }
        else if (value == 0L)
        {
            return interval;
        }
        else
        {
            if (value < 0L)
            {
                interval *= -1L;
            }

            long remainder = value % interval;

            return remainder == 0L ? value : value + interval - remainder;
        }
    }
}
