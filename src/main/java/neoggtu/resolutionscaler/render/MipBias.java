package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScaler;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;

public final class MipBias {
   /**
    * {@code GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT} (0x84FF) -- the driver's ceiling.
    * Core only since GL 4.6, so at the 3.3 this mod targets it is still an
    * extension and has to be asked for rather than assumed, even though every
    * desktop driver of the last two decades has it.
    *
    * <p>Its companion, the per-sampler {@code GL_TEXTURE_MAX_ANISOTROPY_EXT},
    * moved into {@link GpuCompat} together with the code that writes it: WHICH
    * samplers the game has is a per-Minecraft question, and on 1.20.1 there are
    * no sampler objects at all. The QUERY stays here because it asks the driver
    * and not Minecraft, and is the same call on every version.
    */
   private static final int MAX_TEXTURE_MAX_ANISOTROPY = 34047;
   // log2(renderScale) alone only restores the texel density the lower render
   // resolution took away: textures end up no blurrier than at native, but no
   // sharper either. A small extra negative stop pushes genuinely
   // higher-frequency texture content through the pipeline, which is what makes
   // block/stone texture read as detail rather than mush.
   //
   // FSR2/DLSS docs recommend a full -1.0 here, but those assume a
   // float-precision accumulator with per-pixel locks. With this mod's 8-bit
   // history a full stop pushes distant textures past what the accumulator can
   // resolve, and unresolvable high frequency reads as shimmer, not detail --
   // that is what -0.5 did on 2026-08-12.
   //
   // The extra stop is a CONFIG VALUE now (ResolutionScalerConfig#taauMipBias),
   // passed in per call. That 2026-08-12 verdict was reached while the temporal
   // path could not resolve anything -- three separate defects, all found and
   // fixed on 2026-08-14 -- so it has to be re-measured rather than trusted, and
   // this method already re-uploads whenever the value changes, which makes the
   // sweep a live A/B instead of a rebuild each step.
   private static final float MIN_BIAS = -2.5F;
   private static Float lastBias;
   private static Float lastAnisotropy;
   /** The sampler set the current bias was applied to. See applyNow. */
   private static Object lastSamplerSet;
   private static boolean loggedUnavailable;
   private static float hardwareMaxAnisotropy = -1.0F;

   private MipBias() {
   }

   /**
    * @param anisotropy anisotropic filtering to request on the same samplers,
    *                   as a sample count. 1 is off.
    *
    *                   <p>WHY IT BELONGS NEXT TO THE MIP BIAS, and not as an
    *                   unrelated nicety: the two are opposite halves of the same
    *                   trade. A negative LOD bias buys texture detail by asking
    *                   the hardware for a sharper mip than the pixel footprint
    *                   justifies, and on a surface seen at a grazing angle --
    *                   ground, water, the far side of a hill, which is most of a
    *                   Minecraft horizon -- that footprint is long and thin, so
    *                   the bias adds aliasing along the long axis faster than it
    *                   adds detail. Anisotropic filtering is the only thing that
    *                   resolves the long axis without blurring the short one, so
    *                   it is what makes the bias affordable.
    *
    *                   <p>DEFAULT OFF, and that is not timidity. Minecraft packs
    *                   its blocks into one atlas, and an anisotropic footprint is
    *                   free to run off the edge of a sprite into its neighbour --
    *                   the seams and dark lines OptiFine's AF option was famous
    *                   for. Whether this build's atlas padding survives it is an
    *                   observation, not a derivation, so it ships as a slider
    *                   that starts at zero.
    */
   public static void apply(boolean enabled, float renderScale, float extraBias, int anisotropy) {
      float target = 0.0F;
      if (enabled) {
         target = (float)(Math.log(renderScale) / Math.log(2.0)) + extraBias;
         if (target < MIN_BIAS) {
            target = MIN_BIAS;
         }

         if (target > 0.0F) {
            target = 0.0F;
         }
      }

      float aniso = enabled ? Math.max(1.0F, Math.min(hardwareMaxAnisotropy(), anisotropy)) : 1.0F;
      // WHAT THE TOKEN IS FOR: the game can rebuild its samplers (a resource
      // reload does it), and a rebuilt sampler has vanilla's defaults again. The
      // token changes identity when that happens, so the bias goes back on
      // without anything having to notice the reload itself. What the token IS
      // belongs to the version -- on 1.21.11 it is blaze3d's sampler cache, and
      // 1.20.1 has no such object at all.
      Object samplers = GpuCompat.samplerSetToken();
      if (samplers == null) {
         return;
      }

      if (samplers != lastSamplerSet || lastBias == null || lastBias != target || lastAnisotropy == null || lastAnisotropy != aniso) {
         int applied = GpuCompat.applyLodBias(target, aniso, hardwareMaxAnisotropy() > 1.0F);
         if (applied == 0) {
            if (!loggedUnavailable) {
               ResolutionScaler.LOGGER.info("ResolutionScaler: mip-bias недоступен (не GL backend / сэмплеры ещё не созданы)");
               loggedUnavailable = true;
            }
         } else {
            lastSamplerSet = samplers;
            lastBias = target;
            lastAnisotropy = aniso;
            ResolutionScaler.LOGGER.info(
               "ResolutionScaler: mip-bias {}, анизотропия {}x применены к {} сэмплерам", target, aniso, applied
            );
         }
      }
   }

   /**
    * Highest anisotropy this driver will accept, queried once. Returns 1 when the
    * extension is missing, which turns every call site into a no-op without a
    * second flag to keep in sync.
    */
   private static float hardwareMaxAnisotropy() {
      if (hardwareMaxAnisotropy < 0.0F) {
         float max = 1.0F;

         try {
            if (GL.getCapabilities().GL_EXT_texture_filter_anisotropic) {
               max = Math.max(1.0F, GL11.glGetFloat(MAX_TEXTURE_MAX_ANISOTROPY));
            }
         } catch (Throwable ignored) {
            max = 1.0F;
         }

         hardwareMaxAnisotropy = max;
         ResolutionScaler.LOGGER.info("ResolutionScaler: максимальная анизотропия драйвера {}x", max);
      }

      return hardwareMaxAnisotropy;
   }
}
