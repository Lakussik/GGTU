package neoggtu.resolutionscaler.render;

public record McasTuning(float edgeLow, float edgeHigh, float edgeSuppression, float noiseLow, float noiseHigh, float noiseSuppression) {
   public static final McasTuning DEFAULT = new McasTuning(0.08F, 0.35F, 0.9F, 0.01F, 0.06F, 0.85F);
}
