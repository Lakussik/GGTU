package neoggtu.resolutionscaler.render;

public record ColorGradeParams(
   float saturation,
   float contrast,
   float brightness,
   float tintR,
   float tintG,
   float tintB,
   float shadowTintR,
   float shadowTintG,
   float shadowTintB,
   float sCurve,
   float highlightTintR,
   float highlightTintG,
   float highlightTintB,
   float filmic,
   float glowStrength,
   float glowThreshold
) {
   public static final ColorGradeParams IDENTITY = simple(1.0F, 1.0F, 0.0F, 1.0F, 1.0F, 1.0F);

   public static ColorGradeParams simple(float saturation, float contrast, float brightness, float tintR, float tintG, float tintB) {
      return new ColorGradeParams(saturation, contrast, brightness, tintR, tintG, tintB, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F);
   }
}
