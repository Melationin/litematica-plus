package fi.dy.masa.litematica.render.schematic;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.BitSet;
import java.util.EnumMap;
import java.util.Map;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.shorts.ShortArrayList;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.util.BlockComparison;
import fi.dy.masa.litematica.world.ClientSnapshot;
import fi.dy.masa.litematica.world.Projection;
import fi.dy.masa.litematica.world.ProjectionComparisonService;
import fi.dy.masa.litematica.world.ProjectionComparisonService.Sample;

/** Only indices change when the client builds a block, the range changes, or
 * the projection moves. The worker never calls into ClientLevel or the GPU. */
final class Visibility
{
    record Options(Direction.Axis axis, int min, int max, int bottom, int top, boolean allChunks,
                   boolean collide, boolean sides, boolean outlines, boolean reduce, boolean fluids,
                   BlockComparison comparison) implements ProjectionComparisonService.Range
    {
        static Options capture(int bottom, int top)
        {
            var range = DataManager.getRenderLayerRange();
            boolean overlay = Configs.Visuals.ENABLE_SCHEMATIC_OVERLAY.getBooleanValue();
            boolean all = range.getLayerMode() == fi.dy.masa.malilib.util.LayerMode.ALL;
            return new Options(range.getAxis(), all ? Integer.MIN_VALUE : range.getMinLayerBoundary(),
                    all ? Integer.MAX_VALUE : range.getMaxLayerBoundary(), bottom, top,
                    Configs.Generic.LOAD_ENTIRE_SCHEMATICS.getBooleanValue(),
                    Configs.Visuals.RENDER_COLLIDING_SCHEMATIC_BLOCKS.getBooleanValue(),
                    overlay && Configs.Visuals.SCHEMATIC_OVERLAY_ENABLE_SIDES.getBooleanValue(),
                    overlay && Configs.Visuals.SCHEMATIC_OVERLAY_ENABLE_OUTLINES.getBooleanValue(),
                    Configs.Visuals.OVERLAY_REDUCED_INNER_SIDES.getBooleanValue() ||
                    Configs.Visuals.ENABLE_SCHEMATIC_OVERLAY_CULLING.getBooleanValue(),
                    Configs.Visuals.ENABLE_SCHEMATIC_FLUIDS.getBooleanValue(), BlockComparison.capture());
        }

        public boolean includes(int x, int y, int z)
        {
            int value = axis.choose(x, y, z);
            return y >= bottom && y < top && value >= min && value <= max;
        }
    }

    record Indices(byte[] bytes, int count, boolean wide)
    {
        static Indices of(IntArrayList indices, boolean wide)
        {
            var buffer = ByteBuffer.allocate(indices.size() * (wide ? 4 : 2)).order(ByteOrder.nativeOrder());
            if (wide) buffer.asIntBuffer().put(indices.elements(), 0, indices.size());
            else for (int i = 0; i < indices.size(); ++i) buffer.putShort((short) indices.getInt(i));
            return new Indices(buffer.array(), indices.size(), wide);
        }
    }

    // Full and incremental comparisons share exactly the same policy.
    private static final int SHOWN = 0x100, ENTITY = 0x200;
    record Patch(int cell, byte type) {}
    final Map<ChunkSectionLayer, Indices> blocks = new EnumMap<>(ChunkSectionLayer.class);
    BitSet shown;
    short[] entities;
    byte[] types;
    Patch[] patches;
    boolean updateBlocks;

    private static int compare(BlockState expected, BlockState actual, boolean loaded, Options options)
    {
        if (expected.is(Blocks.STRUCTURE_VOID)) return 0;
        int flags = 0;
        if (!expected.isAir() && (actual.isAir() || options.collide && expected != actual))
            flags = SHOWN | (expected.hasBlockEntity() ? ENTITY : 0);
        if ((options.allChunks || loaded) && (options.sides || options.outlines) &&
                (options.fluids || expected.getFluidState().isEmpty()))
            flags |= options.comparison.compare(expected, actual, true).getRenderPriority();
        return flags;
    }

    /** Null means a schematic write overlapped this pass. Retry without
     * applying any potentially inconsistent visibility or overlay data. */
    @javax.annotation.Nullable
    static Visibility compute(Projection layout, Projection.Region region, BlockPos origin,
                              ClientSnapshot client, Options options, Map<ChunkSectionLayer, short[]> owners,
                              boolean blank)
    {
        var result = new Visibility();
        result.shown = new BitSet(4096);
        var entities = new ShortArrayList();
        boolean valid = ProjectionComparisonService.scan(layout, region, origin, client, options, blank,
                (i, expected, actual, loaded) ->
                {
                    int flags = compare(expected, actual, loaded, options);
                    if ((flags & SHOWN) != 0) result.shown.set(i);
                    if ((flags & ENTITY) != 0) entities.add((short) i);
                    if ((byte) flags != 0)
                    {
                        if (result.types == null) result.types = new byte[4096];
                        result.types[i] = (byte) flags;
                    }
                });
        if (!valid) return null;
        result.entities = entities.toShortArray();
        result.selectBlocks(owners);
        return result;
    }

    static Visibility patch(Projection layout, Projection.Region region, BlockPos origin, Sample[] changes,
                            Options options, Map<ChunkSectionLayer, short[]> owners, BitSet previous, short[] entities)
    {
        var result = new Visibility();
        result.shown = previous == null ? new BitSet(4096) : (BitSet) previous.clone();
        if (previous == null) result.shown.set(0, 4096);
        var list = new ShortArrayList(entities);
        result.patches = new Patch[changes.length];
        for (int j = 0; j < changes.length; ++j)
        {
            int slot = j;
            ProjectionComparisonService.patch(layout, region, origin, changes[j], options, (i, expected, actual, loaded) ->
            {
                int flags = compare(expected, actual, loaded, options);
                result.patches[slot] = new Patch(i, (byte) flags);
                boolean show = (flags & SHOWN) != 0;
                if (result.shown.get(i) != show)
                {
                    result.shown.set(i, show);
                    result.updateBlocks = true;
                }
                if ((flags & ENTITY) != 0)
                {
                    if (!list.contains((short) i)) list.add((short) i);
                }
                else list.rem((short) i);
            });
        }
        result.entities = list.toShortArray();
        if (result.updateBlocks) result.selectBlocks(owners);
        return result;
    }

    private void selectBlocks(Map<ChunkSectionLayer, short[]> owners)
    {
        updateBlocks = true;
        owners.forEach((layer, cells) -> blocks.put(layer, select(cells, shown)));
    }

    static Indices select(short[] cells, BitSet shown)
    {
        int count = 0;
        for (short cell : cells) if (shown.get(cell)) ++count;
        if (count == 0 || count == cells.length) return new Indices(null, 6 * count, false);
        var list = new IntArrayList(6 * count);
        for (int i = 0; i < cells.length; ++i)
            if (shown.get(cells[i])) quad(list, 4 * i, 4 * i + 1, 4 * i + 2, 4 * i + 3);
        return Indices.of(list, cells.length > 16384);
    }

    private static void quad(IntArrayList list, int a, int b, int c, int d)
    {
        list.add(a); list.add(b); list.add(c);
        list.add(c); list.add(d); list.add(a);
    }
}
