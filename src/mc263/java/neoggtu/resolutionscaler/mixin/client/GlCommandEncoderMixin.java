package neoggtu.resolutionscaler.mixin.client;

import neoggtu.resolutionscaler.render.FramePresenter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The only place a mod can get called in the MIDDLE of a Minecraft frame.
 *
 * <p>Frame generation needs to put its extra frame on the display halfway
 * through the next frame's work; presenting it at the end, next to the real
 * one, buys nothing at all (the arithmetic is in FramePacer). Every draw in the
 * game ends its render pass here, so this is a hook that occurs many times per
 * frame, spread across the whole of it, at an instant where no render pass is
 * open -- i.e. when {@code presentTexture}'s own assertion will pass.
 *
 * <p>TAIL rather than HEAD: at HEAD the encoder still has inRenderPass set and
 * the present's own assertion would throw.
 *
 * <p>THIS INSTANT IS NOT OTHERWISE SAFE, which cost a shaderpack bug to learn.
 * Vanilla's finishRenderPass does bind framebuffer 0 here, but Iris redirects
 * that call away during its shadow pass, and the present clobbers viewport,
 * scissor and both write masks without putting them back. FramePresenter both
 * skips the shadow pass and restores the state; the full account is in its
 * header.
 *
 * <p>This runs on the order of a hundred times a frame, so the handler behind it
 * is one static boolean read when there is nothing to do.
 */
/*
 * TARGETED BY NAME RATHER THAN BY CLASS LITERAL, because 26.1.2 made
 * GlCommandEncoder package-private and a class literal stops compiling the
 * moment it does. A string target costs the compile-time check -- a typo becomes
 * a startup failure instead of a build failure. The mixin body never mentions the
 * type, so nothing else here depends on its visibility.
 *
 * VERSION-SPECIFIC SINCE 2026-09-06, and only because of the method NAME: 26.2
 * renamed finishRenderPass to submitRenderPass (the class also gained
 * `implements CommandEncoderBackend`, which changes nothing here). A method name
 * inside an annotation has to be a constant, so this is the same case as
 * GameRendererMixin -- a one-word difference that cannot live in shared code.
 *
 * The rename was found by javap, not by a crash: the old name simply does not
 * exist on this version, and a mixin that fails to apply is a startup crash
 * because resolutionscaler.mixins.json is `required: true` -- deliberately, see
 * the release notes.
 */
@Mixin(targets = "com.mojang.renderpearl.backend.opengl.GlCommandEncoder")
public class GlCommandEncoderMixin {
   @Inject(method = "submitRenderPass", at = @At("TAIL"))
   private void resolutionScaler$presentHeldFrame(CallbackInfo ci) {
      FramePresenter.onRenderPassFinished();
   }
}
