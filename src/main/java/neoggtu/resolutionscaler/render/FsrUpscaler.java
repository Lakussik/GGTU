package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScalerConfig;
import com.mojang.blaze3d.pipeline.RenderTarget;

public final class FsrUpscaler {
   private static Tex intermediateTexture;
   private static TexView intermediateView;
   private static int intermediateWidth = -1;
   private static int intermediateHeight = -1;
   private static Tex fxaaTexture;
   private static TexView fxaaView;
   private static int fxaaWidth = -1;
   private static int fxaaHeight = -1;
   /**
    * Scratch for {@link #postProcessInPlace}, and the reason it cannot reuse
    * {@link #intermediateTexture}: this one is filled by a texture-to-texture
    * COPY rather than by a pass, so it has to be created with the copy usage
    * flags. See GpuCompat#createCopyTexture.
    */
   private static Tex inPlaceTexture;
   private static TexView inPlaceView;
   private static int inPlaceWidth = -1;
   private static int inPlaceHeight = -1;
   private static UboRing upscaleInfoBuffer;
   private static UboRing mcasInfoBuffer;
   private static UboRing fxaaInfoBuffer;
   private static float lastSharpness = Float.NaN;
   // Must take part in the cache check below: the UBO is only re-uploaded when
   // one of these changes, so a knob left out of it silently does nothing.
   private static float lastSuppression = Float.NaN;
   private static float lastDeadZone = Float.NaN;
   // The sharpen UBO now carries the output texel size (MCAS addresses its
   // neighbourhood through the sampler instead of clamping integers), so a
   // resize has to invalidate the cache too.
   private static int lastOutWidth = -1;
   private static int lastOutHeight = -1;
   private static McasTuning lastMcas;
   private static ColorGradeParams lastGrade;
   // The before/after split (CompareView). Part of the cache check for the same
   // reason as everything above; while it is on the jitter offset changes every
   // frame, so the block is simply re-uploaded every frame then.
   private static float lastCompareSplit = Float.NaN;
   private static float lastCompareU = Float.NaN;
   private static float lastCompareV = Float.NaN;

   private FsrUpscaler() {
   }

   /**
    * @param inputView the low-res world colour. Passed as a view rather than as
    *                  the {@link RenderTarget} it came from because the denoise
    *                  pass may have replaced it with its own target -- see
    *                  Denoiser and the note at its call site.
    * @param depthView the low-res scene depth, on the same texel grid, or null
    *                  when there is no depth attachment -- which is one of the
    *                  two reasons this path runs at all. MEASU uses it to place
    *                  a detected edge WITHIN the texel pair instead of at their
    *                  midpoint; see the depth section of measu.fsh.
    */
   public static void upscale(
      TexView inputView,
      TexView depthView,
      int inWidth,
      int inHeight,
      int outWidth,
      int outHeight,
      TexView outputView,
      float jitterPixX,
      float jitterPixY,
      float sharpness,
      McasTuning mcas,
      FxaaTuning fxaa,
      ColorGradeParams grade
   ) {
      // A strength of zero used to still run the pass, with a threshold set above
      // the maximum possible luma range so every pixel took the early return. That
      // is a full-resolution pass and a full-resolution RGBA8 target -- about
      // 14 MB at 1440p -- spent to copy an image unchanged. Skipping the pass
      // outright is the same picture for less work, and it is the one setting on
      // this path that a player picks specifically to buy frames.
      int fxaaPercent = ResolutionScalerConfig.get().getFxaaStrengthPercent();
      boolean wantFxaa = fxaaPercent > 0;
      // FXAA BEFORE THE UPSCALE, 2026-09-27 -- FSR 1's own contract: EASU expects
      // anti-aliased input, because what it does to a staircase is reconstruct
      // it faithfully at the larger size. On the LOW-RES image a step is exactly
      // one pixel, which is what FXAA's half-pixel displacement was built for, so
      // ONE pass finishes the job that took two after the upscale (see the second
      // pass below) -- and it runs on s^2 of the pixels. The strength slider
      // still sets the thresholds; above 120% there is simply nothing left for a
      // second pass to do. JSON classicFxaaBeforeUpscale=false is the old order.
      boolean fxaaFirst = wantFxaa && ResolutionScalerConfig.get().isClassicFxaaBeforeUpscale();
      if (wantFxaa) {
         ensureFxaaTarget(fxaaFirst ? inWidth : outWidth, fxaaFirst ? inHeight : outHeight);
      } else {
         releaseFxaaTarget();
      }

      TexView measuInput = inputView;
      if (fxaaFirst) {
         ensureBuffers();
         GpuTimer.begin(GpuTimer.SPAN_FXAA);
         runFxaa(GpuCompat.encoder(), inWidth, inHeight, fxaa, inputView, fxaaView);
         GpuTimer.end(GpuTimer.SPAN_FXAA);
         measuInput = fxaaView;
      }

      Encoder encoder = renderMeasu(measuInput, depthView, inWidth, inHeight, outWidth, outHeight, jitterPixX, jitterPixY);
      TexView sharpenSource = intermediateView;
      if (wantFxaa && !fxaaFirst) {
         GpuTimer.begin(GpuTimer.SPAN_FXAA);
         runFxaa(encoder, outWidth, outHeight, fxaa, intermediateView, fxaaView);
         sharpenSource = fxaaView;

         // A SECOND PASS, BECAUSE ONE CAN ONLY MOVE AN EDGE BY HALF A PIXEL.
         //
         // FXAA works by displacing its sample point toward the edge, and that
         // displacement is capped at half an output pixel by construction. After
         // a 0.75 upscale the staircase it is fighting has steps 1.33 output
         // pixels long, so a single pass cannot finish the job however hard it is
         // tuned -- the strength slider runs out of road, which is exactly what
         // "still not enough anti-aliasing on the classic path" means. Running it
         // again on its own output picks up the rest of each step.
         //
         // Only above 120%, so the extra full-resolution pass is spent only by
         // someone who has asked for it. The ping-pong reuses the MEASU target,
         // which nothing reads after the first pass.
         if (fxaaPercent > 120) {
            runFxaa(encoder, outWidth, outHeight, fxaa, fxaaView, intermediateView);
            sharpenSource = intermediateView;
         }

         GpuTimer.end(GpuTimer.SPAN_FXAA);
      }

      sharpen(sharpenSource, outWidth, outHeight, outputView, sharpness, mcas, grade);
   }

   /**
    * Frees the RGBA8 targets the CLASSIC path needs (the FXAA one is low-res
    * when FXAA runs before the upscale). The
    * temporal path stopped rendering MEASU on 2026-08-17, so on that path these
    * are roughly 30 MB at 1440p held for nothing. Allocation is lazy, so the
    * classic path rebuilds them if it is ever used again.
    */
   public static void releaseSpatialTargets() {
      if (intermediateTexture != null) {
         intermediateView.close();
         intermediateTexture.close();
         intermediateTexture = null;
         intermediateView = null;
         intermediateWidth = -1;
         intermediateHeight = -1;
      }

      releaseFxaaTarget();
   }

   private static void releaseFxaaTarget() {
      if (fxaaTexture != null) {
         fxaaView.close();
         fxaaTexture.close();
         fxaaTexture = null;
         fxaaView = null;
         fxaaWidth = -1;
         fxaaHeight = -1;
      }
   }

   /**
    * FXAA ON THE TEMPORAL PATH. Added 2026-08-27.
    *
    * <p>The accumulator anti-aliases by averaging sub-pixel phases, and how many
    * of them it gets is set by the history length -- which is re-based onto
    * time, so at 60 fps it is about four frames. Four phases do not
    * anti-alias, and the jitter amplitude has to be cut at that frame rate for
    * an unrelated reason (see TemporalJitter#rateScale), which takes away even
    * those. MEASURED at 60 fps on one scene: the temporal path scores jagged
    * 30.2 against the classic path's 12.5, while being 2.7x crisper. So the
    * shortage there is ANTI-ALIASING specifically, not softness, and sharpening
    * cannot help with it -- but a spatial pass can, and the classic path
    * already has one that is tuned.
    *
    * <p>Returns the view to sharpen from, so the caller does not have to know
    * whether the pass ran. Ping-pongs through the MEASU target for the second
    * pass exactly as the classic path does, and for the same reason: one FXAA
    * pass can displace an edge by at most half an output pixel, and after a 0.7
    * upscale the steps are longer than that.
    *
    * <p>Costs the two full-resolution RGBA8 targets (~30 MB at 1440p) that the
    * classic path allocates, which is why it is off by default and why the
    * caller must stop releasing them while it is on.
    */
   public static TexView antialias(
      TexView source, int outWidth, int outHeight, FxaaTuning fxaa, int percent
   ) {
      if (percent <= 0) {
         return source;
      }

      ensureFxaaTarget(outWidth, outHeight);
      ensureBuffers();
      Encoder encoder = GpuCompat.encoder();
      // Timed around the GROUP, not inside runFxaa: above 120% this runs twice,
      // and a second glBeginQuery on the same object would report only the
      // second pass -- an instrument that halves its own reading.
      GpuTimer.begin(GpuTimer.SPAN_FXAA);

      try {
         runFxaa(encoder, outWidth, outHeight, fxaa, source, fxaaView);
         if (percent <= 120) {
            return fxaaView;
         }

         ensureIntermediate(outWidth, outHeight);
         runFxaa(encoder, outWidth, outHeight, fxaa, fxaaView, intermediateView);
         return intermediateView;
      } finally {
         GpuTimer.end(GpuTimer.SPAN_FXAA);
      }
   }

   public static void sharpen(
      TexView source, int outWidth, int outHeight, TexView outputView, float sharpness, McasTuning mcas, ColorGradeParams grade
   ) {
      ensureBuffers();
      Encoder encoder = GpuCompat.encoder();
      Sampler nearest = GpuCompat.sampler(Filter.NEAREST);
      float suppression = ResolutionScalerConfig.get().getSharpenSuppression();
      float deadZone = ResolutionScalerConfig.get().getSharpenDeadZone();
      TexView compare = CompareView.source();
      // Split at the middle of the screen; 0 switches the split off in the shader
      // (no fragment has x < 0.5). The line is about 1.5 px wide at 1080p.
      float compareSplit = compare != null ? outWidth * 0.5F : 0.0F;
      float compareU = compare != null ? CompareView.uvOffsetX() : 0.0F;
      float compareV = compare != null ? CompareView.uvOffsetY() : 0.0F;
      if (sharpness != lastSharpness
         || compareSplit != lastCompareSplit
         || compareU != lastCompareU
         || compareV != lastCompareV
         || mcas != lastMcas
         || grade != lastGrade
         || suppression != lastSuppression
         || deadZone != lastDeadZone
         || outWidth != lastOutWidth
         || outHeight != lastOutHeight) {
         float sharpnessStops = (1.0F - sharpness) * 2.0F;
         // Capped at 1.0, RCAS's own range. Above it the sharpen amount pushes
         // the lobe past the pole of the normalisation in mcas.fsh (see the note
         // there): the response inverts instead of getting stronger. The shader
         // re-clamps too -- this is the honest mapping, that is the safety net.
         float sharpnessAmount = (float)Math.min(1.0, Math.pow(2.0, -sharpnessStops));

         try (MappedBuffer mapped = GpuCompat.map(encoder, mcasInfoBuffer.next())) {
            GpuCompat.std140(mapped.data())
               // .yz is the output texel size: MCAS reads its 3x3 through the
               // clamp-to-edge sampler now, so it needs a UV rather than an
               // integer coordinate. The two slots were already reserved.
               .putVec4(sharpnessAmount, 1.0F / outWidth, 1.0F / outHeight, grade.glowStrength())
               // Both suppression terms are scaled by one config factor: 1.0 is
               // MCAS as tuned, 0.0 leaves RCAS's plain clamped sharpen. See
               // ResolutionScalerConfig#sharpenSuppression -- the guards were
               // tuned against the raw spatial upscale and cut detail that the
               // accumulator now genuinely resolves.
               .putVec4(mcas.edgeLow(), mcas.edgeHigh(), mcas.edgeSuppression() * suppression, grade.glowThreshold())
               .putVec4(mcas.noiseLow(), mcas.noiseHigh(), mcas.noiseSuppression() * suppression, deadZone)
               // .w flags "grading actually does something", so mcas.fsh can skip
               // the whole block instead of computing an identity on every pixel.
               .putVec4(grade.saturation(), grade.contrast(), grade.brightness(), ColorGradeParams.IDENTITY.equals(grade) ? 0.0F : 1.0F)
               .putVec4(grade.tintR(), grade.tintG(), grade.tintB(), 0.0F)
               .putVec4(grade.shadowTintR(), grade.shadowTintG(), grade.shadowTintB(), grade.sCurve())
               .putVec4(grade.highlightTintR(), grade.highlightTintG(), grade.highlightTintB(), grade.filmic())
               // The before/after split: x of the line in output pixels (0 = off),
               // the UV offset that undoes the jitter, the line's half-width.
               .putVec4(compareSplit, compareU, compareV, Math.max(0.75F, outHeight / 1440.0F));
         }

         lastCompareSplit = compareSplit;
         lastCompareU = compareU;
         lastCompareV = compareV;
         lastSharpness = sharpness;
         lastSuppression = suppression;
         lastDeadZone = deadZone;
         lastOutWidth = outWidth;
         lastOutHeight = outHeight;
         lastMcas = mcas;
         lastGrade = grade;
      }

      GpuTimer.begin(GpuTimer.SPAN_SHARPEN);

      try (Pass pass = GpuCompat.pass(encoder, () -> "ResolutionScaler MCAS", outputView)) {
         pass.setPipeline(ResolutionScalerPipelines.MCAS);
         pass.bindTexture("InSampler", source, nearest);
         // LINEAR: the left half is the plain bilinear stretch. Without a split
         // the pipeline still needs the sampler bound, and the shader never
         // reads it then.
         pass.bindTexture(
            "CompareSampler", compare != null ? compare : source, compare != null ? GpuCompat.sampler(Filter.LINEAR) : nearest
         );
         pass.setUniform("McasInfo", mcasInfoBuffer.current());
         GpuCompat.draw(pass, 3);
      }

      GpuTimer.end(GpuTimer.SPAN_SHARPEN);
   }

   private static Encoder renderMeasu(
      TexView inputView, TexView depthView, int inWidth, int inHeight, int outWidth, int outHeight, float jitterPixX, float jitterPixY
   ) {
      ensureIntermediate(outWidth, outHeight);
      ensureBuffers();
      Encoder encoder = GpuCompat.encoder();
      // LINEAR, and it matters: MEASU's cubic base reads through texture() and
      // needs the hardware filter to fold two taps per axis into one read. The
      // four corner texels it classifies on still come from texelFetch, which
      // ignores filter state entirely, so the classification is unchanged. The
      // clamp-to-edge mode is what keeps the cubic's outer taps in range at the
      // frame border.
      Sampler linear = GpuCompat.sampler(Filter.LINEAR);

      // Jitter changes every frame, so unlike the other UBOs there is nothing to
      // cache here -- and the previous size-only guard would have pinned the
      // jitter at whatever it was on the first frame, which is the same bug as
      // not passing it at all. 24 bytes per frame is far below the cost of the
      // pass itself.
      // The classic path runs both when the player chose it AND when there is no
      // depth attachment to run the temporal path with, so depth here is allowed
      // to be absent. The sampler is declared either way -- the pipeline cannot
      // leave one unbound -- and the colour view stands in for it, with the flag
      // below telling the shader not to believe a word of it.
      boolean hasDepth = depthView != null;
      try (MappedBuffer mapped = GpuCompat.map(encoder, upscaleInfoBuffer.next())) {
         GpuCompat.std140(mapped.data())
            .putVec2(inWidth, inHeight)
            .putVec2(outWidth, outHeight)
            .putVec2(jitterPixX, jitterPixY)
            .putVec2(ResolutionScalerConfig.get().getMeasuEdgeAaPixels(), hasDepth ? 1.0F : 0.0F);
      }

      GpuTimer.begin(GpuTimer.SPAN_SPATIAL);

      try (Pass pass = GpuCompat.pass(encoder, () -> "ResolutionScaler upscale", intermediateView)) {
         pass.setPipeline(ResolutionScalerPipelines.MEASU);
         pass.bindTexture("InSampler", inputView, linear);
         // NEAREST: every depth read is a texelFetch at an integer texel, and a
         // filtered depth between two surfaces is a value no surface has -- the
         // line fit below would then be solving for a silhouette that the filter
         // itself invented.
         pass.bindTexture("DepthSampler", hasDepth ? depthView : inputView, nearestDepth());
         pass.setUniform("UpscaleInfo", upscaleInfoBuffer.current());
         GpuCompat.draw(pass, 3);
      }

      GpuTimer.end(GpuTimer.SPAN_SPATIAL);

      return encoder;
   }

   private static Sampler nearestDepth() {
      return GpuCompat.sampler(Filter.NEAREST);
   }

   private static void runFxaa(Encoder encoder, int width, int height, FxaaTuning fxaa, TexView source, TexView output) {
      Sampler linear = GpuCompat.sampler(Filter.LINEAR);

      try (MappedBuffer mapped = GpuCompat.map(encoder, fxaaInfoBuffer.next())) {
         GpuCompat.std140(mapped.data())
            .putVec4(1.0F / width, 1.0F / height, fxaa.edgeThreshold(), fxaa.subpixelQuality())
            .putVec4(ResolutionScalerConfig.get().getFxaaSearchStep(), 0.0F, 0.0F, 0.0F);
      }

      try (Pass pass = GpuCompat.pass(encoder, () -> "ResolutionScaler FXAA", output)) {
         pass.setPipeline(ResolutionScalerPipelines.FXAA);
         pass.bindTexture("InSampler", source, linear);
         pass.setUniform("FxaaInfo", fxaaInfoBuffer.current());
         GpuCompat.draw(pass, 3);
      }
   }

   /**
    * Run the sharpen/grade pass over Minecraft's own main target, IN PLACE.
    *
    * <p>=====================================================================
    * WHY THIS EXISTS: COLOUR GRADING WAS SILENTLY TIED TO THE UPSCALER
    * =====================================================================
    *
    * <p>The grade has always lived in mcas.fsh, which is the last pass of the
    * upscale chain. That is the right place for it -- it is one already-paid
    * full-screen pass and the grade rides along in its uniform block for free --
    * but it meant that switching the upscaler off switched the colour grading off
    * with it, with nothing in the UI to say so. Reported 2026-09-20.
    *
    * <p>A PASS CANNOT READ THE TARGET IT WRITES, so the frame is copied aside
    * first and the pass reads the copy. That copy is the whole cost of this path:
    * one full-resolution texture-to-texture copy plus the pass that was already
    * written. It runs only when there is something to do -- see the caller.
    *
    * <p>THE SHARPNESS SLIDER COMES ALONG, and that is deliberate rather than
    * accidental. It is the same pass, the same shader and the same setting the
    * player already has; leaving it at a hardcoded neutral would mean the slider
    * silently did nothing in exactly the configuration this method exists to fix.
    * MCAS at native resolution is a contrast-adaptive sharpen with all of its
    * guards intact, which is what the slider promises everywhere else.
    */
   public static void postProcessInPlace(RenderTarget mainTarget, float sharpness, McasTuning mcas, ColorGradeParams grade) {
      int width = mainTarget.width;
      int height = mainTarget.height;
      if (width > 0 && height > 0) {
         ensureInPlace(width, height);
         GpuCompat.copyTexture(GpuCompat.encoder(), GpuCompat.colorTexture(mainTarget), inPlaceTexture, width, height);
         sharpen(inPlaceView, width, height, GpuCompat.colorView(mainTarget), sharpness, mcas, grade);
      }
   }

   private static void ensureInPlace(int width, int height) {
      if (inPlaceTexture == null || inPlaceWidth != width || inPlaceHeight != height) {
         if (inPlaceTexture != null) {
            inPlaceView.close();
            inPlaceTexture.close();
         }

         inPlaceTexture = GpuCompat.createCopyTexture(() -> "resolutionscaler_inplace_source", TexFmt.RGBA8, width, height);
         inPlaceView = GpuCompat.view(inPlaceTexture);
         inPlaceWidth = width;
         inPlaceHeight = height;
      }
   }

   private static void ensureIntermediate(int width, int height) {
      if (intermediateTexture == null || intermediateWidth != width || intermediateHeight != height) {
         if (intermediateTexture != null) {
            intermediateView.close();
            intermediateTexture.close();
         }

         intermediateTexture = GpuCompat.createTexture(() -> "resolutionscaler_upscale_output", TexFmt.RGBA8, width, height);
         intermediateView = GpuCompat.view(intermediateTexture);
         intermediateWidth = width;
         intermediateHeight = height;
      }
   }

   private static void ensureFxaaTarget(int width, int height) {
      if (fxaaTexture == null || fxaaWidth != width || fxaaHeight != height) {
         if (fxaaTexture != null) {
            fxaaView.close();
            fxaaTexture.close();
         }

         fxaaTexture = GpuCompat.createTexture(() -> "resolutionscaler_fxaa_output", TexFmt.RGBA8, width, height);
         fxaaView = GpuCompat.view(fxaaTexture);
         fxaaWidth = width;
         fxaaHeight = height;
      }
   }

   private static void ensureBuffers() {
      if (upscaleInfoBuffer == null) {
         // vec2 InputSize + vec2 OutputSize + vec2 JitterPix + vec2 EdgeAa = 32
         // bytes, which is exactly the block std140 already rounded up to -- the
         // edge-AA width fitted into the padding, so the size is unchanged.
         upscaleInfoBuffer = new UboRing(() -> "resolutionscaler_upscale_info", 32);
      }

      if (mcasInfoBuffer == null) {
         // Seven vec4 of sharpen and grade, plus one for the before/after split.
         mcasInfoBuffer = new UboRing(() -> "resolutionscaler_mcas_info", 128);
      }

      if (fxaaInfoBuffer == null) {
         // vec4 RcpFrame + vec4 Search. Must match fxaa.fsh exactly: a short
         // buffer leaves every field past the end reading as garbage, and GLSL
         // is not compiled by the build, so nothing would report it.
         fxaaInfoBuffer = new UboRing(() -> "resolutionscaler_fxaa_info", 32);
      }
   }
}
