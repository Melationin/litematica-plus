package fi.dy.masa.litematica.world;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;

import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.schematic.container.LitematicaBlockStateContainer;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.properties.ChestType;
import fi.dy.masa.litematica.schematic.placement.SubRegionPlacement.RequiredEnabled;
import fi.dy.masa.litematica.util.PositionUtils;
import fi.dy.masa.litematica.util.ReplaceBehavior;
import fi.dy.masa.malilib.util.position.IntBoundingBox;
import fi.dy.masa.malilib.util.data.tag.CompoundData;

/** A published layout. All transforms are captured before handing it to a worker. */
public record Projection(List<Region> regions, ReplaceBehavior replace)
{
    public static final Projection EMPTY = new Projection(List.of(), ReplaceBehavior.NONE);
    public static final BlockState AIR = Blocks.AIR.defaultBlockState();

    public static Projection capture(List<SchematicPlacement> placements)
    {
        List<Region> result = new ArrayList<>();
        for (SchematicPlacement placement : placements)
        {
            placement.getSubRegionBoxes(RequiredEnabled.PLACEMENT_ENABLED).forEach((name, box) ->
            {
                var container = placement.getSchematic().getSubRegionContainer(name);
                if (container == null) return;
                var sub = placement.getRelativeSubRegionPlacement(name);
                BlockPos min = PositionUtils.getMinCorner(box.getPos1(), box.getPos2());
                BlockPos max = PositionUtils.getMaxCorner(box.getPos1(), box.getPos2());
                BlockPos dx = PositionUtils.getTransformedPlacementPosition(new BlockPos(1, 0, 0), placement, sub);
                BlockPos dz = PositionUtils.getTransformedPlacementPosition(new BlockPos(0, 0, 1), placement, sub);
                var geometry = new Geometry(container, container.revision(), dx, dz, placement.getMirror(),
                        sub.getMirror(), placement.getRotation(), sub.getRotation(), max.subtract(min).offset(1, 1, 1), Map.of());
                result.add(new Region(placement, name, geometry, min, max,
                        placement.isRenderingEnabled() && sub.isRenderingEnabled(),
                        placement.getSchematic().getBlockEntityMapForRegion(name)));
            });
        }
        return new Projection(List.copyOf(result), (ReplaceBehavior) Configs.Generic.PLACEMENT_REPLACE_BEHAVIOR.getOptionListValue());
    }

    // Translation is deliberately absent from the cache key. Inverse of an orthogonal
    // signed permutation is its transpose, including for negative region extents.
    public record Geometry(LitematicaBlockStateContainer blocks, long revision, BlockPos dx, BlockPos dz,
                           Mirror main, Mirror sub, Rotation rotation, Rotation subRotation, BlockPos size,
                           Map<BlockPos, BlockState> overrides)
    {
        private int sourceX(int x, int z)
        {
            return source(x, z, dx, blocks.getSize().getX());
        }

        private int sourceZ(int x, int z)
        {
            return source(x, z, dz, blocks.getSize().getZ());
        }

        static int source(int x, int z, BlockPos axis, int length)
        {
            int value = x * axis.getX() + z * axis.getZ();
            return axis.getX() + axis.getZ() < 0 ? length - 1 + value : value;
        }

        public boolean direct()
        {
            return main == Mirror.NONE && sub == Mirror.NONE && rotation == Rotation.NONE &&
                    subRotation == Rotation.NONE && overrides.isEmpty();
        }

        /** Capture the padded mesh tile in YZX order. */
        public void copyTile(BlockPos base, int edge, BlockState[] target)
        {
            boolean direct = direct();
            int x0 = Math.max(0, base.getX()), x1 = Math.min(size.getX(), base.getX() + edge);
            int y0 = Math.max(0, base.getY()), y1 = Math.min(size.getY(), base.getY() + edge);
            int z0 = Math.max(0, base.getZ()), z1 = Math.min(size.getZ(), base.getZ() + edge);
            if (x1 - x0 != edge || y1 - y0 != edge || z1 - z0 != edge)
                java.util.Arrays.fill(target, AIR);
            if (x1 <= x0 || y1 <= y0 || z1 <= z0) return;
            for (int y = y0; y < y1; ++y)
            {
                int i = ((y - base.getY()) * edge + z0 - base.getZ()) * edge + x0 - base.getX();
                if (direct) blocks.copyPlane(x0, y, z0, target, i, edge, x1 - x0, z1 - z0);
                else for (int z = z0; z < z1; ++z, i += edge)
                    for (int x = x0; x < x1; ++x) target[i + x - x0] = state(x, y, z);
            }
        }

        public BlockState state(int x, int y, int z)
        {
            return state(x, y, z, null);
        }

        public BlockState state(int x, int y, int z, LitematicaBlockStateContainer.PackedRead read)
        {
            if (x < 0 || y < 0 || z < 0 || x >= size.getX() || y >= size.getY() || z >= size.getZ()) return AIR;
            if (!overrides.isEmpty())
            {
                var override = overrides.get(new BlockPos(x, y, z));
                if (override != null) return override;
            }
            int sx = sourceX(x, z), sz = sourceZ(x, z);
            BlockState state = read == null ? blocks.get(sx, y, sz) : read.state(read.index(sx, y, sz));
            if (state.isAir()) return state;
            if (main != Mirror.NONE) state = state.mirror(main);
            if (sub != Mirror.NONE)
            {
                Mirror mirror = sub;
                if (rotation == Rotation.CLOCKWISE_90 || rotation == Rotation.COUNTERCLOCKWISE_90)
                    mirror = sub == Mirror.FRONT_BACK ? Mirror.LEFT_RIGHT : Mirror.FRONT_BACK;
                state = state.mirror(mirror);
            }
            Rotation combined = rotation.getRotated(subRotation);
            return combined == Rotation.NONE ? state : state.rotate(combined);
        }
    }

    public record Region(SchematicPlacement placement, String name, Geometry geometry, BlockPos min, BlockPos max,
                         boolean visible, Map<BlockPos, CompoundData> tags)
    {
        public boolean touches(int cx, int cz)
        {
            return cx >= (min.getX() >> 4) && cx <= (max.getX() >> 4) &&
                   cz >= (min.getZ() >> 4) && cz <= (max.getZ() >> 4);
        }

        public IntBoundingBox clip(int cx, int cz)
        {
            return new IntBoundingBox(Math.max(cx << 4, min.getX()), min.getY(), Math.max(cz << 4, min.getZ()),
                    Math.min((cx << 4) + 15, max.getX()), max.getY(), Math.min((cz << 4) + 15, max.getZ()));
        }

        public boolean contains(int x, int y, int z)
        {
            return x >= min.getX() && y >= min.getY() && z >= min.getZ() &&
                   x <= max.getX() && y <= max.getY() && z <= max.getZ();
        }

        public BlockState state(int x, int y, int z)
        {
            return geometry.state(x - min.getX(), y - min.getY(), z - min.getZ());
        }

        public CompoundData tag(BlockPos pos)
        {
            if (tags == null || tags.isEmpty()) return null;
            int x = pos.getX() - min.getX(), z = pos.getZ() - min.getZ();
            BlockPos local = new BlockPos(geometry.sourceX(x, z), pos.getY() - min.getY(), geometry.sourceZ(x, z));
            if (geometry.overrides.containsKey(pos.subtract(min))) return null;
            if (geometry.main != Mirror.NONE && Configs.Generic.FIX_CHEST_MIRROR.getBooleanValue() &&
                    !Configs.Generic.PASTE_IGNORE_INVENTORY.getBooleanValue())
            {
                var state = geometry.blocks.get(local.getX(), local.getY(), local.getZ());
                if (state.is(Blocks.CHEST) && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE)
                {
                    var facing = state.getValue(ChestBlock.FACING);
                    var neighbor = local.relative(state.getValue(ChestBlock.TYPE) == ChestType.RIGHT
                            ? facing.getCounterClockWise() : facing.getClockWise());
                    if (tags.containsKey(neighbor)) local = neighbor;
                }
            }
            return tags.get(local);
        }
    }

    // Compatibility writes are ephemeral, just like writes to the old projected
    // world. Never mutate the shared schematic or another placement of it.
    public Projection withBlock(BlockPos pos, BlockState state)
    {
        Region r = owner(pos.getX(), pos.getY(), pos.getZ());
        if (r == null) return this;
        Geometry g = r.geometry;
        var edits = new java.util.HashMap<>(g.overrides);
        edits.put(pos.subtract(r.min).immutable(), state);
        Geometry updated = new Geometry(g.blocks, g.revision, g.dx, g.dz, g.main, g.sub, g.rotation,
                g.subRotation, g.size, Map.copyOf(edits));
        var list = new ArrayList<>(regions);
        list.set(list.indexOf(r), new Region(r.placement, r.name, updated, r.min, r.max, r.visible, r.tags));
        return new Projection(List.copyOf(list), replace);
    }

    public boolean touches(int cx, int cz)
    {
        for (Region r : regions) if (r.touches(cx, cz)) return true;
        return false;
    }

    /** Union area of the regions in chunk coordinates, without enumerating chunks. */
    public int chunkCount()
    {
        var boundaries = new java.util.TreeSet<Integer>();
        var sorted = new ArrayList<>(regions);
        sorted.sort(java.util.Comparator.comparingInt(r -> r.min.getZ()));
        for (Region r : sorted)
        {
            boundaries.add(r.min.getX() >> 4);
            boundaries.add((r.max.getX() >> 4) + 1);
        }
        int count = 0, previous = 0, depth = 0;
        for (int x : boundaries)
        {
            count += (x - previous) * depth;
            previous = x;
            depth = 0;
            int end = Integer.MIN_VALUE;
            for (Region r : sorted)
            {
                if (x < (r.min.getX() >> 4) || x > (r.max.getX() >> 4)) continue;
                int top = (r.max.getZ() >> 4) + 1;
                depth += Math.max(0, top - Math.max(end, r.min.getZ() >> 4));
                end = Math.max(end, top);
            }
        }
        return count;
    }

    public Region owner(int x, int y, int z)
    {
        Region owner = null;
        for (Region r : regions)
        {
            if (!r.contains(x, y, z)) continue;
            BlockState state = r.state(x, y, z);
            if (state.is(Blocks.STRUCTURE_VOID)) continue;
            if (!state.isAir() || replace != ReplaceBehavior.WITH_NON_AIR || owner == null) owner = r;
            if (!state.isAir() && replace == ReplaceBehavior.NONE) break;
        }
        return owner;
    }

    public BlockState state(int x, int y, int z)
    {
        if (regions.size() == 1)
        {
            var state = regions.getFirst().state(x, y, z);
            return state.is(Blocks.STRUCTURE_VOID) ? AIR : state;
        }
        Region r = owner(x, y, z);
        return r == null ? AIR : r.state(x, y, z);
    }
}
