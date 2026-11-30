package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.compat.VersionCompat;

/**
 * Keeps the previous frame's low-res depth and shading so the accumulator can
 * ask whether a pixel's history is about a surface that was actually visible.
 * See geom.fsh for the layout and for why the depth is dilated and log-encoded.
 *
 * <p>=====================================================================
 * WHY A DEDICATED PASS AND NOT A SECOND OUTPUT OF AN EXISTING ONE
 * =====================================================================
 *
 * <p>This Minecraft's {@code TextureFormat} has no multiple-render-target
 * support, so nothing that already runs can emit a second buffer alongside its
 * colour. The choice is therefore between one extra LOW-RES pass and not having
 * a disocclusion test at all. At a 0.70 render scale on 1440p that pass is 1.8M
 * pixels of fourteen texel fetches and no arithmetic worth the name -- against
 * the 3.7M pixels of the accumulate pass it sits next to.
 *
 * <p>THE DILATION IS DELIBERATELY DUPLICATED HERE rather than moved out of
 * accumulate.fsh. Folding it in would be a net saving -- accumulate spends nine
 * FULL-RES depth fetches on it, this pass would spend nine LOW-RES ones and hand
 * over the answer -- but it would also mean rewriting the reprojection in the
 * same build as the feature that depends on it, and this shader's history is a
 * long list of two correct changes being wrong together. It is written up as the
 * next optimisation instead.
 */
public final class GeometryHistory {
   /** vec4 Params. */
   private static final int GEOM_INFO_BYTES = 16;
   private static Tex textureA;
   private static TexView viewA;
   private static Tex textureB;
   private static TexView viewB;
   private static int width = -1;
   private static int height = -1;
   private static boolean writingA = true;
   private static boolean hasPrevious;
   private static UboRing infoBuffer;

   private GeometryHistory() {
   }

   /**
    * Records this frame and returns the record made LAST frame.
    *
    * @param colorView the same low-res colour the accumulator will read -- the
    *                  DENOISED one where the denoiser ran. The shading-change
    *                  test compares a luma written here against a luma computed
    *                  there, so they have to come from the same image.
    * @return the previous frame's record, or {@code null} on the first frame
    *         after a start or a resize, when there is nothing to compare with.
    */
   public static TexView capture(TexView depthView, TexView colorView, int lowWidth, int lowHeight, float handMax) {
      if (depthView == null) {
         release();
         return null;
      }

      boolean resized = ensure(lowWidth, lowHeight);
      ensureBuffer();
      TexView write = writingA ? viewA : viewB;
      TexView read = writingA ? viewB : viewA;
      Encoder encoder = GpuCompat.encoder();
      Sampler nearest = GpuCompat.sampler(Filter.NEAREST);

      try (MappedBuffer mapped = GpuCompat.map(encoder, infoBuffer.next())) {
         GpuCompat.std140(mapped.data()).putVec4(lowWidth, lowHeight, handMax, VersionCompat.isReversedDepth() ? 1.0F : 0.0F);
      }

      GpuTimer.begin(GpuTimer.SPAN_GEOM);

      try (Pass pass = GpuCompat.pass(encoder, () -> "ResolutionScaler geometry history", write)) {
         pass.setPipeline(ResolutionScalerPipelines.GEOM);
         // texelFetch only, and the depth/luma pair is BYTE-PACKED besides -- a
         // linear filter would interpolate the two halves of the depth
         // independently, which is not an approximation of anything.
         pass.bindTexture("DepthSampler", depthView, nearest);
         pass.bindTexture("ColorSampler", colorView, nearest);
         pass.setUniform("GeomInfo", infoBuffer.current());
         GpuCompat.draw(pass, 3);
      }

      GpuTimer.end(GpuTimer.SPAN_GEOM);
      writingA = !writingA;
      boolean usable = hasPrevious && !resized;
      hasPrevious = true;
      return usable ? read : null;
   }

   /**
    * The record {@link #capture} just wrote, i.e. THIS frame's geometry.
    *
    * <p>{@code capture} flips the ping-pong before returning, so the target it
    * drew into is the one now marked for reading. Returns null when the pass has
    * never run, which is the same condition its own return value reports.
    *
    * <p>The accumulator needs this for two things it used to do the hard way:
    * the dilation winner, which it recomputed per output pixel, and the current
    * half of the coverage test.
    */
   public static TexView current() {
      if (textureA == null) {
         return null;
      }

      return writingA ? viewB : viewA;
   }

   public static void release() {
      if (textureA != null) {
         viewA.close();
         textureA.close();
         viewB.close();
         textureB.close();
         textureA = null;
         viewA = null;
         textureB = null;
         viewB = null;
         width = -1;
         height = -1;
      }

      hasPrevious = false;
   }

   private static boolean ensure(int w, int h) {
      if (textureA != null && width == w && height == h) {
         return false;
      }

      if (textureA != null) {
         viewA.close();
         textureA.close();
         viewB.close();
         textureB.close();
      }

      textureA = GpuCompat.createTexture(() -> "resolutionscaler_geom_a", TexFmt.RGBA8, w, h);
      viewA = GpuCompat.view(textureA);
      textureB = GpuCompat.createTexture(() -> "resolutionscaler_geom_b", TexFmt.RGBA8, w, h);
      viewB = GpuCompat.view(textureB);
      width = w;
      height = h;
      writingA = true;
      hasPrevious = false;
      return true;
   }

   private static void ensureBuffer() {
      if (infoBuffer == null) {
         infoBuffer = new UboRing(() -> "resolutionscaler_geom_info", GEOM_INFO_BYTES);
      }
   }
}
