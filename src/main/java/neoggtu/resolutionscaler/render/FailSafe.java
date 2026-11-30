package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScaler;
import neoggtu.resolutionscaler.ResolutionScalerConfig;
import neoggtu.resolutionscaler.compat.VersionCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/**
 * Turns a broken frame into a plain one instead of into a crash report.
 *
 * <p>=====================================================================
 * WHY THIS EXISTS: THE MOD REPLACES THE FRAME, SO IT OWNS THE FAILURE
 * =====================================================================
 *
 * <p>An audit before the release found the same shape in every entry point on
 * the frame path: the mod redirects vanilla's own calls -- most of all
 * {@code mainTarget.blitToScreen()}, which {@link FramePresentHook} replaces
 * wholesale -- and then does its work with no guard at all. That is fine on the
 * machine it was written on and wrong everywhere else, because on that path a
 * throw is not "the effect did not apply". Vanilla's call is GONE, so the frame
 * that should have reached the display never does: the player gets a crash, or
 * a black screen, from a mod whose entire purpose is optional.
 *
 * <p>The things that can throw there are exactly the things that differ between
 * machines and cannot be checked in advance:
 *
 * <ul>
 *   <li>a texture or framebuffer that could not be created -- an integrated GPU
 *       with a few hundred megabytes to spare runs out around 1440p once the
 *       accumulator, the upscaler and the generator all hold full-size targets;
 *   <li>a shader that would not compile -- {@code accumulate.fsh} is 1899 lines
 *       and old Intel and Mesa compilers have instruction and register limits
 *       that no amount of valid GLSL gets around;
 *   <li>a blaze3d pipeline that failed to build, which on some versions throws
 *       at {@code setPipeline} rather than drawing nothing.
 * </ul>
 *
 * <p>WHAT IT DOES. The first throw on any guarded path switches the mod's own
 * effects off for the session -- upscaling and frame generation both, because a
 * failure in the shared chain is not attributable to one of them -- says so once
 * in the log with the stack trace, and tells the player in chat where the switch
 * is. Every later frame then takes vanilla's path, which is the path the game
 * ships with and cannot be made worse by us. The config file is NOT written:
 * a player who saw the message may want to try again after changing a setting,
 * and silently rewriting their settings from an error handler would take that
 * away.
 *
 * <p>THIS IS A NET, NOT AN EXCUSE. Every guarded call site should still be
 * correct on its own; the net exists because "correct on every driver in the
 * world" is not something that can be established from here, and the cost of
 * being wrong should be a mod that stops working rather than a game that stops
 * running.
 */
public final class FailSafe {
   private static volatile boolean tripped;
   private static boolean notified;

   private FailSafe() {
   }

   /**
    * Whether the mod has switched its own effects off after a failure. Read on
    * the frame path, so it is a plain volatile boolean and nothing more.
    */
   public static boolean isTripped() {
      return tripped;
   }

   /**
    * Run {@code body}, and if it throws, disable the mod for this session rather
    * than letting the throw reach Minecraft.
    *
    * @param where short label naming the call site, for the log line
    * @return whether the body completed; false means the caller must fall back
    *         to whatever vanilla would have done
    */
   public static boolean guard(String where, Runnable body) {
      if (tripped) {
         return false;
      }

      try {
         body.run();
         return true;
      } catch (Throwable t) {
         trip(where, t);
         return false;
      }
   }

   /** Switch everything off and say so, once. */
   public static void trip(String where, Throwable cause) {
      if (tripped) {
         return;
      }

      tripped = true;

      try {
         ResolutionScalerConfig config = ResolutionScalerConfig.get();
         // In memory only -- see the header for why the file is left alone.
         config.setUpscalingEnabled(false);
         config.setFrameGenMode(ResolutionScalerConfig.FrameGenMode.OFF);
      } catch (Throwable ignored) {
         // A config that cannot be read is not a reason to keep throwing: the
         // flag above is already set and that is what the frame path checks.
      }

      ResolutionScaler.LOGGER
         .error(
            "ResolutionScaler: сбой на пути кадра ({}) — апскейл и генерация кадров ВЫКЛЮЧЕНЫ до конца сессии, игра продолжит рисовать как обычно. Настройки в файле не изменены",
            where,
            cause
         );
   }

   /**
    * Tell the player, once, and only when there is a screen to tell them on.
    * Called from the frame path, which is the only place that reliably runs
    * after the client is up.
    */
   public static void notifyPlayerIfNeeded() {
      if (!tripped || notified) {
         return;
      }

      Minecraft mc = Minecraft.getInstance();
      if (mc == null || mc.player == null) {
         return;
      }

      notified = true;

      try {
         // Through VersionCompat: 1.21.11 has displayClientMessage, 26.1.2 has
         // sendSystemMessage, and the whole point of that class is that this
         // file does not have to know which.
         VersionCompat.sendChat(mc.player, Component.translatable("message.resolutionscaler.failSafe"));
      } catch (Throwable ignored) {
         // Being unable to say it changes nothing about the recovery itself.
      }
   }

   /** For the settings screen: a player who fixed something may try again. */
   public static void rearm() {
      tripped = false;
      notified = false;
   }
}
