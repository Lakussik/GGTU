package neoggtu.resolutionscaler.compat;

import neoggtu.resolutionscaler.ResolutionScaler;
import neoggtu.resolutionscaler.client.Hotkeys;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;

/**
 * The two hotkey mappings, U and G, for this Minecraft. What they DO is in
 * {@link Hotkeys}; this file only knows how this version builds, registers and
 * reads a key mapping. One copy per source set, identical signatures.
 *
 * <p>The defaults are written as {@link InputConstants} names, never as numbers:
 * on 26.3 those constants are SDL scancodes (U = 24), everywhere else GLFW key
 * codes (U = 85), and each build inlines its own.
 */
public final class HotkeyCompat {
   private static KeyMapping upscaleKey;
   private static KeyMapping frameGenKey;

   private HotkeyCompat() {
   }

   public static void register() {
      KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath(ResolutionScaler.MOD_ID, "hotkeys"));
      upscaleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.resolutionscaler.upscale", InputConstants.KEY_U, category));
      frameGenKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.resolutionscaler.frameGen", InputConstants.KEY_G, category));
   }

   public static void poll(Minecraft mc) {
      if (upscaleKey == null) {
         return;
      }

      while (upscaleKey.consumeClick()) {
         Hotkeys.onUpscaleKey(mc.hasShiftDown(), mc.hasControlDown(), mc.hasAltDown());
      }

      while (frameGenKey.consumeClick()) {
         Hotkeys.onFrameGenKey(mc.hasShiftDown(), mc.hasControlDown());
      }
   }
}
