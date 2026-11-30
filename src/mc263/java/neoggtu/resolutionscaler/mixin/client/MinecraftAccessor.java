package neoggtu.resolutionscaler.mixin.client;

import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Write access to the field the world renderer draws into -- the 26.2 copy, and
 * the reason this interface had to be split per version.
 *
 * <p>THE FIELD MOVED FROM {@code Minecraft} TO {@code GameRenderer}, and that was
 * not deduced from the field list but from vanilla's own present: inside
 * {@code Minecraft.renderFrame} the image handed to the window surface is
 * {@code gameRenderer.mainRenderTarget().getColorTextureView()}. {@code Minecraft}
 * has no {@code RenderTarget} member at all on this version.
 *
 * <p>The class name and both method names are deliberately unchanged, so the
 * shared {@code resolutionscaler.mixins.json} entry and every caller stay shared;
 * the cast that picks the right object is in
 * {@link neoggtu.resolutionscaler.compat.VersionCompat#setMainTarget}.
 *
 * <p>{@code @Mutable} matters more here than it did before: the field is
 * {@code private final} on GameRenderer, where on Minecraft it was merely private.
 */
@Mixin(GameRenderer.class)
public interface MinecraftAccessor {
   @Accessor("mainRenderTarget")
   RenderTarget resolutionScaler$getMainRenderTargetRaw();

   @Accessor("mainRenderTarget")
   @Mutable
   void resolutionScaler$setMainRenderTarget(RenderTarget var1);
}
