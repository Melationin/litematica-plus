package fi.dy.masa.litematica.render.schematic;

import java.util.Arrays;
import java.util.BitSet;
import net.minecraft.core.Direction;

/** One byte per cell plus the six neighbouring 16x16 planes. The planes
 * keep neighbour reads local to a tile on all graphics backends. */
final class OverlayField
{
    static final int CELLS = 4096, SIZE = CELLS + 6 * 256;
    static final Direction[] SIDES = Direction.values();
    final byte[] data = new byte[SIZE];
    final BitSet changed = new BitSet();
    final BitSet affected = new BitSet();
    boolean full = true;
    int count;
    private final ProjectionRenderBackend renderer;

    OverlayField(ProjectionRenderBackend renderer)
    {
        this.renderer = renderer;
        renderer.queue(this);
    }

    static int cell(int x, int y, int z) { return x | z << 4 | y << 8; }

    static int faceCell(Direction d, int uv)
    {
        int a = uv & 15, b = uv >> 4, fixed = (d.ordinal() & 1) * 15;
        return switch (d.getAxis())
        {
            case X -> cell(fixed, b, a);
            case Y -> cell(a, fixed, b);
            case Z -> cell(a, b, fixed);
        };
    }

    void border(Direction d, int uv, byte value)
    {
        int at = CELLS + d.ordinal() * 256 + uv;
        if (data[at] == value) return;
        data[at] = value;
        renderer.queue(this);
        if (!full)
        {
            changed.set(at);
            affected.set(faceCell(d, uv));
        }
    }

    void replace(byte[] types)
    {
        if (types == null) Arrays.fill(data, 0, CELLS, (byte) 0);
        else System.arraycopy(types, 0, data, 0, CELLS);
        count = 0;
        for (int i = 0; i < CELLS; i++) if (data[i] != 0) ++count;
        full = true;
        renderer.queue(this);
    }

    void patch(ProjectionRenderer.Tile tile, int index, byte value)
    {
        if (data[index] == value) return;
        if (data[index] == 0) ++count;
        if (value == 0) --count;
        data[index] = value;
        renderer.queue(this);
        if (!full)
        {
            changed.set(index);
            affected.set(index);
        }
        int x = index & 15, y = index >> 8, z = index >> 4 & 15;
        for (var d : SIDES)
        {
            int u = x + d.getStepX(), v = y + d.getStepY(), w = z + d.getStepZ();
            if (((u | v | w) & ~15) == 0)
            {
                if (!full) affected.set(cell(u, v, w));
                continue;
            }
            var other = tile.neighbour(d);
            if (other == null) continue;
            int uv = switch (d.getAxis())
            {
                case X -> z + 16 * y;
                case Y -> x + 16 * z;
                case Z -> x + 16 * y;
            };
            other.border(d.getOpposite(), uv, value);
        }
    }

    void connect(ProjectionRenderer.Tile tile)
    {
        for (var d : SIDES)
        {
            var other = tile.neighbour(d);
            if (other == null) continue;
            for (int uv = 0; uv < 256; ++uv)
            {
                border(d, uv, other.data[faceCell(d.getOpposite(), uv)]);
                other.border(d.getOpposite(), uv, data[faceCell(d, uv)]);
            }
        }
    }

    void uploaded()
    {
        full = false;
        changed.clear();
        affected.clear();
    }
}
