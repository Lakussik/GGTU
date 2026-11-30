package neoggtu.resolutionscaler;

import neoggtu.resolutionscaler.client.Hotkeys;
import neoggtu.resolutionscaler.compat.DhCompat;
import neoggtu.resolutionscaler.compat.HotkeyCompat;
import neoggtu.resolutionscaler.compat.IrisCompat;
import neoggtu.resolutionscaler.compat.ShaderProfileSync;
import neoggtu.resolutionscaler.compat.VersionCompat;
import neoggtu.resolutionscaler.hardware.HardwareDetector;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;

/**
 * EVERYTHING THE CLIENT DOES AT STARTUP AND ON EVERY TICK, with nothing in it
 * that knows which mod loader it is running under.
 *
 * <p>=====================================================================
 * WHY THIS FILE EXISTS
 * =====================================================================
 *
 * <p>The mod used to start in {@code ResolutionScalerClient implements
 * ClientModInitializer}, which registered three Fabric events and then did the
 * work inline. Two of those three things are loader-specific and one is not, and
 * the ForgeGGTU line made the difference matter: Forge starts at a class
 * annotated {@code @Mod} and delivers ticks through {@code TickEvent}, so the
 * registration had to move -- but reading the config, warning about a missing
 * shaderpack and keeping the shaderpack's own anti-aliasing switched off are the
 * same on every loader and must not be written twice.
 *
 * <p>So each source set has a small entry point that Forge or Fabric names, and
 * every one of them calls exactly the three methods below. THE ORDER AND THE
 * MEANING ARE THE CONTRACT:
 *
 * <ol>
 *   <li>{@link #init()} once, while the client is starting;
 *   <li>{@link #onClientStarted()} once, after the client is up -- and only when
 *       {@link #isFirstLaunch()} said so;
 *   <li>{@link #onEndTick(Minecraft)} at the end of every client tick.
 * </ol>
 */
public final class ClientBoot {
   /**
    * Things to run at the end of the next client tick, registered from anywhere.
    *
    * <p>ONE PLACE THAT NEEDS THIS, and it is worth the list: Distant Horizons
    * cannot be configured until its own API is initialised, which happens some
    * ticks after this mod starts. {@code DhCompat} used to register a Fabric tick
    * event of its own for that, which is exactly the kind of loader dependency
    * buried in shared code that this file exists to remove.
    *
    * <p>Copy-on-write because registration happens from the render thread while
    * the list is being walked on the client thread.
    */
   private static final List<Runnable> END_OF_TICK = new CopyOnWriteArrayList<>();

   private static boolean shaderWarningShown;
   private static boolean unsupportedPackWarningShown;
   private static boolean firstLaunch;

   private ClientBoot() {
   }

   /** Run {@code action} at the end of every client tick from now on. */
   public static void runAtEndOfTick(Runnable action) {
      END_OF_TICK.add(action);
   }

   /**
    * Read the config and say what was found. Safe before the window exists --
    * nothing here touches the GPU.
    */
   public static void init() {
      ResolutionScaler.LOGGER.info("ResolutionScaler: client init");
      ResolutionScalerConfig config = ResolutionScalerConfig.get();
      firstLaunch = ResolutionScalerConfig.wasFreshlyCreated();
      ResolutionScaler.LOGGER
         .info(
            "ResolutionScaler: preset={}, upscalingEnabled={}, colorGrading={}, irisLoaded={}",
            new Object[]{config.getPreset(), config.isUpscalingEnabled(), config.getColorGrading(), IrisCompat.isIrisLoaded()}
         );
      // Shift+U / Ctrl+Shift+U / Shift+G / Ctrl+Shift+G -- see Hotkeys.
      HotkeyCompat.register();
   }

   /**
    * True when the config file did not exist before {@link #init()} ran, i.e.
    * this is the player's first launch with the mod. The entry point uses it to
    * decide whether to arrange a {@link #onClientStarted()} call at all.
    */
   public static boolean isFirstLaunch() {
      return firstLaunch;
   }

   /**
    * The client is up and the GPU is available. Only ever called on a first
    * launch, and only to size the settings to the hardware -- see
    * {@link HardwareDetector#runOnFirstLaunch()} for what it does and does not
    * decide on the player's behalf.
    */
   public static void onClientStarted() {
      HardwareDetector.runOnFirstLaunch();
   }

   /** End of a client tick. */
   public static void onEndTick(Minecraft mc) {
      for (Runnable action : END_OF_TICK) {
         action.run();
      }

      // Hotkeys first: they change the config the lines below act on, and they
      // may release a held-back shaderpack sync this very tick.
      HotkeyCompat.poll(mc);
      Hotkeys.onEndTick();
      // After the hotkeys, which may have just synced the pack: "the mod put
      // your shaderpack on the preset's profile, and here is the switch".
      ShaderProfileSync.flushNotice(mc);
      checkShaderWarning(mc);
      // Once, on the first tick with a player after an update reset the
      // settings: a changed picture with no word about why reads as a bug.
      if (mc.player != null && ResolutionScalerConfig.takeResetNotice()) {
         VersionCompat.sendChat(mc.player, Component.translatable("message.resolutionscaler.configReset"));
      }
      // On the tick, never from rendering: it can end in a shaderpack reload.
      // Returns immediately unless the loaded pack has changed, so this also
      // covers the user switching packs mid-session. HELD while a hotkey was
      // pressed in the last second, so that flipping upscaling on and off to
      // compare is one reload at the end rather than one per press.
      if (!Hotkeys.isSettling()) {
         ShaderProfileSync.ensureAntiAliasingDisabled();
      }
      // Same discipline and the same place: self-healing, and free on the ticks
      // where the answer has not changed. See DhCompat#syncDitherFade for why a
      // screen-static 4x4 Bayer grid is the one noise this mod cannot digest.
      DhCompat.syncDitherFade();
   }

   private static void checkShaderWarning(Minecraft mc) {
      ResolutionScalerConfig config = ResolutionScalerConfig.get();
      boolean needsWarning = config.isUpscalingEnabled() && !IrisCompat.isShaderPackInUse();
      if (needsWarning && !shaderWarningShown && mc.player != null) {
         Component message = Component.translatable("message.resolutionscaler.shadersRequired")
            .copy()
            .setStyle(Style.EMPTY.withColor(ChatFormatting.RED).withBold(true));
         VersionCompat.sendChat(mc.player, message);
         shaderWarningShown = true;
      } else if (!needsWarning) {
         shaderWarningShown = false;
      }

      // The temporal path leans on the shaderpack for motion vectors and on it
      // NOT running a temporal pass of its own. Both hold for the packs this mod
      // has been checked against; for anything else the honest thing is to say
      // so and name the setting that avoids it, rather than to quietly force the
      // classic path and leave the player wondering why it looks softer.
      boolean unsupported = config.isUpscalingEnabled()
         && config.isTemporalUpscale()
         && IrisCompat.isShaderPackInUse()
         && !ShaderProfileSync.isCurrentPackSupported();
      if (unsupported && !unsupportedPackWarningShown && mc.player != null) {
         Component message = Component.translatable("message.resolutionscaler.unsupportedPack")
            .copy()
            .setStyle(Style.EMPTY.withColor(ChatFormatting.YELLOW));
         VersionCompat.sendChat(mc.player, message);
         unsupportedPackWarningShown = true;
      } else if (!unsupported) {
         unsupportedPackWarningShown = false;
      }
   }
}
