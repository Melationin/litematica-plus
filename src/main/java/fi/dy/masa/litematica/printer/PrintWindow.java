package fi.dy.masa.litematica.printer;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import fi.dy.masa.litematica.world.ClientSnapshot;
import fi.dy.masa.litematica.world.Projection;
import fi.dy.masa.litematica.world.ProjectionComparisonService;
import fi.dy.masa.litematica.world.ProjectionComparisonService.Sample;

/** Immutable comparison result for one loaded world section. */
final class PrintWindow implements ProjectionComparisonService.Range
{
    record Target(BlockPos pos, BlockState state, double score) {}

    final BlockPos origin;
    final Projection layout;
    private final BitSet missing = new BitSet(4096);

    PrintWindow(Projection layout, BlockPos origin)
    {
        this.layout = layout;
        this.origin = origin;
    }

    @Override public boolean includes(int x, int y, int z)
    {
        return ((x - origin.getX()) | (y - origin.getY()) | (z - origin.getZ())) >>> 4 == 0;
    }

    @Override public boolean intersectsRow(int x, int y, int z, int width) { return includes(x, y, z); }

    int cell(BlockPos p)
    {
        return (p.getX() - origin.getX()) | (p.getZ() - origin.getZ()) << 4 | (p.getY() - origin.getY()) << 8;
    }

    BlockPos position(int i) { return origin.offset(i & 15, i >> 8, i >> 4 & 15); }

    private void update(int i, BlockState expected, BlockState actual, boolean loaded)
    {
        missing.set(i, loaded && actual.isAir() && !expected.isAir() && PlacementRule.supported(expected));
    }

    java.util.Map<Item, Integer> materialCounts()
    {
        var result = new java.util.IdentityHashMap<Item, Integer>();
        for (int i = missing.nextSetBit(0); i >= 0; i = missing.nextSetBit(i + 1))
        {
            var p = position(i);
            var state = layout.state(p.getX(), p.getY(), p.getZ());
            if (!state.isAir() && PlacementRule.supported(state))
                result.merge(state.getBlock().asItem(), 1, Integer::sum);
        }
        return result;
    }

    BitSet copyMissing() { return (BitSet) missing.clone(); }

    boolean isEmpty() { return missing.isEmpty(); }

    // Run on the comparison worker. Overlapping regions share one scan per section.
    static List<BlockPos> sections(Projection layout, ChunkPos[] loaded, int bottom, int top, Vec3 eye, double reach)
    {
        var result = new ArrayList<BlockPos>();
        var heights = new BitSet();
        for (var column : loaded)
        {
            int x = column.getMinBlockX(), z = column.getMinBlockZ();
            double dx = Math.max(0, Math.abs(x + 8 - eye.x) - 7.5);
            double dz = Math.max(0, Math.abs(z + 8 - eye.z) - 7.5);
            if (dx * dx + dz * dz > reach * reach) continue;
            heights.clear();
            for (var region : layout.regions())
            {
                var min = region.min();
                var max = region.max();
                if (max.getX() < x || max.getZ() < z || min.getX() > x + 15 || min.getZ() > z + 15) continue;
                int low = Math.max(bottom, min.getY() >> 4);
                int high = Math.min(top, max.getY() >> 4);
                if (low <= high) heights.set(low - bottom, high - bottom + 1);
            }
            for (int i = heights.nextSetBit(0); i >= 0; i = heights.nextSetBit(i + 1))
            {
                int y = (bottom + i) << 4;
                double dy = Math.max(0, Math.abs(y + 8 - eye.y) - 7.5);
                if (dx * dx + dy * dy + dz * dz <= reach * reach) result.add(new BlockPos(x, y, z));
            }
        }
        result.sort(Comparator.comparingDouble(p -> nearestDistanceSquared(p, eye)));
        return result;
    }

    static double nearestDistanceSquared(BlockPos origin, Vec3 eye)
    {
        double dx = Math.max(0, Math.abs(origin.getX() + 8 - eye.x) - 7.5);
        double dy = Math.max(0, Math.abs(origin.getY() + 8 - eye.y) - 7.5);
        double dz = Math.max(0, Math.abs(origin.getZ() + 8 - eye.z) - 7.5);
        return dx * dx + dy * dy + dz * dz;
    }

    PrintWindow scan(ClientSnapshot snapshot)
    {
        var end = origin.offset(15, 15, 15);
        for (var region : layout.regions())
        {
            var min = region.min();
            var max = region.max();
            if (max.getX() < origin.getX() || max.getY() < origin.getY() || max.getZ() < origin.getZ() ||
                    min.getX() > end.getX() || min.getY() > end.getY() || min.getZ() > end.getZ()) continue;
            var base = new BlockPos(Math.max(min.getX(), origin.getX()), Math.max(min.getY(), origin.getY()),
                    Math.max(min.getZ(), origin.getZ()));
            int offset = cell(base);
            if (!ProjectionComparisonService.scan(layout, region, base, snapshot, this, false,
                    (i, expected, actual, loaded) -> update(offset + i, expected, actual, loaded))) return null;
        }
        return this;
    }

    PrintWindow patch(Sample[] samples, BitSet occupied)
    {
        if (samples.length == 0 && occupied.isEmpty()) return this;
        var next = new PrintWindow(layout, origin);
        next.missing.or(missing);
        next.missing.andNot(occupied);
        for (var change : samples)
        {
            var p = position(change.cell());
            var owner = layout.owner(p.getX(), p.getY(), p.getZ());
            if (owner == null) next.missing.clear(change.cell());
            else ProjectionComparisonService.patch(layout, owner, origin, change, this, next::update);
        }
        return next;
    }

    List<Target> rank(Vec3 eye, double reach, Item held, Direction.Axis axis, int low, int high)
    {
        var result = new ArrayList<Target>();
        for (int i = missing.nextSetBit(0); i >= 0; i = missing.nextSetBit(i + 1))
        {
            int x = origin.getX() + (i & 15), y = origin.getY() + (i >> 8), z = origin.getZ() + (i >> 4 & 15);
            double d = eye.distanceToSqr(x + 0.5, y + 0.5, z + 0.5);
            if (d > reach * reach) continue;
            int coordinate = axis.choose(x, y, z);
            if (coordinate < low || coordinate > high) continue;
            var state = layout.state(x, y, z);
            double cost = d + (state.getBlock().asItem() == held ? 0 : 4) + (y - eye.y) * 0.5;
            result.add(new Target(new BlockPos(x, y, z), state, cost));
        }
        result.sort(Comparator.comparingDouble(Target::score));
        // Preserve distance order within a material and start with the held
        // material. Other materials follow in order of their closest target.
        var groups = new java.util.LinkedHashMap<Item, List<Target>>();
        groups.put(held, new ArrayList<>());
        for (var target : result)
            groups.computeIfAbsent(target.state().getBlock().asItem(), ignored -> new ArrayList<>()).add(target);
        result.clear();
        for (var group : groups.values()) result.addAll(group);
        return result;
    }
}
