package neoggtu.resolutionscaler.compat;

public record DhSettings(
   int chunkRenderDistance,
   String maxHorizontalResolution,
   String verticalQuality,
   String horizontalQuality,
   float overdrawPreventionRadius,
   boolean caveCulling
) {
}
