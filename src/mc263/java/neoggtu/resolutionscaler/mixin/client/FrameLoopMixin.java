package neoggtu.resolutionscaler.mixin.client;

import neoggtu.resolutionscaler.render.FramePresentHook;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * WHERE A FRAME BEGINS AND ENDS, which on 26.2 decides whether a present may take
 * another image from the window surface.
 *
 * <p>The surface lends out one image per frame and takes it back at the end. A
 * present made in the MIDDLE of a frame consumes that image, so it has to take a
 * fresh one or vanilla's own blit -- guarded by {@code isAcquired()} -- is skipped
 * and the frame never reaches the display. A present made anywhere else must take
 * nothing back: the next {@code renderFrame} returns at its first instruction if
 * it finds the surface acquired, and {@code Minecraft#close} throws outright.
 *
 * <p>Both halves of that were learned from crashes; the whole rule now lives in
 * {@link FramePresentHook#mayTakeAnotherImage}, and this class is what tells it
 * which frame it is in.
 *
 * <p>26.2 only, and necessarily: {@code renderFrame} does not exist on 1.21.11.
 * That is what {@code resolutionscaler.mc262.mixins.json} is for.
 */
@Mixin(Minecraft.class)
public abstract class FrameLoopMixin {
   @Inject(method = "renderFrame", at = @At("HEAD"))
   private void resolutionScaler$frameStart(CallbackInfo ci) {
      FramePresentHook.setInRenderFrame(true);
      // A new frame has published nothing yet. Cleared here rather than at the
      // framerate limiter's own exit so that a frame WITHOUT a limiter -- the
      // limit is off, or above 260 -- starts clean too.
      FramePresentHook.setPastFramePresent(false);
   }

   /**
    * RETURN and not TAIL: {@code renderFrame} returns early at its very first
    * instruction when the surface is still acquired, and that path has to clear
    * the flag as well.
    */
   @Inject(method = "renderFrame", at = @At("RETURN"))
   private void resolutionScaler$frameEnd(CallbackInfo ci) {
      FramePresentHook.setInRenderFrame(false);
   }
}
