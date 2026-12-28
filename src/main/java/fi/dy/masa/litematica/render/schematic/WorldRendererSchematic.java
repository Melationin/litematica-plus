package fi.dy.masa.litematica.render.schematic;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;
import org.apache.logging.log4j.Logger;
import org.joml.*;

import com.mojang.blaze3d.IndexType;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.IndexType;
import net.minecraft.SharedConstants;
import net.minecraft.client.Camera;
import net.minecraft.client.CameraType;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.ClientMannequin;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.renderer.DynamicUniforms;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.fog.FogRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.util.debug.DebugValueAccess;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.entity.Avatar;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.AgeableWaterCreature;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.animal.fish.Cod;
import net.minecraft.world.entity.animal.fish.Salmon;
import net.minecraft.world.entity.animal.fish.TropicalFish;
import net.minecraft.world.entity.animal.frog.Tadpole;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.Vec3;

import fi.dy.masa.malilib.compat.iris.IrisCompat;
import fi.dy.masa.malilib.gui.Message;
import fi.dy.masa.malilib.render.RenderUtils;
import fi.dy.masa.malilib.render.uniform.ChunkFixUniform;
import fi.dy.masa.malilib.util.EntityUtils;
import fi.dy.masa.malilib.util.InfoUtils;
import fi.dy.masa.malilib.util.MathUtils;
import fi.dy.masa.malilib.util.position.LayerRange;
import fi.dy.masa.litematica.Litematica;
import fi.dy.masa.litematica.Reference;
import fi.dy.masa.litematica.compat.iris.IrisRenderingFix;
import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.config.Hotkeys;
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.mixin.entity.IMixinEntity;
import fi.dy.masa.litematica.render.IWorldSchematicRenderer;
import fi.dy.masa.litematica.util.invoker.IAvatarInvoker;
import fi.dy.masa.litematica.util.invoker.IEntityHitboxDebugRendererInvoker;
import fi.dy.masa.litematica.util.invoker.IEntityInvoker;
import fi.dy.masa.litematica.util.invoker.IEntityRendererInvoker;
import fi.dy.masa.litematica.world.ChunkSchematic;
import fi.dy.masa.litematica.world.ChunkSchematicState;
import fi.dy.masa.litematica.world.WorldSchematic;

public class WorldRendererSchematic implements IWorldSchematicRenderer
{
    private static final Logger LOGGER = Litematica.LOGGER;
    private final Minecraft mc;
    private final ProjectionRenderer projection = new ProjectionRenderer();
    private ChunkRenderGpuDispatcher compatibilityDispatcher;
    private SchematicRenderState schematicRenderState;
    private WorldSchematic world;
    private GpuSampler gpuSampler;
    private ProfilerFiller profiler;
    private final ConcurrentHashMap<Vec3, UUID> plusRenderedEntities;
    private int renderEntitiesStartupCounter;
    private int countEntitiesTotal;
    private int countEntitiesRendered;
    private int countEntitiesHidden;

    private boolean shouldDraw;

    public WorldRendererSchematic(Minecraft mc)
    {
        this.mc = mc;
        this.plusRenderedEntities = new ConcurrentHashMap<>();
        this.schematicRenderState = this.getSchematicRenderState();
    }

    @Override
    public void markNeedsUpdate() { projection.invalidate(); }

    @Override
    public boolean hasWorld()
    {
        return this.world != null;
    }

    @Override
    public String getDebugInfoRenders()
    {
        return projection.stats();
    }

    @Override
    public String getDebugInfoEntities()
    {
		return String.format("E: %02d/%02d, B: %02d", this.countEntitiesRendered, this.countEntitiesTotal, this.countEntitiesHidden);
    }

    @Override
    public ProfilerFiller getProfiler()
    {
        if (this.profiler == null)
        {
            this.profiler = Profiler.get();
            this.profiler.startTick();
        }

        return this.profiler;
    }

    @Override
    @Nullable
    public ChunkRenderGpuDispatcher getChunkRendererGpuDispatcher()
    {
        if (world != null && compatibilityDispatcher == null)
            compatibilityDispatcher = new ChunkRenderGpuDispatcher(world, this);
        return compatibilityDispatcher;
    }

    @Override
    public BlockEntityRenderDispatcher getBlockEntityRenderer()
    {
        return BlockModelCacheSchematic.INSTANCE.blockEntityRenderer();
    }

//    @Override
//    public FluidModelRendererSchematic getFluidRenderer()
//    {
//        return BlockModelCacheSchematic.INSTANCE.fluidRenderer();
//    }

    @Override
    public EntityRenderDispatcher getEntityRenderer()
    {
        return BlockModelCacheSchematic.INSTANCE.entityRenderer();
    }

    @Override
    public FogRenderer getFogRenderer()
    {
        return BlockModelCacheSchematic.INSTANCE.fogRenderer();
    }

    @Override
    public SchematicRenderState getSchematicRenderState()
    {
        if (this.schematicRenderState == null)
        {
            this.schematicRenderState = new SchematicRenderState();
        }

        return this.schematicRenderState;
    }

    @Override
	public <T extends Comparable<T>> BlockState getFallbackState(BlockState origState)
	{
		Collection<Property<?>> props = origState.getProperties();
		Block block = origState.getBlock();

		if (FallbackBlocks.BLOCK_TO_ID.containsKey(block))
		{
			Identifier id = FallbackBlocks.BLOCK_TO_ID.get(block);

			LOGGER.warn("getFallbackState: Invalid Block State/Block Model for block [{}]; but we found a matching Litematica fallback block state that you can use.  Perhaps you have the Fusion mod installed?", origState.getBlock().getName().getString());
			BlockState newState = FallbackBlocks.ID_TO_STATE_MANAGER.get(id).any();

			for (Property<?> entry : props)
			{
				@SuppressWarnings("unchecked")
				Property<T> p = (Property<T>) entry;

				if (newState.hasProperty(p))
				{
					T value = origState.getValue(p);

					if (!newState.getValue(p).equals(value))
					{
						newState = newState.setValue(p, value);
					}
				}
			}

			Litematica.debugLog("Fallback Block State -- OLD: [{}] --> NEW: [{}]", origState.toString(), newState.toString());
			return newState;
		}

		return origState;
	}

    protected GpuBufferSlice getEmptyFogBuffer()
    {
        return this.getFogRenderer().getBuffer(FogRenderer.FogMode.NONE);
    }

    @Override
    public void setWorldAndLoadRenderers(@Nullable WorldSchematic worldSchematic)
    {
        projection.close();
        if (compatibilityDispatcher != null)
        {
            compatibilityDispatcher.destroy();
            compatibilityDispatcher = null;
        }
        this.world = worldSchematic;
        this.shouldDraw = false;
        this.clearWorldRenderStates();
        if (worldSchematic != null) loadRenderers(this.profiler);
        else
        {
            this.profiler = null;
            this.getSchematicRenderState().clearChunkFixUniform();
            this.closeGpuSampler();
        }
    }

    @Override
    public void loadRenderers(@Nullable ProfilerFiller profiler)
    {
        if (!hasWorld()) return;
        BlockModelCacheSchematic.INSTANCE.onLoadRenderers();
        projection.invalidate();
        renderEntitiesStartupCounter = 2;
    }

    @Override
    public void setupTerrain(Camera camera, Frustum frustum, int frameCount, boolean playerSpectator, ProfilerFiller profiler)
    {
        this.profiler = profiler;
        this.shouldDraw = false;
        this.clearWorldRenderStates();
        profiler.push("projection");
        try { projection.prepare(mc, world, camera.position(), frustum); }
        finally { profiler.pop(); }
    }

    @Override
    public void updateChunks(long finishTimeNano, ProfilerFiller profiler)
    {
        // Upload only during setupTerrain, before this frame captures any GPU slices.
    }

    @Override
    public void uploadRemainingBuffers(long finishTimeNano, DeltaTracker deltaTracker,
                                       double cameraX, double cameraY, double cameraZ,
                                       ProfilerFiller profiler)
    {
        this.profiler = profiler;
    }

    @Override
    public int prepareBlockLayers(Matrix4fc matrix4fc,
                                   double cameraX, double cameraY, double cameraZ,
                                   ProfilerFiller profiler)
    {
//        LOGGER.warn("[WorldRenderer] prepareBlockLayers()");
        this.profiler = profiler;
//        RenderSystem.assertOnRenderThread();
        profiler.push("layer_multi_phase");

	    List<DynamicUniforms.Transform> transformValues = new ArrayList<>();
        var compact = new EnumMap<ChunkSectionLayer, java.util.BitSet>(ChunkSectionLayer.class);
        EnumMap<ChunkSectionLayer, List<RenderPass.Draw<GpuBufferSlice[]>>> renderMap = new EnumMap<>(ChunkSectionLayer.class);

        for (ChunkSectionLayer layer : ChunkSectionLayer.values())
        {
            renderMap.put(layer, new ArrayList<>());
            compact.put(layer, new java.util.BitSet());
        }

        profiler.popPush("layer_setup");

        int startIndex = 0;
        int stopIndex = projection.visible.size();
        int increment = 1;
        int indexCount = 0;
        int count = 0;
        boolean renderAsTranslucent = Configs.Visuals.RENDER_BLOCKS_AS_TRANSLUCENT.getBooleanValue();
        boolean renderCollidingBlocks = Configs.Visuals.RENDER_COLLIDING_SCHEMATIC_BLOCKS.getBooleanValue();
        @SuppressWarnings("deprecation")
	    GpuTextureView blockAtlas = this.mc.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView();
		int atlasWidth = blockAtlas.getWidth(0);        // todo 4096
	    int atlasHeight = blockAtlas.getHeight(0);      // todo 2048
        Vector4f colorMod = new Vector4f(1.0F, 1.0F, 1.0F, 1.0F);
	    Matrix4f texMatrix = new Matrix4f();

//        if (IrisCompat.isShaderActive())
//        {
//            Litematica.LOGGER.error("[WorldRenderer] prepareBlockLayers() -- atlasWidth: [{}], atlasHeight: [{}]", atlasWidth, atlasHeight);
//        }

        if (renderAsTranslucent)
        {
            colorMod = new Vector4f(1.0F, 1.0F, 1.0F, (float) Configs.Visuals.GHOST_BLOCK_ALPHA.getDoubleValue());
        }

        boolean startedDrawing = false;

        profiler.popPush("layer_iteration");
        this.profiler = profiler;

        for (int i = startIndex; i != stopIndex; i += increment)
        {
            var tile = projection.visible.get(i);
            BlockPos chunkOrigin = tile.origin;
            for (ChunkSectionLayer layer : ChunkSectionLayer.values())
            {
                ChunkRenderGpuBuffers buffers = tile.buffer(layer);
                if (buffers != null && !buffers.isClosed())
                {
                    GpuBuffer indexBuffer;
                    IndexType indexType;

                    if (buffers.getIndexBuffer() == null)
                    {
                        if (buffers.getIndexCount() > indexCount)
                        {
                            indexCount = buffers.getIndexCount();
                        }

                        indexBuffer = null;
                        indexType = null;
                    }
                    else
                    {
                        indexBuffer = buffers.getIndexBuffer();
                        indexType = buffers.getIndexType();
                    }

                    int pos = transformValues.size();


                    Matrix4f palette = tile.palette(layer);
                    if (palette != null) compact.get(layer).set(renderMap.get(layer).size());
                    transformValues.add(new DynamicUniforms.Transform(
                            matrix4fc,
                            colorMod,
                            new Vector3f((float) (chunkOrigin.getX() - cameraX), (float) (chunkOrigin.getY() - cameraY), (float) (chunkOrigin.getZ() - cameraZ)),
                            palette == null ? texMatrix : palette
                    ));

                    renderMap.get(layer).add(
                            new RenderPass.Draw<>(
                                     0,
                                     buffers.getVertexBuffer(),
                                     indexBuffer, indexType,
                                     0,
                                     buffers.getIndexCount(),
                                     0,
                                     (slices, uploader) ->
                                             uploader.upload("DynamicTransforms", ((GpuBufferSlice[]) slices)[pos])
                             ));

                    startedDrawing = true;
                    ++count;
                }
            }
        }

        if (startedDrawing)
        {
            profiler.popPush("fill_uniforms");
            this.getSchematicRenderState().chunkFixUniform.updateBuffer(atlasWidth, atlasHeight, 1.0f);
            GpuBufferSlice[] transformSlices = RenderSystem.getDynamicUniforms()
                                                           .writeTransforms(
                                                                   transformValues.toArray(new DynamicUniforms.Transform[0])
                                                           );

            profiler.popPush("fill_batch_draw");
            this.getSchematicRenderState().batchDraw = new ChunkRenderBatchDraw(blockAtlas, renderMap, compact,
                                                      renderCollidingBlocks, renderAsTranslucent, indexCount,
                                                      transformSlices,
                                                      this.getSchematicRenderState().chunkFixUniform.getCurrentBufferSlice()
            );
            this.shouldDraw = true;
        }

        profiler.pop();     // layer+ X

        return count;
    }

    @Override
    public void drawBlockLayerGroup(ChunkSectionLayerGroup group, @Nullable GpuSampler sampler)
    {
//        LOGGER.warn("[WorldRenderer] drawBlockLayerGroup() [{}]", group.label());
        if (this.getSchematicRenderState().hasBatchDraw() && this.shouldDraw)
        {
            this.profiler.push(Reference.MOD_ID + "_batch_draw_" + group.label());

            var previousFog = RenderSystem.getShaderFog();
            try
            {
                RenderSystem.setShaderFog(this.getEmptyFogBuffer());
                projection.backend.drawTerrain(this.getSchematicRenderState().getBatchDraw(), group, this.getGpuSampler(), this.profiler);
            }
            finally
            {
                RenderSystem.setShaderFog(previousFog);
                this.profiler.pop();
            }
        }
    }

//    private void dumpSampler(@Nullable GpuSampler sampler)
//    {
//        System.out.print ("GpuSampler Dump -->\n");
//        if (sampler == null)
//        {
//            System.out.print ("  NULL!!!\n");
//            System.out.print ("GpuSampler END\n");
//            return;
//        }
//
//        System.out.printf("  AddressModeU: [%s]\n", sampler.getAddressModeU().name());
//        System.out.printf("  AddressModeV: [%s]\n", sampler.getAddressModeV().name());
//        System.out.printf("  FilterMode-Min: [%s]\n", sampler.getMinFilter().name());
//        System.out.printf("  FilterMode-Mag: [%s]\n", sampler.getMagFilter().name());
//        System.out.printf("  MaxAnisotropy: [%d]\n", sampler.getMaxAnisotropy());
//        System.out.printf("  MaxLod: [%f]\n", sampler.getMaxLod().orElse(-1.0F));
//        System.out.print ("GpuSampler END\n");
//    }

    @Override
    public ChunkFixUniform getChunkFixUniform()
    {
        return this.getSchematicRenderState().chunkFixUniform;
    }

    @Override
    public void clearChunkFixUniform()
    {
        this.getSchematicRenderState().clearChunkFixUniform();
    }

//    @Override
//    public LegacyTerrainFixUniform getLegacyTerrainFixUniform()
//    {
//        return this.getSchematicRenderState().legacyTerrainFix;
//    }
//
//    @Override
//    public void clearLegacyTerrainFixUniform()
//    {
//        this.getSchematicRenderState().clearLegacyTerrainFixUniform();
//    }

    @Override
	public void clearWorldRenderStates()
	{
		this.getSchematicRenderState().clear();
	}

    @Override
    @Nullable
    public GpuSampler getGpuSampler()
    {
        if (this.gpuSampler == null && RenderSystem.isOnRenderThread())
        {
            this.gpuSampler = RenderSystem.getDevice()
                                          .createSampler(AddressMode.CLAMP_TO_EDGE,
                                                         AddressMode.CLAMP_TO_EDGE,
                                                         FilterMode.LINEAR,
                                                         FilterMode.LINEAR,
                                                         1, OptionalDouble.empty()
                                          );
        }

        return this.gpuSampler;
    }

    @Override
    public void closeGpuSampler()
    {
        if (this.gpuSampler != null)
        {
            this.gpuSampler.close();
        }

        this.gpuSampler = null;
    }

    @Override
    public void renderEntityDebugHitboxes(IEntityHitboxDebugRendererInvoker invoker, double cameraX, double cameraY, double cameraZ, DebugValueAccess debugValueAccess, Frustum frustum, float ticks)
    {
        if (this.hasWorld())
        {
            for (Entity e : this.world.getEntities().getAll())
            {
                if (!e.isInvisible() &&
                    frustum.isVisible(e.getBoundingBox()) &&
                    (e != this.mc.getCameraEntity() || this.mc.options.getCameraType() != CameraType.FIRST_PERSON))
                {
                    float entityTicks = this.mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);
	                invoker.litematica$addEntityHitbox(e, entityTicks, false);

                    if (SharedConstants.DEBUG_SHOW_LOCAL_SERVER_ENTITY_HIT_BOXES)
                    {
                        // Shrug; because the schem world is basically the "server-side" also.
                        invoker.litematica$addEntityHitbox(e, entityTicks, true);
                    }
                }
            }
        }
    }

    @Override
	public void updateCameraState(Camera camera, float tickProgress, CameraRenderState cameraState)
	{
        this.getSchematicRenderState().cameraState.initialized = cameraState.initialized;
        this.getSchematicRenderState().cameraState.blockPos = cameraState.blockPos;
        this.getSchematicRenderState().cameraState.pos = cameraState.pos;
        this.getSchematicRenderState().cameraState.xRot = cameraState.xRot;
        this.getSchematicRenderState().cameraState.yRot = cameraState.yRot;
        this.getSchematicRenderState().cameraState.orientation = cameraState.orientation;
        this.getSchematicRenderState().cameraState.isPanoramicMode = cameraState.isPanoramicMode;
        this.getSchematicRenderState().cameraState.cullFrustum = cameraState.cullFrustum;
        this.getSchematicRenderState().cameraState.fogType = cameraState.fogType;
        this.getSchematicRenderState().cameraState.fogData = cameraState.fogData;
        this.getSchematicRenderState().cameraState.hudFov = cameraState.hudFov;
        this.getSchematicRenderState().cameraState.depthFar = cameraState.depthFar;
        this.getSchematicRenderState().cameraState.projectionMatrix = cameraState.projectionMatrix;
        this.getSchematicRenderState().cameraState.viewRotationMatrix = cameraState.viewRotationMatrix;
        this.getSchematicRenderState().cameraState.entityRenderState = cameraState.entityRenderState;
	}

    @Override
    public void scheduleTranslucentSorting(Vec3 cameraPos, ProfilerFiller profiler)
    {
        // Local tiles are sorted by camera distance in prepare().
    }

    @Override
    public void renderBlockOverlays(Camera camera, Matrix4fc viewProjection, ProfilerFiller profiler)
    {
        profiler.push("projection_overlay");
        try { projection.drawOverlay(camera.position(), viewProjection); }
        finally { profiler.pop(); }
    }

    @Override
    public boolean renderBlock(BlockModelRendererSchematic renderer, BlockAndTintGetter world, BlockState state, BlockPos pos, Vec3 offset, IBlockOutputSchematic output)
    {
        try
        {
            this.getProfiler().push("render_block");
            boolean result;
            BlockStateModel model = this.getModelForState(state);

            if (model != null)
            {
                result = renderer.tessellateBlock(world, state, pos, offset, model, state.getSeed(pos), output);
//                System.out.printf("renderBlock(): result [%s] (stateIn: %s)\n", result, state.toString());
            }
            else
            {
                result = false;
//                System.out.printf("renderBlock(): result [false] (stateIn: %s)\n", state.toString());
            }

            this.getProfiler().pop();
            return result;
        }
        catch (Throwable e)
        {
            LOGGER.error("renderBlock(): Exception rendering block at pos {} [{}]; {}", pos.toShortString(), state.toString(), e.getLocalizedMessage());
        }

        return false;
    }

    @Override
    public boolean renderFluid(FluidModelRendererSchematic renderer, BlockAndTintGetter world, BlockState blockState, FluidState fluidState, BlockPos pos, FluidRenderer.Output output, final float offsetY)
    {
        try
        {
            this.getProfiler().push("render_fluid");
            FluidModel model = BlockModelCacheSchematic.INSTANCE.fetchFluidModel(fluidState);   // Pre-Fetch

            if (model != null)
            {
                renderer.setYOffset(offsetY);
                renderer.tesselate(world, pos, output, blockState, fluidState);

                return true;
            }

            this.getProfiler().pop();
        }
        catch (Throwable e)
        {
            LOGGER.error("renderFluid(): Exception rendering fluid at pos {} [{}]; {}", pos.toShortString(), fluidState.toString(), e.getLocalizedMessage());
        }

        return false;
    }

    @Override
    @Nullable
    public BlockStateModel getModelForState(BlockState state)
    {
        return BlockModelCacheSchematic.INSTANCE.fetchBlockStateModel(state);
    }

    @Override
    public List<BlockStateModelPart> getModelParts(BlockPos pos, BlockState state, RandomSource rand)
    {
        List<BlockStateModelPart> parts = new ArrayList<>();
        BlockStateModel model = this.getModelForState(state);

        if (model != null)
        {
            model.collectParts(rand, parts);

            if (parts.isEmpty())
            {
                // Try Fallback Blocks first.
                model = this.getModelForState(this.getFallbackState(state));

                if (model != null)
                {
                    model.collectParts(rand, parts);
                }
            }

            if (parts.isEmpty())
            {
                model = this.getModelForState(state.getBlock().defaultBlockState());

                if (model != null)
                {
                    model.collectParts(rand, parts);
                }

                LOGGER.warn("getModelParts: Invalid Block Model for block at [{}] with state [{}]; Attempting to reset to default.", pos.toShortString(), state.toString());
            }
        }

        return parts;
    }

    @Override
    public void prepareEntities(Camera camera, Frustum frustum, LevelRenderState renderStates, DeltaTracker tickCounter, ProfilerFiller profiler)
    {
//        LOGGER.warn("[WorldRenderer] prepareEntities()");
        this.profiler = profiler;

        if (this.renderEntitiesStartupCounter > 0)
        {
            --this.renderEntitiesStartupCounter;
        }
        else
        {
            profiler.push("entities_prepare");

            double cameraX = camera.position().x;
            double cameraY = camera.position().y;
            double cameraZ = camera.position().z;

            this.getEntityRenderer().prepare(camera, this.mc.crosshairPickEntity);
            this.countEntitiesTotal = 0;
            this.countEntitiesRendered = 0;
            this.countEntitiesHidden = 0;
            this.countEntitiesTotal = this.world.getRegularEntityCount();
            this.plusRenderedEntities.clear();

            LayerRange layerRange = DataManager.getRenderLayerRange();

            profiler.popPush("entities_iterate");
            this.getSchematicRenderState().entityStates.clear();

            {
                var list = this.world.getEntities().getAll();
                for (Entity entityTmp : list)
                {
//                    LOGGER.error("[WorldRenderer] prepareEntities/iterate: Chunk: {}, Entity [{}/{}], CHK-Pos: [X: {}, Y: {}, Z: {}]",
//                                            chunkPos.toString(),
//                                            entityTmp.getName().getString(), entityTmp.getStringUUID(),
//                                            entityTmp.getX(),
//                                            entityTmp.getY(),
//                                            entityTmp.getZ()
//                    );

                    if (!DataManager.getSchematicPlacementManager().checkIfChunkShouldRender(entityTmp.chunkPosition())) continue;
                    if ((this.plusRenderedEntities.containsKey(entityTmp.position()) && this.plusRenderedEntities.get(entityTmp.position()).equals(entityTmp.getUUID())) ||
                        !layerRange.isPositionWithinRange(MathUtils.floor(entityTmp.getX()), MathUtils.floor(entityTmp.getY()), MathUtils.floor(entityTmp.getZ())))
                    {
//                        LOGGER.warn("[WorldRenderer] prepareEntities/iterate: Chunk: {}, Skipping POS {} / UUID [{}]", chunkPos.toString(), entityTmp.position(), entityTmp.getStringUUID());
                        continue;
                    }

	                float tickProgress = tickCounter.getGameTimeDeltaPartialTick(false);
                    boolean shouldRender;

                    if (entityTmp instanceof Avatar avatar)
                    {
                        if (avatar.getType().equals(EntityTypes.MANNEQUIN))
                        {
                            try
                            {
                                ClientMannequin cm = (ClientMannequin) avatar;
                                ((IAvatarInvoker) cm).litematica$tryUpdateSkin();
                                EntityRenderState state = ((IEntityRendererInvoker) this.getEntityRenderer()).litematica_getRenderStateNullSafe(cm, tickProgress);

                                if (state != null)
                                {
                                    shouldRender = ((IEntityRendererInvoker) this.getEntityRenderer()).litematica_shouldRender(cm, frustum, cameraX, cameraY, cameraZ);

                                    if (shouldRender)
                                    {
                                        this.getSchematicRenderState().entityStates.add(state);
                                        this.plusRenderedEntities.put(cm.position(), cm.getUUID());
                                        ++this.countEntitiesRendered;
                                    }
                                }
                            }
                            catch (Exception ex)
                            {
                                LOGGER.error("Exception rendering Mannequin [{}]; {}", avatar.getClass().getName(), ex.getLocalizedMessage());
                            }
                        }
                        else if (avatar.getType().equals(EntityTypes.PLAYER))
                        {
                            try
                            {
                                AbstractClientPlayer acp = (AbstractClientPlayer) avatar;
                                EntityRenderState state = ((IEntityRendererInvoker) this.getEntityRenderer()).litematica_getRenderStateNullSafe(acp, tickProgress);

                                if (state != null)
                                {
                                    shouldRender = ((IEntityRendererInvoker) this.getEntityRenderer()).litematica_shouldRender(acp, frustum, cameraX, cameraY, cameraZ);

                                    if (shouldRender)
                                    {
                                        this.getSchematicRenderState().entityStates.add(state);
                                        this.plusRenderedEntities.put(acp.position(), acp.getUUID());
                                        ++this.countEntitiesRendered;
                                    }
                                }
                            }
                            catch (Exception ex)
                            {
                                LOGGER.error("Exception rendering Player [{}]; {}", avatar.getClass().getName(), ex.getLocalizedMessage());
                            }
                        }

                        // Guess we can't (Or shouldn't) render Players
                        continue;
                    }
                    else if (entityTmp instanceof EnderDragon || entityTmp instanceof EnderDragonPart)
                    {
                        shouldRender = true;
                        // Still half broken.
                    }
                    else
                    {
                        shouldRender = ((IEntityRendererInvoker) this.getEntityRenderer()).litematica_shouldRender(entityTmp, frustum, cameraX, cameraY, cameraZ);
                    }

                    if (shouldRender)
                    {
//                        LOGGER.warn("[WorldRenderer] prepareEntities/shouldRender: Chunk: [{}], EntityPos [{}] // Adj. Pos: X [{}], Y [{}], Z [{}]",
//                                    pos.toShortString(), entityTmp.position().toString(),
//                                    entityTmp.getX(), entityTmp.getY(), entityTmp.getZ());

                        // Check for Salmon / Cod 'inWater' fix
                        // Because the entities might be following the ClientWorld State
                        if (entityTmp instanceof Salmon || entityTmp instanceof Cod ||
                            entityTmp instanceof Tadpole || entityTmp instanceof AbstractHorse ||
                            entityTmp instanceof TropicalFish || entityTmp instanceof AgeableWaterCreature)
                        {
                            BlockState state = this.world.getBlockState(entityTmp.blockPosition());
                            Fluid fluid = state.getFluidState() != null ? state.getFluidState().getType() : Fluids.EMPTY;

                            if ((fluid == Fluids.WATER || fluid == Fluids.FLOWING_WATER) &&
                                !((IMixinEntity) entityTmp).litematica_isTouchingWater())
                            {
                                ((IEntityInvoker) entityTmp).litematica$toggleTouchingWater(true);
                            }
                        }

						EntityRenderState state = this.getEntityRenderer().extractEntity(entityTmp, tickProgress);
						this.getSchematicRenderState().entityStates.add(state);

                        this.plusRenderedEntities.put(entityTmp.position(), entityTmp.getUUID());
                        ++this.countEntitiesRendered;
                    }
//                    else
//                    {
//                        LOGGER.warn("Skipping Entity at pos X: [{}], Y: [{}], Z: [{}] (Should Render = False)", entityTmp.getX(), entityTmp.getY(), entityTmp.getZ());
//                    }
                }
            }

            profiler.pop();
        }
    }

    @Override
	public void renderEntities(Camera camera, Frustum frustum, PoseStack matrices, LevelRenderState renderStates, SubmitNodeCollector queue, ProfilerFiller profiler)
	{
//        LOGGER.warn("[WorldRenderer] renderEntities()");
        if (this.getSchematicRenderState().entityStates.isEmpty())
        {
            return;
        }

		Vec3 pos = camera.position();
		double cameraX = pos.x();
		double cameraY = pos.y();
		double cameraZ = pos.z();

		profiler.push("render_entities");

		for (EntityRenderState state : this.getSchematicRenderState().entityStates)
		{
            if (state != null)      // This should never be NULL
            {
                this.getEntityRenderer().submit(state, this.getSchematicRenderState().cameraState, state.x - cameraX, state.y - cameraY, state.z - cameraZ, matrices, queue);
            }
		}

		profiler.pop();
	}

    @Override
	public void prepareBlockEntities(Camera camera, Frustum frustum, LevelRenderState renderStates, PoseStack matrices, float tickProgress, ProfilerFiller profiler)
    {
//        LOGGER.warn("[WorldRenderer] prepareBlockEntities()");
        this.profiler = profiler;
        profiler.push("block_entities_prepare");

        double cameraX = camera.position().x;
        double cameraY = camera.position().y;
        double cameraZ = camera.position().z;

        this.getBlockEntityRenderer().prepare(camera.position());
        LayerRange layerRange = DataManager.getRenderLayerRange();
        this.profiler = profiler;
        this.getSchematicRenderState().blockEntityStates.clear();

        profiler.popPush("block_entities_iteration");
        for (var tile : projection.visible)
        {
            if (!tile.filtered()) continue;
            for (short i : tile.entities)
            {
                BlockPos pos = tile.origin.offset(i & 15, i >> 8, i >> 4 & 15);
                if (!layerRange.isPositionWithinRange(pos.getX(), pos.getY(), pos.getZ())) continue;
                BlockEntity te = world.getBlockEntity(pos);
                if (te == null || getBlockEntityRenderer().getRenderer(te) == null) continue;
                matrices.pushPose();
                try
                {
                    matrices.translate(pos.getX() - cameraX, pos.getY() - cameraY, pos.getZ() - cameraZ);
                    var state = getBlockEntityRenderer().tryExtractRenderState(te, tickProgress, null, false);
                    if (state != null) getSchematicRenderState().blockEntityStates.add(state);
                }
                finally { matrices.popPose(); }
            }
        }
        profiler.pop();
    }

    @Override
	public void renderBlockEntities(Camera camera, Frustum frustum, PoseStack matrices, LevelRenderState renderStates, SubmitNodeCollector queue, ProfilerFiller profiler)
	{
//        LOGGER.warn("[WorldRenderer] renderBlockEntities()");
        if (this.getSchematicRenderState().blockEntityStates.isEmpty())
        {
            return;
        }

		Vec3 cameraPos = camera.position();
		double cameraX = cameraPos.x();
		double cameraY = cameraPos.y();
		double cameraZ = cameraPos.z();

		profiler.push("render_block_entities");

		for (BlockEntityRenderState state : this.getSchematicRenderState().blockEntityStates)
		{
            if (state != null)      // This should never be NULL
            {
                BlockPos pos = state.blockPos;
                matrices.pushPose();
                matrices.translate(pos.getX() - cameraX, pos.getY() - cameraY, pos.getZ() - cameraZ);
                this.getBlockEntityRenderer().submit(state, matrices, queue, this.getSchematicRenderState().cameraState);
                matrices.popPose();
            }
		}

		profiler.pop();
	}

//    @Override
//    public void updateBlockEntities(Collection<BlockEntity> toRemove, Collection<BlockEntity> toAdd)
//    {
//        LOGGER.warn("[WorldRenderer] updateBlockEntities()");
////        int last = this.blockEntities.size();
//
//        synchronized (this.blockEntities)
//        {
//            this.blockEntities.removeAll(toRemove);
//            this.blockEntities.addAll(toAdd);
//        }
//    }

    // `immediate` is only to be used with 'setBlockDirty()`
    @Override
    public void scheduleBlockRender(BlockPos pos) { projection.invalidate(pos); }

    @Override
    public void scheduleChunkRenders(int chunkX, int chunkZ, boolean immediate)
    {
//         LOGGER.warn("[WorldRenderer] scheduleChunkRenders()");
        if (Configs.Visuals.ENABLE_RENDERING.getBooleanValue() &&
            Configs.Visuals.ENABLE_SCHEMATIC_RENDERING.getBooleanValue())
        {
            projection.invalidate(chunkX, chunkZ);
        }
    }

    @Override
    public ChunkSchematicState getChunkSchematicState(int chunkX, int chunkZ)
    {
        if (this.hasWorld())
        {
            return this.world.getChunkSource().getChunkState(chunkX, chunkZ);
        }

        return ChunkSchematicState.NO_WORLD_EXCEPTION;
    }

    @Override
    public void setChunkSchematicState(int chunkX, int chunkZ, ChunkSchematicState state)
    {
        if (this.hasWorld())
        {
            this.world.getChunkSource().setChunkState(chunkX, chunkZ, state);
        }
    }

    @Override
    public void reloadBlockRenderManager()
	{
        projection.close();
        BlockModelCacheSchematic.INSTANCE.onReloadResources();
//        this.getBlockRenderer().reload();
	}
}
