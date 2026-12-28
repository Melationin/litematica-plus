package fi.dy.masa.litematica.render.schematic;

import java.util.List;

import com.mojang.blaze3d.pipeline.DepthStencilState;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuSampler;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;

import fi.dy.masa.litematica.Litematica;
import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.config.Hotkeys;
import fi.dy.masa.litematica.util.OverlayType;

/** Render-thread boundary. Meshes and comparison results are independent of the graphics API. */
interface ProjectionRenderBackend extends AutoCloseable
{
    // 26.2 uses reversed Z. Match the world's depth test and bias coplanar
    // overlays towards the viewer (larger depth) on both rendering paths.
    DepthStencilState OVERLAY_DEPTH = new DepthStencilState(DepthStencilState.DEFAULT.depthTest(), true, 1f, 1f);

    static ProjectionRenderBackend create()
    {
        String api = RenderSystem.getDevice().getDeviceInfo().backendName();
        boolean gl = "OpenGL".equalsIgnoreCase(api) && !Boolean.getBoolean("litematica.overlay.portable");
        Litematica.LOGGER.info("Projection renderer on {} using {} overlay", api, gl ? "OpenGL" : "Blaze3D");
        return gl ? new OpenGlProjectionBackend() : new BlazeProjectionBackend();
    }

    default void drawTerrain(ChunkRenderBatchDraw batch, ChunkSectionLayerGroup group, GpuSampler sampler,
                             ProfilerFiller profiler)
    {
        batch.draw(group, sampler, profiler);
    }

    void queue(OverlayField field);
    void release(OverlayField field);
    void drawOverlay(List<ProjectionRenderer.Tile> visible, Vec3 eye, Frame frame);
    int pending();
    String stats();
    @Override void close();

    record Frame(Matrix4fc viewProjection, boolean through, boolean reduce, boolean fill, float width, float[] colors)
    {
        static Frame capture(Matrix4fc viewProjection, Visibility.Options options)
        {
            boolean through = Configs.Visuals.SCHEMATIC_OVERLAY_RENDER_THROUGH.getBooleanValue() ||
                    Hotkeys.RENDER_OVERLAY_THROUGH_BLOCKS.getKeybind().isKeybindHeld();
            float width = through ? Configs.Visuals.SCHEMATIC_OVERLAY_OUTLINE_WIDTH_THROUGH.getFloatValue()
                                  : Configs.Visuals.SCHEMATIC_OVERLAY_OUTLINE_WIDTH.getFloatValue();
            float[] colors = new float[24];
            for (var type : OverlayType.values())
            {
                var color = ChunkRendererSchematicVbo.getOverlayColor(type);
                int i = type.getRenderPriority() * 4;
                if (color == null) colors[i + 3] = -1;
                else
                {
                    colors[i] = color.r;
                    colors[i + 1] = color.g;
                    colors[i + 2] = color.b;
                    colors[i + 3] = color.a;
                }
            }
            return new Frame(viewProjection, through, options.reduce(), options.sides(),
                    options.outlines() ? width : 0, colors);
        }
    }
}
