package neoggtu.resolutionscaler.client;

import neoggtu.resolutionscaler.ResolutionScalerConfig;
import neoggtu.resolutionscaler.compat.ShaderProfileSync;
import neoggtu.resolutionscaler.compat.VersionCompat;
import neoggtu.resolutionscaler.render.CompareView;
import neoggtu.resolutionscaler.render.FailSafe;
import neoggtu.resolutionscaler.render.FrameGenHudContent;
import neoggtu.resolutionscaler.render.TemporalJitter;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/**
 * THE HOTKEYS -- 2026-09-23, asked for with these exact bindings:
 *
 * <ul>
 *   <li>Shift+U -- upscaling on / off;
 *   <li>Ctrl+Shift+U -- next upscaling preset;
 *   <li>Shift+G -- frame generation on / off;
 *   <li>Ctrl+Shift+G -- next generation multiplier;
 *   <li>Alt+U -- before/after split, added 2026-10-01 (see CompareView).
 * </ul>
 *
 * <p>Two key mappings, U and G, registered per version by
 * {@code compat.HotkeyCompat} (the KeyMapping API differs between the five
 * lines, and on 26.3 the key codes are SDL scancodes rather than GLFW ones), so
 * both show up in the vanilla Controls screen and can be rebound there. The
 * MODIFIERS are read here, at the click: plain U or G does nothing, so the
 * mappings cannot collide with anything that uses those letters alone.
 *
 * <p>Clicks are drained on the client tick, from the mapping's own click
 * counter, so a tap shorter than a tick is not lost; and vanilla does not feed
 * key mappings while a screen is open, so typing in chat cannot flip a setting.
 *
 * <p>=====================================================================
 * THE SHADERPACK IS SYNCED ONCE, AFTER THE KEYS STOP
 * =====================================================================
 *
 * <p>Both switches reach the shaderpack: a preset selects the pack's own
 * quality profile ({@link ShaderProfileSync#syncPreset}), and upscaling on/off
 * decides whether the pack's anti-aliasing is disabled
 * ({@link ShaderProfileSync#ensureAntiAliasingDisabled}). Either one ends in an
 * Iris reload, which is a pause of a second or more. Cycling three presets to
 * reach the one wanted would otherwise be three reloads in a row, so the pack
 * work is held back until {@link #SETTLE_TICKS} have passed without a hotkey,
 * then done once -- see {@link #isSettling} and {@link #onEndTick}.
 */
public final class Hotkeys {
   /** One second of quiet before the shaderpack is touched. */
   private static final int SETTLE_TICKS = 20;
   private static final ResolutionScalerConfig.Preset[] PRESET_CYCLE = {
      ResolutionScalerConfig.Preset.QUALITY,
      ResolutionScalerConfig.Preset.BALANCED,
      ResolutionScalerConfig.Preset.PERFORMANCE,
      ResolutionScalerConfig.Preset.CUSTOM
   };
   private static final ResolutionScalerConfig.FrameGenMode[] GENERATION_CYCLE = {
      ResolutionScalerConfig.FrameGenMode.AUTO,
      ResolutionScalerConfig.FrameGenMode.X2,
      ResolutionScalerConfig.FrameGenMode.X3,
      ResolutionScalerConfig.FrameGenMode.X4
   };

   /** What Shift+G turns back on: the last multiplier that was in use. */
   private static ResolutionScalerConfig.FrameGenMode lastGenerationMode;
   private static int settleTicks;
   private static boolean presetSyncPending;

   private Hotkeys() {
   }

   /** The U mapping was clicked. */
   public static void onUpscaleKey(boolean shift, boolean control, boolean alt) {
      if (alt && !shift && !control) {
         // Alt+U, 2026-10-01: the before/after split -- see CompareView. Session
         // only and not a setting, so nothing is saved and the pack is not touched.
         if (refuseAfterFailure()) {
            return;
         }

         if (!ResolutionScalerConfig.get().isUpscalingEnabled() && !CompareView.isEnabled()) {
            // Nothing to compare: with the upscaler off the frame is native.
            show(Component.translatable("message.resolutionscaler.hotkey.compareNeedsUpscaling"));
            return;
         }

         show(Component.translatable(
            CompareView.toggle() ? "message.resolutionscaler.hotkey.compareOn" : "message.resolutionscaler.hotkey.compareOff"
         ));
         return;
      }

      if (alt) {
         return;
      }

      if (!shift && control) {
         // Ctrl+U, DIAGNOSTIC (2026-09-27): force the jitter order for an A/B
         // at an unchanged frame rate. Session only -- see
         // TemporalJitter#cycleForcedOrder. Only with the performance overlay
         // on (2026-09-30): a player pressing Ctrl+U by accident should not be
         // left with a forced order and no idea why the picture changed.
         if (!ResolutionScalerConfig.get().isPerformanceOverlayEnabled()) {
            return;
         }

         int forced = TemporalJitter.cycleForcedOrder();
         show(Component.translatable(
            "message.resolutionscaler.hotkey.jitterOrder",
            forced < 0
               ? Component.translatable("message.resolutionscaler.hotkey.jitterOrderAuto")
               : Component.translatable(FrameGenHudContent.orderKey(forced))
         ));
         return;
      }

      if (!shift || refuseAfterFailure()) {
         return;
      }

      ResolutionScalerConfig config = ResolutionScalerConfig.get();
      if (control) {
         ResolutionScalerConfig.Preset next = next(PRESET_CYCLE, config.getPreset());
         config.setPreset(next);
         // A preset nobody can see is not a choice: switching presets with the
         // upscaler off turns it on, so the key always shows its result.
         // The preset no longer picks the shaderpack's profile -- the video card
         // does (2026-09-28, see ShaderProfileSync#syncToGpu) -- so only the
         // upscaler coming ON with this key is a reason to sync.
         if (!config.isUpscalingEnabled()) {
            presetSyncPending = true;
         }

         config.setUpscalingEnabled(true);
         show(Component.translatable("message.resolutionscaler.hotkey.preset", presetName(next)));
      } else {
         boolean enabled = !config.isUpscalingEnabled();
         config.setUpscalingEnabled(enabled);
         // Switching the upscaler on is one of the two moments the pack is put
         // on the video card's profile (see ShaderProfileSync#syncToGpu). Switching
         // it off needs nothing here: the sync is gated on the upscaler, so a
         // pending one that finds it off again simply does nothing.
         if (enabled) {
            presetSyncPending = true;
         }
         show(
            enabled
               ? Component.translatable("message.resolutionscaler.hotkey.upscaleOn", presetName(config.getPreset()))
               : Component.translatable("message.resolutionscaler.hotkey.upscaleOff")
         );
      }

      committed(config);
   }

   /** The G mapping was clicked. */
   public static void onFrameGenKey(boolean shift, boolean control) {
      if (!shift || refuseAfterFailure()) {
         return;
      }

      ResolutionScalerConfig config = ResolutionScalerConfig.get();
      ResolutionScalerConfig.FrameGenMode current = config.getFrameGenMode();
      if (current != ResolutionScalerConfig.FrameGenMode.OFF) {
         lastGenerationMode = current;
      }

      ResolutionScalerConfig.FrameGenMode target;
      if (control) {
         // Like the preset key: cycling from OFF starts at the first multiplier,
         // and cycling always leaves generation on.
         target = current == ResolutionScalerConfig.FrameGenMode.OFF ? GENERATION_CYCLE[0] : next(GENERATION_CYCLE, current);
      } else if (current == ResolutionScalerConfig.FrameGenMode.OFF) {
         target = lastGenerationMode != null ? lastGenerationMode : GENERATION_CYCLE[0];
      } else {
         target = ResolutionScalerConfig.FrameGenMode.OFF;
      }

      config.setFrameGenMode(target);
      show(
         target == ResolutionScalerConfig.FrameGenMode.OFF
            ? Component.translatable("message.resolutionscaler.hotkey.frameGenOff")
            : Component.translatable(
               "message.resolutionscaler.hotkey.frameGenOn",
               Component.translatable("option.resolutionscaler.frameGenMode." + target.name().toLowerCase(Locale.ROOT))
            )
      );
      committed(config);
   }

   /**
    * Whether a hotkey changed something less than {@link #SETTLE_TICKS} ago.
    * While true the per-tick shaderpack sync in {@code ClientBoot} holds off.
    */
   public static boolean isSettling() {
      return settleTicks > 0;
   }

   /** Called once per client tick, BEFORE the shaderpack sync it may release. */
   public static void onEndTick() {
      if (settleTicks > 0 && --settleTicks == 0 && presetSyncPending) {
         presetSyncPending = false;
         // The same call the settings screen makes on save, and announced for
         // the same reason: a key press is what changed the pack.
         ShaderProfileSync.syncToGpu(true);
      }
   }

   private static void committed(ResolutionScalerConfig config) {
      config.save();
      settleTicks = SETTLE_TICKS;
   }

   /**
    * After the fail-safe has tripped the frame path is off for the session
    * whatever the config says, so a key that "turned it on" would lie. Say so
    * instead of pretending.
    */
   private static boolean refuseAfterFailure() {
      if (FailSafe.isTripped()) {
         show(Component.translatable("message.resolutionscaler.hotkey.failSafe"));
         return true;
      }

      return false;
   }

   private static Component presetName(ResolutionScalerConfig.Preset preset) {
      return Component.translatable("option.resolutionscaler.preset." + preset.name().toLowerCase(Locale.ROOT));
   }

   private static <T> T next(T[] cycle, T current) {
      for (int i = 0; i < cycle.length; i++) {
         if (cycle[i] == current) {
            return cycle[(i + 1) % cycle.length];
         }
      }

      return cycle[0];
   }

   /** Above the hotbar, where vanilla puts "now playing" -- not the chat. */
   private static void show(Component message) {
      Minecraft mc = Minecraft.getInstance();
      if (mc != null && mc.gui != null) {
         VersionCompat.showActionBar(mc, message);
      }
   }
}
