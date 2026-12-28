package fi.dy.masa.litematica.world;

import java.util.Iterator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import com.google.common.collect.ImmutableList;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.lighting.LevelLightEngine;

import fi.dy.masa.litematica.Litematica;
import fi.dy.masa.litematica.config.Configs;

public class ChunkManagerSchematic extends ChunkSource
{
    private final WorldSchematic world;
    private final ConcurrentHashMap<Long, ChunkSchematic> loadedChunks;
    private final ChunkSchematic blankChunk;
    // Temporary import worlds still use loadedChunks. The live world only retains
    // a small working set of adapters for callers that explicitly request chunks.
    private final com.google.common.cache.Cache<Long, ChunkSchematic> views =
            com.google.common.cache.CacheBuilder.newBuilder().maximumSize(32).build();

    private int projectedCount = -1;

    void clearViews()
    {
        views.invalidateAll();
        projectedCount = -1;
    }

    private ChunkSchematic view(int x, int z)
    {
        return views.asMap().computeIfAbsent(ChunkPos.pack(x, z), key -> new ProjectionChunk(world, new ChunkPos(x, z)));
    }
    private final LevelLightEngine lightingProvider;
    private final FakeLightingProvider fakeLightingProvider;

    public ChunkManagerSchematic(WorldSchematic world)
    {
        this.world = world;
        this.loadedChunks = new ConcurrentHashMap<>();
        this.blankChunk = new ChunkSchematic(world, new ChunkPos(0, 0));
        this.blankChunk.setState(ChunkSchematicState.EMPTY);
        this.lightingProvider = new LevelLightEngine(this, true, world.dimensionType().hasSkyLight());
        this.fakeLightingProvider = new FakeLightingProvider(this);
    }

    @Override
    public @Nonnull WorldSchematic getLevel()
    {
        return this.world;
    }

    public void loadChunk(int chunkX, int chunkZ)
    {
        ChunkSchematic chunk = new ChunkSchematic(this.world, new ChunkPos(chunkX, chunkZ));
        chunk.setState(ChunkSchematicState.LOADED);
        this.loadedChunks.put(ChunkPos.pack(chunkX, chunkZ), chunk);
    }

    @Override
    public boolean hasChunk(int chunkX, int chunkZ)
    {
        if (world.projection() != null) return world.projection().touches(chunkX, chunkZ);
        return this.loadedChunks.containsKey(ChunkPos.pack(chunkX, chunkZ));
    }

    public ChunkSchematicState getChunkState(int chunkX, int chunkZ)
    {
        if (world.projection() != null)
            return hasChunk(chunkX, chunkZ) ? ChunkSchematicState.FILLED : ChunkSchematicState.UNLOADED;
        long key = ChunkPos.pack(chunkX, chunkZ);

        if (this.loadedChunks.containsKey(key))
        {
            return this.loadedChunks.get(key).getState();
        }
        else
        {
            return ChunkSchematicState.UNLOADED;
        }
    }

    public void setChunkState(int chunkX, int chunkZ, ChunkSchematicState state)
    {
        long key = ChunkPos.pack(chunkX, chunkZ);

        if (this.loadedChunks.containsKey(key))
        {
            this.loadedChunks.get(key).setState(state);
        }
    }

    @Override
    public @Nonnull String gatherStats()
    {
        return "Schematic Chunk Manager: " + this.getLoadedChunksCount();
    }

    @Override
    public int getLoadedChunksCount()
    {
        if (world.projection() == null) return loadedChunks.size();
        if (projectedCount < 0) projectedCount = world.projection().chunkCount();
        return projectedCount;
    }

    public ImmutableList<Long> getLoadedKeySet()
    {
        if (world.projection() != null) return getLoadedNonEmptyChunkPosSet().stream().map(ChunkPos::pack).collect(ImmutableList.toImmutableList());
        return ImmutableList.copyOf(this.loadedChunks.keySet());
    }

    public ImmutableList<ChunkSchematic> getLoadedValueSet()
    {
        if (world.projection() != null) return getLoadedNonEmptyChunkPosSet().stream().map(p -> view(p.x(), p.z())).collect(ImmutableList.toImmutableList());
        return ImmutableList.copyOf(this.loadedChunks.values());
    }

    public ImmutableList<ChunkPos> getLoadedNonEmptyChunkPosSet()
    {
        if (world.projection() != null)
        {
            var keys = new java.util.LinkedHashSet<ChunkPos>();
            for (var r : world.projection().regions())
                for (int x = r.min().getX() >> 4; x <= r.max().getX() >> 4; ++x)
                    for (int z = r.min().getZ() >> 4; z <= r.max().getZ() >> 4; ++z)
                        keys.add(new ChunkPos(x, z));
            return ImmutableList.copyOf(keys);
        }
        ImmutableList.Builder<ChunkPos> builder = ImmutableList.builder();

        this.loadedChunks.forEach(
                (key, chunk) ->
                {
                    if (!chunk.isEmpty())
                    {
                        builder.add(chunk.getPos());
                    }
                });

        return builder.build();
    }

    @Override
    public LevelChunk getChunk(int chunkX, int chunkZ, @Nonnull ChunkStatus status, boolean fallbackToEmpty)
    {
        if (world.projection() != null) return fallbackToEmpty ? view(chunkX, chunkZ) : getChunkIfExists(chunkX, chunkZ);
        ChunkSchematic chunk = this.getChunkForLighting(chunkX, chunkZ);
        return chunk == null && fallbackToEmpty ? this.blankChunk : chunk;
    }

    @Override
    public ChunkSchematic getChunkForLighting(int chunkX, int chunkZ)
    {
        if (world.projection() != null) return view(chunkX, chunkZ);
        ChunkSchematic chunk = this.loadedChunks.get(ChunkPos.pack(chunkX, chunkZ));
        return chunk == null ? this.blankChunk : chunk;
    }

    @Nullable
    public ChunkSchematic getChunkIfExists(int chunkX, int chunkZ)
    {
        if (world.projection() != null) return hasChunk(chunkX, chunkZ) ? view(chunkX, chunkZ) : null;
        return this.loadedChunks.get(ChunkPos.pack(chunkX, chunkZ));
    }

    public void unloadChunk(int chunkX, int chunkZ)
    {
        ChunkSchematic chunk = this.loadedChunks.remove(ChunkPos.pack(chunkX, chunkZ));

        if (chunk != null)
        {
            this.world.unloadEntitiesByChunk(chunkX, chunkZ);
            chunk.setState(ChunkSchematicState.UNLOADED);
        }
    }

    // Causes issues
    public boolean replaceChunk(int chunkX, int chunkZ,
                                             @Nonnull ChunkSchematic newChunk)
    {
        ChunkPos pos = new ChunkPos(chunkX, chunkZ);

        if (newChunk.getPos().equals(pos) == false)
        {
            Litematica.LOGGER.error("replaceChunk: Position of new Chunk is mismatched: '{}' != '{}' -- Please fix", pos.toString(), newChunk.getPos().toString());
            return false;
        }

        if (this.hasChunk(chunkX, chunkZ))
        {
            this.world.unloadEntitiesByChunk(chunkX, chunkZ);
            this.unloadChunk(chunkX, chunkZ);
        }

        if (!newChunk.getState().atLeast(ChunkSchematicState.LOADED))
        {
            newChunk.setState(ChunkSchematicState.LOADED);
        }

        this.loadedChunks.put(ChunkPos.pack(chunkX, chunkZ), newChunk);
        return true;
    }

    @Override
    public @Nonnull LevelLightEngine getLightEngine()
    {
        if (Configs.Visuals.ENABLE_SCHEMATIC_FAKE_LIGHTING.getBooleanValue())
        {
            return this.fakeLightingProvider;
        }

        return this.lightingProvider;
    }

    @Override
    public void tick(@Nonnull BooleanSupplier shouldKeepTicking, boolean tickChunks)
    {
        // NO-OP
    }

    public int getTileEntityCount()
    {
        if (world.projection() != null)
            return views.asMap().values().stream().mapToInt(ChunkSchematic::getTileEntityCount).sum();
        int count = 0;

        Iterator<ChunkSchematic> iter = this.loadedChunks.values().stream().iterator();

        while (iter.hasNext())
        {
            count += iter.next().getTileEntityCount();
        }

        return count;
    }
}
