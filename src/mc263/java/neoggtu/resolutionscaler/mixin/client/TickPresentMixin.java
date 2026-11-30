package neoggtu.resolutionscaler.mixin.client;

import neoggtu.resolutionscaler.render.FramePresenter;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * INSTANTS IN THE PART OF THE CYCLE THAT IS NOT A FRAME.
 *
 * <p>Until 26.2 the mod had exactly one mid-cycle instant: the end of a blaze3d
 * render pass. Below the refresh grid that is not enough, because those boundaries
 * are bunched into the milliseconds where the frame is actually drawing, while a
 * cycle also contains everything {@code Minecraft#runTick} does BEFORE
 * {@code renderFrame} -- the task queue, up to ten client ticks, the sound source
 * update, the accumulated mouse movement. An image whose slot falls in there had
 * nowhere to go and went out at the first pass boundary of the next frame, i.e.
 * adjacent to another image and useless to the display.
 *
 * <p>The four points below are the phase boundaries of that stretch. Most of it is
 * usually the framerate limiter's sleep, which {@code FramerateLimiterMixin}
 * handles with far better precision; these cover what is left, and the case where
 * the player has no framerate limit at all.
 *
 * <p>=====================================================================
 * WHY PRESENTING HERE IS LEGAL
 * =====================================================================
 *
 * <p>The sequence is the complete one -- acquire, blit, present -- so it ends with
 * the surface empty, exactly as {@code renderFrame} expects to find it. What must
 * NOT happen is taking another image afterwards; that is the shutdown crash of
 * 2026-09-07, and the rule now lives in
 * {@code FramePresentHook#mayTakeAnotherImage}. Nothing is mid-frame either: no
 * render pass is open, and no shaderpack stage is in progress, so the shadow-pass
 * guard {@code onRenderPassFinished} needs has nothing to guard here.
 */
@Mixin(Minecraft.class)
public abstract class TickPresentMixin {
   @Inject(method = "runTick", at = @At("HEAD"))
   private void resolutionScaler$tickStart(boolean render, CallbackInfo ci) {
      FramePresenter.onTickPoint(true);
   }

   @Inject(
      method = "runTick",
      at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;runAllTasks()V", shift = At.Shift.AFTER)
   )
   private void resolutionScaler$afterTasks(boolean render, CallbackInfo ci) {
      FramePresenter.onTickPoint(true);
   }

   @Inject(
      method = "runTick",
      at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;tick()V", shift = At.Shift.AFTER)
   )
   private void resolutionScaler$afterClientTick(boolean render, CallbackInfo ci) {
      FramePresenter.onTickPoint(true);
   }

   @Inject(
      method = "runTick",
      at = @At(
         value = "INVOKE",
         target = "Lnet/minecraft/client/MouseHandler;handleAccumulatedMovement()V",
         shift = At.Shift.AFTER
      )
   )
   private void resolutionScaler$afterMouse(boolean render, CallbackInfo ci) {
      FramePresenter.onTickPoint(true);
   }
}
