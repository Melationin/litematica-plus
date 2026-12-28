package fi.dy.masa.litematica.render.schematic;

import java.util.EnumMap;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;

import com.mojang.blaze3d.IndexType;
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.util.profiling.ProfilerFiller;

import fi.dy.masa.malilib.compat.iris.IrisCompat;

public record ChunkRenderBatchDraw(
		GpuTextureView atlasTexture,
		EnumMap<ChunkSectionLayer, List<RenderPass.Draw<GpuBufferSlice[]>>> drawData,
        EnumMap<ChunkSectionLayer, java.util.BitSet> compactDraws,
        boolean renderCollidingBlocks,
		boolean renderTranslucent,
        int maxIndicesRequired,
		GpuBufferSlice[] dynamicTransforms,
		GpuBufferSlice chunkFixUBO)
{
    public void draw(final ChunkSectionLayerGroup group, final GpuSampler sampler, ProfilerFiller profiler)
    {
//	    Litematica.LOGGER.error("ChunkRenderBatchDraw::draw({})", group.label());
        RenderSystem.AutoStorageIndexBuffer defaultIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        GpuBuffer defaultIBO = this.maxIndicesRequired() == 0 ? null : defaultIndices.getBuffer(this.maxIndicesRequired());
        IndexType indexType = this.maxIndicesRequired() == 0 ? null : defaultIndices.type();
        ChunkSectionLayer[] layers = group.layers();
        Minecraft mc = Minecraft.getInstance();
	    boolean wf = SharedConstants.DEBUG_HOTKEYS && mc.wireframe;
        RenderTarget fb = IrisCompat.isShaderActive() ? mc.gameRenderer.mainRenderTarget() : group.outputTarget();

        profiler.push("draw_group");
		try (RenderPass pass = RenderSystem.getDevice()
		                                   .createCommandEncoder()
		                                   .createRenderPass(
				                                   () -> "litematica:schematic_chunk/" + group.label(),
				                                   fb.getColorTextureView(),
				                                   Optional.empty(),
				                                   fb.getDepthTextureView(),
				                                   OptionalDouble.empty()
		                                   ))
		{
			RenderSystem.bindDefaultUniforms(pass);

//			if (renderTranslucent() && this.dynamicTransform() != null)
//			{
//				pass.setUniform("DynamicTransforms", this.dynamicTransform());
//			}

			pass.setUniform("ChunkFix", this.chunkFixUBO);
			pass.bindTexture("Sampler0", this.atlasTexture, sampler);
			pass.bindTexture("Sampler2", mc.gameRenderer.lightmap(), RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));

			for (ChunkSectionLayer layer : layers)
			{
				List<RenderPass.Draw<GpuBufferSlice[]>> draws = this.drawData().get(layer);

				profiler.popPush("draw_group_" + layer.label());
                // Preserve the original draw order, including back-to-front translucent draws.
                var flags = compactDraws.get(layer);
                boolean reverse = layer == ChunkSectionLayer.TRANSLUCENT;
                var pipelineLayer = renderTranslucent() ? ChunkSectionLayer.TRANSLUCENT : layer;
                for (int cursor = 0; cursor < draws.size(); )
                {
                    int at = reverse ? draws.size() - 1 - cursor : cursor;
                    boolean compact = flags.get(at);
                    int first = reverse ? (compact ? flags.previousClearBit(at) : flags.previousSetBit(at)) + 1 : cursor;
                    int end = reverse ? at + 1 : compact ? flags.nextClearBit(at) : flags.nextSetBit(at);
                    if (end < 0) end = draws.size();
                    var pipelines = wf ? (compact ? ChunkRenderLayers.COMPACT_WIRE : ChunkRenderLayers.getWireframe())
                            : (compact ? ChunkRenderLayers.COMPACT : ChunkRenderLayers.PIPELINE_MAP).get(pipelineLayer);
                    pass.setPipeline(renderCollidingBlocks() ? pipelines.getRight() : pipelines.getLeft());
                    var run = first == 0 && end == draws.size() ? draws : draws.subList(first, end);
                    pass.drawMultipleIndexed(reverse ? run.reversed() : run, defaultIBO, indexType,
                            List.of("DynamicTransforms"), dynamicTransforms());
                    cursor += end - first;
                }
			}
		}
		catch (Exception failure) { fi.dy.masa.litematica.Litematica.LOGGER.error("Projected terrain draw failed", failure); }

        profiler.pop();
    }
}
