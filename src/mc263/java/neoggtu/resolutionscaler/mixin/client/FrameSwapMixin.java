package neoggtu.resolutionscaler.mixin.client;

import neoggtu.resolutionscaler.render.FramePresenter;
import com.mojang.renderpearl.api.device.GpuSurface;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Drops vanilla's end-of-frame present on the frames where the mod has already
 * made it -- the other half of the 2026-09-04 frozen-screen fix, whose full
 * account is in {@link FramePresenter}'s header.
 *
 * <p>PER VERSION, because the publish call keeps moving: 1.21.11 calls GLFW
 * straight out of {@code RenderSystem.flipFrame}, 26.1.2 routed it through
 * {@code GpuDevice.presentFrame}, and 26.2 has neither -- it is
 * {@code GpuSurface.present()}, called inside {@code Minecraft.renderFrame}
 * (offset 706, verified in the bytecode) right after the blit this mod's
 * FrameGenMixin takes over.
 *
 * <p>THE TWO REDIRECTS IN THIS VERSION SIT IN THE SAME METHOD, which is new and
 * worth stating: the blit and the present are both inside {@code renderFrame}, so
 * on a frame where the mod publishes its own image, this redirect is what stops
 * vanilla from publishing a surface image that either holds our already-presented
 * frame again or holds nothing at all.
 *
 * <p>The target is a string, so a wrong one is a startup failure and not a build
 * failure; if the game dies with "failed injection check" for
 * {@code resolutionScaler$skipRedundantSwap}, this line is why.
 *
 * <p>=====================================================================
 * THIS REDIRECT DOES NOT RUN ON THE FRAMES IT IS ABOUT -- 2026-09-07
 * =====================================================================
 *
 * <p>Vanilla wraps the very call below in a test of its own:
 *
 * <pre>   if (windowSurface.isAcquired()) windowSurface.present();</pre>
 *
 * <p>and a present gives the image up, so on exactly the frames where this mod
 * has already published, {@code isAcquired()} is false and the call -- and with
 * it this redirect -- is skipped. The skip is therefore vanilla's own here, and
 * the check below is belt to that braces; what actually needed fixing is that the
 * flag was never being CONSUMED on those frames, so it survived into the next one
 * and suppressed a swap that was real. It is now cleared at the top of every
 * end-of-frame present instead -- see {@link FramePresenter#clearWindowSwapped},
 * which spells out why a stale {@code true} freezes the client outright rather
 * than dropping one frame.
 */
@Mixin(Minecraft.class)
public abstract class FrameSwapMixin {
   @Redirect(method = "renderFrame", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/device/GpuSurface;present()V"))
   private void resolutionScaler$skipRedundantSwap(GpuSurface surface) {
      if (!FramePresenter.takeWindowSwapped()) {
         surface.present();
      }
   }
}
