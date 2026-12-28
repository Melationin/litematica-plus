package fi.dy.masa.litematica.world;

import java.util.BitSet;
import java.util.IdentityHashMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.MissingPaletteEntryException;

/** Resolve chunks on the game thread. Only translation previews may
 * borrow sections. Never expose the level or a chunk to the worker. */
public final class ClientSnapshot
{
    private final int x0, y0, z0, width, height;
    private final LevelChunkSection[] sections;
    private final boolean borrowed;
    private final int loaded;
    private final int emptyCoverage;

    /** Render thread only. Adjacent, misaligned tiles often sample the
     * same section. Discard the live keys after this scheduling pass. */
    public static final class Batch
    {
        private final IdentityHashMap<LevelChunkSection, LevelChunkSection> copies = new IdentityHashMap<>();

        private int references;

        public ClientSnapshot tile(ClientLevel level, int x, int y, int z, boolean borrow)
        {
            return new ClientSnapshot(level, x, y, z, x + 15, y + 15, z + 15, this, borrow);
        }

        public int copiedSections() { return copies.size(); }
        public int borrowedReferences() { return references; }
        public void clear()
        {
            if (!copies.isEmpty()) copies.clear();
            references = 0;
        }
    }

    public ClientSnapshot(ClientLevel level, int x, int y, int z, int maxX, int maxY, int maxZ)
    {
        this(level, x, y, z, maxX, maxY, maxZ, null, false);
    }

    private ClientSnapshot(ClientLevel level, int x, int y, int z, int maxX, int maxY, int maxZ,
                           Batch batch, boolean borrow)
    {
        borrowed = borrow;
        x0 = x >> 4;
        y0 = y >> 4;
        z0 = z >> 4;
        width = 1 + (maxX >> 4) - x0;
        height = 1 + (maxY >> 4) - y0;
        int depth = 1 + (maxZ >> 4) - z0;
        LevelChunkSection[] data = null;
        int mask = 0;
        for (int dz = 0; dz < depth; ++dz)
            for (int dx = 0; dx < width; ++dx)
            {
                var chunk = level.getChunkSource().getChunkNow(x0 + dx, z0 + dz);
                if (chunk == null) continue;
                int column = dz * width + dx;
                mask |= 1 << column;
                for (int dy = 0; dy < height; ++dy)
                {
                    int index = level.getSectionIndexFromSectionY(y0 + dy);
                    if (index < 0 || index >= level.getSectionsCount()) continue;
                    var section = chunk.getSection(index);
                    if (!section.hasOnlyAir())
                    {
                        if (data == null) data = new LevelChunkSection[width * depth * height];
                        if (borrow)
                        {
                            data[column * height + dy] = section;
                            ++batch.references;
                        }
                        else data[column * height + dy] = batch == null ? section.copy()
                                : batch.copies.computeIfAbsent(section, LevelChunkSection::copy);
                    }
                }
            }
        sections = data;
        loaded = mask;
        emptyCoverage = data != null ? -1 : mask == 0 ? 0 : mask == (1 << (width * depth)) - 1 ? 1 : -1;
    }

    /** Uniform empty snapshots can reuse local visibility across translations.
     * Mixed loaded/unloaded columns still need per-cell comparison. */
    public int emptyCoverage() { return emptyCoverage; }

    /** Mark local 16-high rows that touch any non-air world section.
     * A translated section can overlap two rows, even below world Y zero. */
    public static void occupiedRows(ClientLevel level, int x, int baseY, int z, int from, int end, BitSet rows)
    {
        rows.clear();
        if (from >= end) return;
        int minSection = level.getMinY() >> 4;
        int first = Math.max(minSection, (baseY >> 4) + from);
        int last = Math.min(minSection + level.getSectionsCount() - 1, ((baseY - 1) >> 4) + end);
        for (int cx = x >> 4; cx <= (x + 15) >> 4; ++cx)
            for (int cz = z >> 4; cz <= (z + 15) >> 4; ++cz)
            {
                var chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk == null) continue;
                for (int sy = first; sy <= last; ++sy)
                {
                    if (chunk.getSection(sy - minSection).hasOnlyAir()) continue;
                    int local = (sy << 4) - baseY;
                    rows.set(Math.max(from, local >> 4), Math.min(end, ((local + 15) >> 4) + 1));
                }
            }
    }

    private int column(int x, int z) { return ((z >> 4) - z0) * width + (x >> 4) - x0; }
    public boolean loaded(int x, int z) { return (loaded & (1 << column(x, z))) != 0; }

    /** True only if all sections intersecting this tile's X row were empty
     * or absent at capture time. A tile spans at most two columns along X. */
    public boolean emptyRow(int y, int z)
    {
        if (sections == null) return true;
        int i = ((z >> 4) - z0) * width * height + (y >> 4) - y0;
        return sections[i] == null && (width == 1 || sections[i + height] == null);
    }

    /** A concurrent palette update produced an unusable ID. Discard the
     * entire result instead of committing an invented air block. */
    public static final class ReadConflict extends RuntimeException {}

    public BlockState state(int x, int y, int z)
    {
        if (sections == null) return Projection.AIR;
        var section = sections[column(x, z) * height + (y >> 4) - y0];
        if (section == null) return Projection.AIR;
        if (!borrowed) return section.getBlockState(x & 15, y & 15, z & 15);
        try
        {
            var value = section.getBlockState(x & 15, y & 15, z & 15);
            if (value != null) return value;
        }
        catch (MissingPaletteEntryException | IllegalStateException | IndexOutOfBoundsException conflict)
        {
            throw new ReadConflict();
        }
        throw new ReadConflict();
    }
}
