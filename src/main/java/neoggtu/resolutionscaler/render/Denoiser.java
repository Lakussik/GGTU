package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScalerConfig;
import neoggtu.resolutionscaler.compat.VersionCompat;

/**
 * Cross-bilateral pass over the LOW-RES world colour, aimed at the sampling
 * noise a shaderpack leaves in it -- reflections, soft shadows, volumetric light,
 * ambient occlusion. See denoise.fsh for what such a filter can and cannot
 * separate, and why it runs here rather than after the upscale.
 *
 * <p>The pass is skipped entirely at zero strength, and the target is freed with
 * it: at 0.70 of 1440p this is about 7 MB, and a player with no shaderpack has no
 * use for either.
 */
public final class Denoiser {
   /** vec4 Params + vec4 Params2. Two vec4s in std140 are 32 bytes flat. */
   private static final int DENOISE_INFO_BYTES = 32;
   private static Tex texture;
   private static TexView view;
   private static int width = -1;
   private static int height = -1;
   private static UboRing infoBuffer;

   private Denoiser() {
   }

   /**
    * @return the denoised low-res colour, or {@code colorView} itself when the
    *         pass is off -- so the caller can hand the result straight on
    *         without knowing whether anything happened.
    * @param strength    the gate on GEOMETRY, where noise and texture are the
    *                    same thing in one frame and the gate must stay narrow.
    * @param skyStrength the gate where there is no geometry at all -- the sky and
    *                    whatever the pack drew over it. Independent because the
    *                    safety argument that keeps the first one small does not
    *                    exist there; see the sky section of denoise.fsh.
    */
   public static TexView filter(TexView colorView, TexView depthView, int lowWidth, int lowHeight, float strength, float skyStrength) {
      // Depth is the guide, and without it the filter is a plain blur that
      // crosses every silhouette in the frame -- and it is also what tells the
      // sky from the world, so without it neither half can run. Better to do
      // nothing.
      // BOTH HALVES AT ZERO NOW SKIPS THE PASS OUTRIGHT, 2026-09-20. It used to
      // run anyway whenever a diagnostic map was on, because "the pass does
      // nothing here" was the question being asked; the maps are gone with the
      // release cleanup, and with them the last reason to dispatch a full low-res
      // pass that is known in advance to return its input.
      if ((strength <= 0.0F && skyStrength <= 0.0F) || depthView == null) {
         release();
         return colorView;
      }

      ensure(lowWidth, lowHeight);
      ensureBuffer();
      Encoder encoder = GpuCompat.encoder();
      Sampler nearest = GpuCompat.sampler(Filter.NEAREST);

      // One vec4 a frame. Not worth a cache guard: the strength is a live slider
      // and the size changes on resize, so the guard would be most of the write.
      try (MappedBuffer mapped = GpuCompat.map(encoder, infoBuffer.next())) {
         GpuCompat.std140(mapped.data())
            .putVec4(lowWidth, lowHeight, strength, skyStrength)
            // .z PROTECTS STRUCTURE INSIDE THE SKY REGION, and it exists because
            // Distant Horizons composites colour without depth: its LOD terrain
            // arrives at depth 1.0, passes the sky test, and was getting a gate
            // fifteen times wider than geometry gets. See denoise.fsh.
            .putVec4(
               // .x carried the diagnostic mode; empty since the release
               // cleanup, and kept so the std140 layout does not shift.
               0.0F,
               VersionCompat.isReversedDepth() ? 1.0F : 0.0F,
               ResolutionScalerConfig.get().getSkyDetailGuardPercent() * 0.01F,
               0.0F
            );
      }

      GpuTimer.begin(GpuTimer.SPAN_DENOISE);

      try (Pass pass = GpuCompat.pass(encoder, () -> "ResolutionScaler denoise", view)) {
         pass.setPipeline(ResolutionScalerPipelines.DENOISE);
         // texelFetch only, both of them: NEAREST is the honest description, and
         // a LINEAR filter on a depth view is a driver-compat risk besides.
         pass.bindTexture("ColorSampler", colorView, nearest);
         pass.bindTexture("DepthSampler", depthView, nearest);
         pass.setUniform("DenoiseInfo", infoBuffer.current());
         GpuCompat.draw(pass, 3);
      }

      GpuTimer.end(GpuTimer.SPAN_DENOISE);
      return view;
   }

   public static void release() {
      if (texture != null) {
         view.close();
         texture.close();
         texture = null;
         view = null;
         width = -1;
         height = -1;
      }
   }

   private static void ensure(int w, int h) {
      if (texture != null && width == w && height == h) {
         return;
      }

      if (texture != null) {
         view.close();
         texture.close();
      }

      texture = GpuCompat.createTexture(() -> "resolutionscaler_denoise", TexFmt.RGBA8, w, h);
      view = GpuCompat.view(texture);
      width = w;
      height = h;
   }

   private static void ensureBuffer() {
      if (infoBuffer == null) {
         infoBuffer = new UboRing(() -> "resolutionscaler_denoise_info", DENOISE_INFO_BYTES);
      }
   }
}
