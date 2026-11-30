package neoggtu.resolutionscaler.mixin.client;

import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SkyRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * The sky renderer LevelRenderer keeps between frames, so that
 * {@link neoggtu.resolutionscaler.compat.VersionCompat#syncSkyRenderTarget}
 * can throw it away when it has gone stale.
 *
 * <p>=====================================================================
 * WHY THIS EXISTS -- THE 26.2 CRASH OF 2026-09-06
 * =====================================================================
 *
 * <p>26.2 gave {@code SkyRenderer} a {@code private final RenderTarget
 * renderTarget} field, filled once from {@code gameRenderer.mainRenderTarget()}
 * in {@code LevelRenderer#addSkyPass} and then used by all eight of its draw
 * methods. On 1.21.11 and 26.1.2 the same methods read
 * {@code Minecraft.getMainRenderTarget()} LIVE on every call -- checked in the
 * bytecode of all three versions, which is what makes this a 26.2-only problem.
 *
 * <p>That field is the one place in the whole client that remembers WHICH target
 * the world is drawn into, and this mod's entire upscaling path works by
 * substituting a smaller one for the duration of the level render. So the sky
 * renderer captures whatever happened to be installed the first time a sky was
 * drawn, and keeps it after that target has been destroyed:
 *
 * <pre>
 *   NullPointerException: Cannot invoke "GpuTextureView.getWidth(int)"
 *       because "colorTexture" is null
 *     at CommandEncoder.createRenderPass(CommandEncoder.java:59)
 *     at SkyRenderer.renderSkyDisc(SkyRenderer.java:249)
 * </pre>
 *
 * <p>-- the crash the player hit one second after switching upscaling off, which
 * is exactly when {@code WorldRenderHook} destroys the low-resolution world
 * target it had handed over. Vanilla only rebuilds the sky renderer on a resource
 * reload ({@code LevelExtractor#onResourceManagerReload} is the sole writer of
 * {@code shouldResetSkyRenderer}), so nothing else was ever going to notice.
 *
 * <p>The crash is only half of it. Had the first sky pass instead happened with
 * upscaling OFF, the cached target would be the full-resolution one and every
 * later upscaled frame would have drawn its sky into a target the upscale then
 * overwrote -- a world with no sky in it, and no crash to point at the cause.
 * Both cases are the same bug: a captured target that outlived the swap.
 *
 * <p>SHARED ACROSS ALL THREE VERSIONS on purpose. The field is spelled the same
 * and holds the same type on 1.21.11, 26.1.2 and 26.2, so one accessor compiles
 * and applies everywhere and the shared {@code resolutionscaler.mixins.json} does
 * not have to grow a version-specific entry. Only the 26.2 {@code VersionCompat}
 * ever calls it; the other two have nothing to fix.
 */
@Mixin(LevelRenderer.class)
public interface LevelRendererAccessor {
   @Accessor("skyRenderer")
   SkyRenderer resolutionScaler$getSkyRenderer();

   /** {@code @Mutable} defensively: the field is not final on any version this mod builds for, and a future one making it final would otherwise be a startup failure rather than a compile one. */
   @Accessor("skyRenderer")
   @Mutable
   void resolutionScaler$setSkyRenderer(SkyRenderer skyRenderer);
}
