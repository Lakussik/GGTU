package neoggtu.resolutionscaler.mixin.client;

import neoggtu.resolutionscaler.render.HandMotion;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.FirstPersonHandsAndItemsRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.FirstPersonHandsAndItemsRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The pose both first-person arms are drawn from, captured for the smooth hand
 * in frame generation -- see HandMotion. At the HEAD of "one arm with its item":
 * walking bob, hurt shake and the arm's lag behind a turning view are applied by
 * then; the swing and equip of each arm are not, and are left out on purpose.
 *
 * <p>{@code require = 0}: if a future version renames this method the hand simply
 * stops being smoothed (HandMotion never gets a pose) instead of the client
 * failing to start.
 */
@Mixin(FirstPersonHandsAndItemsRenderer.class)
public class HandPoseMixin {
   @Inject(method = "submitArmWithItem", at = @At("HEAD"), require = 0)
   private void resolutionScaler$captureHandPose(
      PlayerRenderState player,
      FirstPersonHandsAndItemsRenderState hands,
      float partialTick,
      float pitch,
      InteractionHand hand,
      float swingProgress,
      ItemStack stack,
      float equipProgress,
      PoseStack poseStack,
      SubmitNodeCollector collector,
      int light,
      CallbackInfo ci
   ) {
      // WITH THE MODEL-VIEW IN FRONT: from 1.21.2 the hand's PoseStack starts
      // from inverse(camera rotation) and the model-view carries the rotation
      // back (GameRenderer#renderItemInHand), so the stack alone turns with the
      // view. The product is what the hand's vertices are really moved by.
      HandMotion.capture(RenderSystem.getModelViewStack(), poseStack.last().pose());
   }
}
