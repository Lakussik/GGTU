package neoggtu.resolutionscaler.render;

public record FxaaTuning(float edgeThreshold, float subpixelQuality) {
   public static final FxaaTuning DEFAULT = new FxaaTuning(0.125F, 0.4F);
}
