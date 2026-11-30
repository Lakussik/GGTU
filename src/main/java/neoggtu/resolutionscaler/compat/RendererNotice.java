package neoggtu.resolutionscaler.compat;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/**
 * Says once, in chat, what this build of the mod can and cannot render on.
 *
 * <p>=====================================================================
 * WHY A BUILD WOULD ANNOUNCE ITS OWN GRAPHICS BACKEND
 * =====================================================================
 *
 * <p>Minecraft 26.2 split blaze3d into a device and a BACKEND behind it, and the
 * OpenGL backend is only the first one. Everything this mod does on the GPU is
 * written against that backend and nothing else: the mip-bias and the anisotropy
 * go through {@code GlSampler.getId()} and raw {@code glSamplerParameterf}, the
 * mid-frame present saves and restores real GL state around itself, the Iris
 * shadow-pass workaround reaches into {@code GlCommandEncoder}, and the whole
 * shader set is GLSL 150 targeting GL 3.3. On any other backend those are not
 * "features that do nothing" -- they are calls that cannot be made.
 *
 * <p>So NeoGGTU 1.0.0 states the limit rather than leaving the player to find it:
 * OpenGL only, and shaders only through Iris. Vulkan is the reason the version
 * number restarted, and it is the reason this notice exists to be deleted later.
 *
 * <p>THE DECISION IS PER MINECRAFT VERSION, the delivery is shared. Which builds
 * have a limit worth announcing is exactly the sort of thing that differs between
 * source sets, so {@link VersionCompat#rendererNoticeKey} answers it and this
 * class only knows how to say a thing once, to a player who exists.
 */
public final class RendererNotice {
   private static boolean notified;

   private RendererNotice() {
   }

   /**
    * Called from the frame path -- the only place that reliably runs after the
    * client is up -- and cheap enough to call every frame: one static boolean read
    * once it has done its job.
    */
   public static void notifyPlayerIfNeeded() {
      if (notified) {
         return;
      }

      String key = VersionCompat.rendererNoticeKey();
      if (key == null) {
         // Nothing to say on this version, and nothing to check again either.
         notified = true;
         return;
      }

      Minecraft mc = Minecraft.getInstance();
      if (mc == null || mc.player == null) {
         // No one to tell yet. Deliberately NOT latched: the message is for the
         // player, and the main menu does not have one.
         return;
      }

      notified = true;

      try {
         VersionCompat.sendChat(mc.player, Component.translatable(key));
      } catch (Throwable ignored) {
         // A notice that could not be delivered changes nothing about what the
         // build can render.
      }
   }
}
