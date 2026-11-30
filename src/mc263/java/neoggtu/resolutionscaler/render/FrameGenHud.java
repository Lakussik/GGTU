package neoggtu.resolutionscaler.render;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * The 26.1.2 half of the frame overlay. Minecraft replaced the HUD's
 * immediate-mode {@code GuiGraphics} with a render-state extractor: an element
 * no longer draws, it CONTRIBUTES to the state the GUI renderer will draw from,
 * and the entry point is extractRenderState rather than render.
 *
 * <p>For text that is a rename and nothing more -- extractor.text() takes the
 * same font, string, position and colour that drawString did -- so everything
 * the overlay actually says stays in {@link FrameGenHudContent}, shared.
 */
public final class FrameGenHud implements HudElement {
   @Override
   public void extractRenderState(GuiGraphicsExtractor extractor, DeltaTracker tickCounter) {
      Minecraft mc = Minecraft.getInstance();
      FrameGenHudContent.collect(mc, extractor.guiWidth(), (text, x, y) -> extractor.text(mc.font, text, x, y, -1));
   }
}
