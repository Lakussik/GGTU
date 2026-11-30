package neoggtu.resolutionscaler.mixin.client;

import neoggtu.resolutionscaler.compat.VersionCompat;
import neoggtu.resolutionscaler.render.FramePresentHook;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * WHERE THE FINISHED FRAME IS TAKEN OVER on 26.2.
 *
 * <p>The older versions had one line to intercept, {@code
 * RenderTarget.blitToScreen()}. That method no longer exists: presentation became
 * a {@code GpuSurface}, and inside {@code Minecraft.renderFrame} the sequence is
 *
 * <pre>
 *   windowSurface.acquireNextTexture()
 *   windowSurface.blitFromTexture(encoder, gameRenderer.mainRenderTarget().getColorTextureView())
 *   windowSurface.present()
 * </pre>
 *
 * <p>The middle call is the one that means "this image is the frame", so it is the
 * one redirected here -- verified in the bytecode of the real 26.2 jar: exactly
 * one {@code blitFromTexture} invocation exists in the class and it sits inside
 * {@code renderFrame}. Everything the replacement does is in
 * {@link FramePresentHook}, shared with the other versions.
 *
 * <p>A Redirect and not an Inject, for the same reason as before: on the frames
 * where the mod shows a synthetic image instead, the real frame's blit must not
 * happen at all, and an Inject at an INVOKE point cannot cancel the call it sits
 * on.
 *
 * <p>THE ARGUMENTS ARE DELIBERATELY IGNORED. {@code view} is the colour view of
 * the very target {@link VersionCompat#mainTarget} returns, so taking the target
 * itself keeps {@code FramePresentHook.present(RenderTarget)} identical on all
 * three versions -- and the hook needs the target, not a view, because it hands it
 * to the generator and to the copy that holds the real frame. No recursion, either:
 * a Redirect rewrites this one instruction, so the mod's own call to
 * {@code blitFromTexture} inside VersionCompat is untouched.
 */
@Mixin(Minecraft.class)
public abstract class FrameGenMixin {
   @Redirect(
      method = "renderFrame",
      at = @At(
         value = "INVOKE",
         target = "Lcom/mojang/renderpearl/api/device/GpuSurface;blitFromTexture(Lcom/mojang/renderpearl/api/commands/CommandEncoder;Lcom/mojang/renderpearl/api/textures/GpuTextureView;)V"
      )
   )
   private void resolutionScaler$present(GpuSurface surface, CommandEncoder encoder, GpuTextureView view) {
      FramePresentHook.present(VersionCompat.mainTarget(Minecraft.getInstance()));
   }
}
