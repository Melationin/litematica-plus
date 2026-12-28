package fi.dy.masa.litematica.util;


import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import fi.dy.masa.malilib.interfaces.IRangeChangeListener;
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacementManager;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;

public class SchematicWorldRefresher implements IRangeChangeListener
{
    public static final SchematicWorldRefresher INSTANCE = new SchematicWorldRefresher();

    private final Minecraft mc = Minecraft.getInstance();

    @Override
    public void updateAll()
    {
        DataManager.getSchematicPlacementManager().setVisibleSubChunksNeedsUpdate();
    }

    @Override
    public void updateBetweenX(int minX, int maxX) { updateAll(); }

    @Override
    public void updateBetweenY(int minY, int maxY) { updateAll(); }

    @Override
    public void updateBetweenZ(int minZ, int maxZ) { updateAll(); }

    public void markSchematicChunksForRenderUpdate(int chunkX, int chunkZ)
    {
        WorldSchematic world = SchematicWorldHandler.getSchematicWorld();
        SchematicPlacementManager manager = DataManager.getSchematicPlacementManager();

        if (world != null && this.mc.level != null)
        {
            if (world.getChunkSource().hasChunk(chunkX, chunkZ) &&
                manager.canHandleChunk(this.mc.level, chunkX, chunkZ))
            {
                world.scheduleChunkRenders(chunkX, chunkZ);
            }
        }
    }

    public void markSchematicChunkForRenderUpdate(BlockPos pos)
    {
        WorldSchematic world = SchematicWorldHandler.getSchematicWorld();
        if (world != null && this.mc.level != null && world.projection() != null &&
                world.projection().touches(pos.getX() >> 4, pos.getZ() >> 4))
        {
            world.scheduleBlockRender(pos);
        }
    }
}
