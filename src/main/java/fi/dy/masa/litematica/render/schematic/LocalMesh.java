package fi.dy.masa.litematica.render.schematic;

import java.util.EnumMap;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.PrimitiveTopology;
import it.unimi.dsi.fastutil.shorts.ShortArrayList;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;

import fi.dy.masa.litematica.world.Projection;
import fi.dy.masa.litematica.world.WorldSchematic;

/** One tile in oriented region space. No world coordinates or client block
 * comparisons are involved in tessellation, even for fluids and random models. */
final class LocalMesh implements AutoCloseable
{
    record Style(boolean translucent, boolean inner, boolean fluids, boolean sliced) {}
    record Key(Projection.Geometry geometry, BlockPos offset, Style style) {}
    record Lighting(CardinalLighting cardinal, Biome biome, LevelLightEngine light)
    {
        static Lighting capture(WorldSchematic world, CardinalLighting cardinal)
        {
            return new Lighting(cardinal, world.getUncachedNoiseBiome(0, 0, 0).value(), world.getLightEngine());
        }
    }

    // Reuse one padded 16^3 tile per worker. Face culling, AO and fluids
    // repeatedly sample neighbours and must not contend on the source palette.
    private static final ThreadLocal<BlockState[]> SCRATCH = ThreadLocal.withInitial(() -> new BlockState[18 * 18 * 18]);

    private record View(Projection.Geometry geometry, Lighting light, BlockPos base, BlockState[] cells) implements BlockAndTintGetter
    {
        static View capture(Key key, Lighting light)
        {
            var g = key.geometry;
            var base = key.offset.offset(-1, -1, -1);
            var cells = SCRATCH.get();
            g.copyTile(base, 18, cells);
            return new View(g, light, base, cells);
        }

        @Override public BlockState getBlockState(BlockPos pos)
        {
            int x = pos.getX() - base.getX(), y = pos.getY() - base.getY(), z = pos.getZ() - base.getZ();
            BlockState state = (x | y | z) >= 0 && x < 18 && y < 18 && z < 18
                    ? cells[(y * 18 + z) * 18 + x] : geometry.state(pos.getX(), pos.getY(), pos.getZ());
            return state.is(Blocks.STRUCTURE_VOID) ? Projection.AIR : state;
        }

        @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
        @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
        @Override public int getMinY() { return 0; }
        @Override public int getHeight() { return geometry.size().getY(); }
        @Override public int getBrightness(LightLayer layer, BlockPos pos) { return 15; }
        @Override public LevelLightEngine getLightEngine() { return light.light; }
        @Override public CardinalLighting cardinalLighting() { return light.cardinal; }
        @Override public int getBlockTint(BlockPos pos, ColorResolver resolver)
        {
            return resolver.getColor(light.biome, pos.getX(), pos.getZ());
        }
    }

    // Own the worker stream. Iris can extend the shared vanilla BLOCK
    // format while the main thread is inside a level or shadow pass.
    private static final VertexFormat INPUT = VertexFormat.builder(0)
            .addAttribute("Position", DefaultVertexFormat.BLOCK.getElement("Position").format())
            .addAttribute("Color", DefaultVertexFormat.BLOCK.getElement("Color").format())
            .addAttribute("UV0", DefaultVertexFormat.BLOCK.getElement("UV0").format())
            .addAttribute("UV2", DefaultVertexFormat.BLOCK.getElement("UV2").format()).build();

    static final class Layer implements AutoCloseable
    {
        private final ByteBufferBuilder storage = new ByteBufferBuilder(4096);
        final BufferBuilder builder;
        final ShortArrayList owners = new ShortArrayList();
        MeshData mesh;

        Layer(ChunkSectionLayer ignored)
        {
            builder = new BufferBuilder(storage, PrimitiveTopology.QUADS, INPUT);
        }

        @Override public void close()
        {
            if (mesh != null) mesh.close();
            storage.close();
        }
    }

    final EnumMap<ChunkSectionLayer, Layer> layers = new EnumMap<>(ChunkSectionLayer.class);
    private short cell;
    private Layer fluidLayer;

    static LocalMesh build(Key key, Lighting lighting)
    {
        LocalMesh result = new LocalMesh();
        try
        {
            result.compile(key, lighting);
            return result;
        }
        catch (Throwable failure)
        {
            result.close();
            throw failure;
        }
    }

    private void compile(Key key, Lighting lighting)
    {
        View view = View.capture(key, lighting);
        var cache = BlockModelCacheSchematic.INSTANCE;
        var blocks = new BlockModelRendererSchematic();
        blocks.reload();
        blocks.toggleCulling(!key.style.sliced && !key.style.inner);
        var fluids = new FluidModelRendererSchematic(cache.fluidStateModelSet());
        fluids.setInner(key.style.inner || key.style.sliced);
        IBlockOutputSchematic output = (x, y, z, quad, instance) ->
        {
            var type = key.style.translucent ? ChunkSectionLayer.TRANSLUCENT : quad.materialInfo().layer();
            var layer = layers.computeIfAbsent(type, Layer::new);
            layer.owners.add(cell);
            layer.builder.putBlockBakedQuad(x, y, z, quad, instance);
        };
        FluidRenderer.Output fluidOutput = type ->
        {
            fluidLayer = layers.computeIfAbsent(type, Layer::new);
            return fluidLayer.builder;
        };
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockPos size = key.geometry.size();
        BlockPos start = key.offset;
        for (int y = 0; y < 16 && y + start.getY() < size.getY(); y++)
            for (int z = 0; z < 16 && z + start.getZ() < size.getZ(); z++)
                for (int x = 0; x < 16 && x + start.getX() < size.getX(); x++)
                {
                    pos.set(start.getX() + x, start.getY() + y, start.getZ() + z);
                    var state = view.getBlockState(pos);
                    if (state.isAir()) continue;
                    cell = (short) (x | z << 4 | y << 8);
                    if (key.style.fluids && !state.getFluidState().isEmpty())
                    {
                        int before = fluids.vertices();
                        fluids.tesselate(view, pos, fluidOutput, state, state.getFluidState());
                        for (int i = before; i < fluids.vertices(); i += 4) fluidLayer.owners.add(cell);
                    }
                    if (state.getRenderShape() == RenderShape.MODEL)
                    {
                        var model = cache.blockStateModelSet().get(state);
                        if (model != null)
                            blocks.tessellateBlock(view, state, pos, new Vec3(x, y, z), model, state.getSeed(pos), output);
                    }
                }
        for (Layer layer : layers.values())
        {
            layer.mesh = layer.builder.build();
            if (layer.mesh != null && layer.mesh.drawState().vertexCount() != layer.owners.size() * 4)
                throw new IllegalStateException("Invalid projected quad count");
        }
    }

    @Override public void close() { layers.values().forEach(Layer::close); }
}
