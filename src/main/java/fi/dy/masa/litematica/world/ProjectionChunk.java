package fi.dy.masa.litematica.world;

import net.minecraft.core.BlockPos;
import net.minecraft.world.Container;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.FluidState;

import fi.dy.masa.litematica.Litematica;
import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.malilib.util.nbt.NbtView;

/** Point reads never populate section palettes. Legacy section access materializes
 * only the requested section in this bounded adapter, never in the projection. */
final class ProjectionChunk extends ChunkSchematic
{
    private final WorldSchematic world;
    private final java.util.BitSet materialized = new java.util.BitSet();

    ProjectionChunk(WorldSchematic world, ChunkPos pos)
    {
        super(world, pos);
        this.world = world;
        setState(isEmpty() ? ChunkSchematicState.EMPTY : ChunkSchematicState.FILLED);
    }

    @Override public boolean isEmpty()
    {
        return world == null || !world.projection().touches(getPos().x(), getPos().z());
    }

    @Override public BlockState getBlockState(BlockPos pos) { return world.getBlockState(pos); }
    @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
    @Override public FluidState getFluidState(int x, int y, int z) { return getFluidState(new BlockPos(x, y, z)); }

    @Override public BlockState setBlockState(BlockPos pos, BlockState state, int flags)
    {
        BlockState previous = getBlockState(pos);
        if (previous == state || world.isOutsideBuildHeight(pos)) return null;
        Projection current = world.projection();
        Projection updated = current.withBlock(pos, state);
        if (updated == current) return null;
        world.updateProjectionView(updated);
        this.materialized.clear(world.getSectionIndex(pos.getY()));
        this.blockEntities.remove(pos);
        return previous;
    }

    @Override public LevelChunkSection getSection(int index)
    {
        LevelChunkSection section = super.getSections()[index];
        if (world != null && !materialized.get(index))
        {
            int base = world.getSectionYFromSectionIndex(index) << 4;
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            for (int y = 0; y < 16; ++y)
                for (int z = 0; z < 16; ++z)
                    for (int x = 0; x < 16; ++x)
                    {
                        BlockState state = getBlockState(pos.set(getPos().getMinBlockX() + x, base + y, getPos().getMinBlockZ() + z));
                        if (!state.isAir() || !section.hasOnlyAir()) section.setBlockState(x, y, z, state, false);
                    }
            materialized.set(index);
        }
        return section;
    }

    @Override public LevelChunkSection[] getSections()
    {
        var sections = super.getSections();
        if (world != null) for (int i = 0; i < sections.length; ++i) getSection(i);
        return sections;
    }

    @Override public BlockEntity getBlockEntity(BlockPos pos) { return getBlockEntity(pos, EntityCreationType.CHECK); }

    @Override public BlockEntity getBlockEntity(BlockPos pos, EntityCreationType type)
    {
        BlockEntity cached = blockEntities.get(pos);
        if (cached != null || !getBlockState(pos).hasBlockEntity()) return cached;
        BlockEntity te = createBlockEntity(pos.immutable());
        if (te == null) return null;
        var owner = world.projection().owner(pos.getX(), pos.getY(), pos.getZ());
        var data = owner == null ? null : owner.tag(pos);
        setBlockEntity(te);
        if (data != null)
        {
            var tag = data.copy();
            tag.putInt("x", pos.getX());
            tag.putInt("y", pos.getY());
            tag.putInt("z", pos.getZ());
            boolean ignore = Configs.Generic.PASTE_IGNORE_INVENTORY.getBooleanValue();
            if (ignore) tag.remove("Items");
            try
            {
                te.loadWithComponents(NbtView.getReader(tag, world.registryAccess()).getReader());
                if (ignore && te instanceof Container container) container.clearContent();
            }
            catch (RuntimeException e)
            {
                Litematica.LOGGER.warn("Could not read projected block entity at {}", pos, e);
            }
        }
        return te;
    }
}
