package plus.mixin;

import com.llamalad7.mixinextras.sugar.Local;

import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import fi.dy.masa.malilib.compat.iris.IrisCompat;
import fi.dy.masa.litematica.render.LitematicaRenderer;

@Mixin(GameRenderer.class)
public abstract class MixinGameRenderer
{
	@Shadow @Final private Camera mainCamera;

    // GameRenderer applies bobbing, hurt tilt and portal effects to a copy of
    // the camera projection. Capture that copy at the world uniform upload.
    @Inject(method = "renderLevel", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/blaze3d/buffers/GpuBufferSlice;"))
    private void plus_captureWorldProjection(CallbackInfo ci, @Local Matrix4f projection,
                                                  @Local CameraRenderState camera)
    {
        LitematicaRenderer.getInstance().captureWorldProjection(projection, camera.viewRotationMatrix);
    }

    // Iris composites the shader pack inside LevelRenderer.render.
    // Draw into the resolved main target before the HUD projection replaces
    // the perspective projection, once per frame and outside shadow passes.
    @Inject(method = "renderLevel", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lnet/minecraft/client/DeltaTracker;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lorg/joml/Matrix4fc;Lcom/mojang/blaze3d/buffers/GpuBufferSlice;Lorg/joml/Vector4f;Z)V",
            shift = At.Shift.AFTER))
    private void plus_afterWorldComposite(CallbackInfo ci)
    {
        if (IrisCompat.isShaderActive() && !IrisCompat.isShadowPassActive())
            LitematicaRenderer.getInstance().drawAfterShaders(Profiler.get());
    }

	}
