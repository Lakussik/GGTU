package neoggtu.resolutionscaler.mixin.client;

import neoggtu.resolutionscaler.render.FramePacer;
import net.minecraft.client.FramerateLimiter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * THE TWENTY MILLISECONDS THE MOD COULD NOT REACH, and they turned out to be a
 * sleep.
 *
 * <p>{@code Minecraft#renderFrame} ends, at bytecode offset 752, with
 *
 * <pre>
 *   if (gameRenderState.framerateLimit &lt; 260)
 *       FramerateLimiter.limitDisplayFPS(framerateLimit);
 * </pre>
 *
 * <p>and {@code limitDisplayFPS} sleeps until the frame's budget is used up. With
 * a framerate limit set -- which this player has -- that is about twenty
 * milliseconds of every twenty-five, sitting immediately after the cycle's last
 * image was published and exactly where the next cycle's images come due. The full
 * derivation, and the two earlier readings it corrects, are on
 * {@link FramePacer#onLimiterEnter}.
 *
 * <p>So the pacer is given the sleep before vanilla spends it: it parks to each
 * owed image's own instant, shows it there, and hands what is left back to the
 * limiter. The frame ends exactly as long as it was going to be.
 *
 * <p>ONE COPY PER SOURCE SET, in the SHARED mixin config: the sleep exists on
 * every version this mod builds for and sits in the same place in the cycle, but
 * the method that does it moved twice ({@code RenderSystem#limitDisplayFPS} on
 * 1.21.11, this class from 26.1.2 on). The 1.21.11 copy also notes the one
 * behavioural difference -- there the wait pumps window events instead of
 * parking.
 */
@Mixin(FramerateLimiter.class)
public abstract class FramerateLimiterMixin {
   @Inject(method = "limitDisplayFPS", at = @At("HEAD"))
   private static void resolutionScaler$beforeLimit(int limit, CallbackInfo ci) {
      FramePacer.onLimiterEnter();
   }

   @Inject(method = "limitDisplayFPS", at = @At("RETURN"))
   private static void resolutionScaler$afterLimit(int limit, CallbackInfo ci) {
      FramePacer.onLimiterExit();
   }
}
