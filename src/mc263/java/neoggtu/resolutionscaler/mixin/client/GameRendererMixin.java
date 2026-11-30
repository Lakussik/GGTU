package neoggtu.resolutionscaler.mixin.client;

import neoggtu.resolutionscaler.render.WorldRenderHook;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.At.Shift;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * WHERE THE PROJECTION, THE VIEW ROTATION AND THE CAMERA POSITION COME FROM ON
 * MINECRAFT 26.2 -- and nothing else. All the reasoning lives in
 * {@link WorldRenderHook}; see the header there.
 *
 * <p>=====================================================================
 * WHAT MOVED, AND WHY THE JITTER NEEDS ONE HOOK HERE INSTEAD OF TWO
 * =====================================================================
 *
 * <p>{@code LevelRenderer#renderLevel} lost six arguments' worth of shape
 * between 1.21.11 and here:
 *
 * <pre>
 *   1.21.11: (..., Camera, Matrix4f modelView, Matrix4f projection, Matrix4f, ...)
 *   26.1.2:  (..., CameraRenderState, Matrix4fc viewRotation, GpuBufferSlice, ...)
 * </pre>
 *
 * <p>Three matrices became one, and that one is NOT the projection -- the
 * bytecode loads it straight out of {@code CameraRenderState.viewRotationMatrix}.
 * So the 1.21.11 handler that substituted a jittered projection into this call
 * has nothing to substitute into and is simply gone.
 *
 * <p>That would be a problem if the shaderpack path still read the projection
 * from here, because jittering only the GPU projection buffer is exactly the bug
 * that once left shaderpacks rendering with no jitter at all. It does not. Iris
 * 1.11.2 takes its {@code gbufferProjection} from Sodium
 * ({@code GameRendererStorage.sodium$getProjectionMatrix}), and Sodium fills that
 * by wrapping {@code ProjectionMatrixBuffer#getBuffer} and keeping a copy of its
 * ARGUMENT -- the same argument this class replaces below. One hook therefore
 * feeds vanilla and the shaderpack alike. Checked in both mods' bytecode, not
 * assumed.
 *
 * <p>WHAT IT DOES NOT FEED, stated so the next person does not rediscover it the
 * expensive way: Distant Horizons 3.3.0 captures the projection LOCAL of
 * {@code GameRenderer#renderLevel} (an {@code @Inject} at the
 * {@code RenderSystem.setProjectionMatrix} call with {@code CAPTURE_FAILHARD}),
 * so a copy never reaches it and its LODs render unjittered. Mutating the local
 * in place WAS tried, 2026-09-08 to 2026-09-18, and reverted: it shook the
 * picture identically at 200 fps and at 20 -- see
 * {@link WorldRenderHook#jitterGpuProjection}.
 *
 * <p>The camera position still comes from {@code mainCamera}, which is read
 * inside this same method before the level render, exactly as on 1.21.11.
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
   @Shadow
   @Final
   private Camera mainCamera;

   /**
    * The only projection hook on this version: capture it unjittered for the
    * accumulator, then hand the render the jittered copy.
    *
    * <p>The class was renamed ({@code PerspectiveProjectionMatrixBuffer} ->
    * {@code ProjectionMatrixBuffer}) and gained a second overload taking a
    * {@code Projection} for the 3D HUD. The descriptor below picks the
    * {@code Matrix4f} one, which is the level's.
    */
   @ModifyArg(
      method = "renderLevel",
      at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"),
      index = 0
   )
   private Matrix4f resolutionScaler$jitterProjection(Matrix4f projection) {
      return WorldRenderHook.jitterGpuProjection(projection);
   }

   @ModifyArg(
      method = "renderLevel",
      at = @At(
         value = "INVOKE",
         target = "Lnet/minecraft/client/renderer/LevelRenderer;render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lorg/joml/Vector4f;ZZ)V"
      ),
      index = 2
   )
   // 26.3 DROPPED THE VIEW-ROTATION ARGUMENT from LevelRenderer#render (and the
   // DeltaTracker with it): the level render now reads
   // CameraRenderState#viewRotationMatrix itself -- verified in its bytecode. So
   // the same matrix is taken off the camera state it is handed, unchanged.
   private CameraRenderState resolutionScaler$captureViewRotation(CameraRenderState camera) {
      WorldRenderHook.captureViewRotation(camera.viewRotationMatrix);
      return camera;
   }

   @Inject(
      method = "renderLevel",
      at = @At(
         value = "INVOKE",
         target = "Lnet/minecraft/client/renderer/LevelRenderer;render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lorg/joml/Vector4f;ZZ)V",
         shift = Shift.BEFORE
      )
   )
   private void resolutionScaler$beforeLevelRender(CallbackInfo ci) {
      Vec3 camPos = this.mainCamera.position();
      WorldRenderHook.beforeLevelRender(camPos.x, camPos.y, camPos.z);
   }

   @Inject(
      method = "renderLevel",
      at = @At(
         value = "INVOKE",
         target = "Lnet/minecraft/client/renderer/LevelRenderer;render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lorg/joml/Vector4f;ZZ)V",
         shift = Shift.AFTER
      )
   )
   private void resolutionScaler$afterLevelRender(CallbackInfo ci) {
      WorldRenderHook.afterLevelRender();
   }

   @Inject(method = "renderLevel", at = @At("TAIL"))
   private void resolutionScaler$captureHandMask(CallbackInfo ci) {
      WorldRenderHook.captureHandMask();
   }
}
