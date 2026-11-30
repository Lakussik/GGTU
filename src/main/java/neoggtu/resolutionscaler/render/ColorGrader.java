package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScalerConfig;

public final class ColorGrader {
   private static final ColorGradeParams FANTASY = ColorGradeParams.simple(1.15F, 0.97F, 0.03F, 1.05F, 1.02F, 0.95F);
   private static final ColorGradeParams REALISTIC = ColorGradeParams.simple(0.92F, 1.12F, 0.0F, 0.97F, 0.99F, 1.05F);
   private static final ColorGradeParams CINEMATIC = new ColorGradeParams(
      0.95F, 1.08F, 0.0F, 1.0F, 1.0F, 1.0F, -0.05F, 0.02F, 0.08F, 0.3F, 0.05F, 0.02F, -0.03F, 0.35F, 0.0F, 1.0F
   );
   private static final ColorGradeParams NEON = new ColorGradeParams(
      1.2F, 1.05F, 0.0F, 1.0F, 1.0F, 1.0F, 0.1F, 0.0F, 0.2F, 0.0F, 0.0F, 0.2F, 0.2F, 0.0F, 0.35F, 0.55F
   );
   /**
    * The one style here that is asked for as a FUNCTION rather than a look: see
    * into caves and night without dragging the game's brightness slider (which
    * lifts the whole picture and washes out the sky along with the cave).
    *
    * <p>Lift lives in the SHADOW-ZONE tint, not in {@code brightness}: the zone
    * weight is {@code 1 - smoothstep(0, 0.5, luma)} in mcas.fsh, so it is 1 at
    * black, gone by half brightness, and daylight is left alone. Cave pixels sit
    * at 0.02..0.08, so +0.055 roughly doubles them -- visible, and nowhere near
    * the flat gray that a global add gives.
    *
    * <p>Blue-leaning lift (0.050 / 0.055 / 0.070) for two reasons: it is what
    * moonlight and skylight bounce actually look like, and an equal-channel add
    * dilutes the saturation of exactly the pixels it touches. The 1.08
    * saturation pays that back; contrast 0.98 keeps the newly-visible detail
    * from being crushed straight back down by the contrast step, which runs
    * BEFORE the zone add.
    *
    * <p>No S-curve here on purpose -- it deepens shadows, which is the opposite
    * of the whole point.
    */
   private static final ColorGradeParams NIGHT = new ColorGradeParams(
      1.08F, 0.98F, 0.0F, 1.0F, 1.0F, 1.0F, 0.05F, 0.055F, 0.07F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F
   );
   /**
    * Golden-hour warmth, and the gap the other four left: FANTASY is saturation
    * with a barely-warm tint, REALISTIC is cool, CINEMATIC is a teal-and-orange
    * SPLIT (cool shadows against warm highlights), NEON is purple/cyan. None of
    * them is simply warm.
    *
    * <p>Warmth is a plain per-channel tint (1.05 / 1.00 / 0.94) rather than a
    * split-tone, so it reads the same in shade as in sun and does not fight
    * CINEMATIC's territory. The 0.03/0.015/0 highlight tint puts the gold where
    * the light is; filmic 0.15 exists BECAUSE of it -- the tint pushes bright
    * pixels toward 1.0 and the ACES roll-off keeps a lit sandstone wall or the
    * sun's disc from clipping to a flat white blob. S-curve 0.12 restores the
    * bite the roll-off takes back out.
    */
   private static final ColorGradeParams WARM = new ColorGradeParams(
      1.06F, 1.04F, 0.0F, 1.05F, 1.0F, 0.94F, 0.0F, 0.0F, 0.0F, 0.12F, 0.03F, 0.015F, 0.0F, 0.15F, 0.0F, 1.0F
   );

   private ColorGrader() {
   }

   public static ColorGradeParams paramsFor(ResolutionScalerConfig.ColorGradingPreset preset) {
      return switch (preset) {
         case FANTASY -> FANTASY;
         case REALISTIC -> REALISTIC;
         case CINEMATIC -> CINEMATIC;
         case NEON -> NEON;
         case NIGHT -> NIGHT;
         case WARM -> WARM;
         default -> ColorGradeParams.IDENTITY;
      };
   }
}
