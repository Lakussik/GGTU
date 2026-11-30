package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScalerConfig;
import neoggtu.resolutionscaler.compat.IrisCompat;
import neoggtu.resolutionscaler.compat.VersionCompat;
import org.joml.Matrix4f;

public final class TemporalAccumulator {
   /**
    * std140 size of AccumInfo, and it must match accumulate.fsh exactly or every
    * field past the mismatch is silently garbage -- there is no validation and
    * GLSL is not compiled by the build.
    *
    * <p>vec4 Params (16) + mat4 InvViewProjCurr (64) + mat4 ViewProjPrev (64)
    * + vec4 DeltaCam (16) + vec4 Jitter (16) + vec4 LowRes (16) + vec4 Kernel
    * (16) + vec4 Clamp (16) + vec4 Clamp2 (16) + vec4 Reject (16) = 256.
    */
   /**
    * vec4 + mat4 + mat4 + nine vec4 = 16 + 64 + 64 + 144. Grown from 256 by the
    * Entity block added for A1, appended at the END -- the only place a std140
    * block can gain a field without every offset after it moving, and the
    * compiler will not say a word if this and accumulate.fsh disagree.
    */
   private static final int ACCUM_INFO_BYTES = 272;
   /**
    * Frame duration the accumulation strength is expressed in. The shader
    * re-bases this frame's alpha onto it, so history decays over a fixed span of
    * time rather than a fixed number of frames -- see the note in accumulate.fsh.
    * 120 Hz sits near the middle of the range this mod actually runs at, so the
    * correction is small in both directions for most players.
    */
   private static final double REFERENCE_FRAME_SECONDS = 1.0 / 120.0;
   /**
    * Bounds on that correction. The low end stops a 600 fps frame from thinning
    * alpha to where the 8-bit history can no longer represent the increment; the
    * high end stops a single hitch (chunk load, window focus, the pause menu)
    * from dumping the whole history on the frame that follows it.
    */
   private static final double FRAME_SCALE_MIN = 0.25;
   private static final double FRAME_SCALE_MAX = 4.0;
   /**
    * Time constant of the frame-rate average the adaptive history trust reads.
    * Long on purpose: the trust value must follow the machine's sustained frame
    * rate, not a single slow frame, or it would swing between bands every time a
    * chunk loads and the ghosting behaviour would change under the player's
    * hands.
    */
   private static final double FPS_SMOOTHING_SECONDS = 0.5;
   /**
    * Time constant on the way DOWN -- i.e. when the machine speeds up again. See
    * the asymmetry note in {@link #frameScale}: the long constant above exists so
    * one slow frame cannot swing the trust bands, which is an argument about
    * rising only, and paying it on the way back is what kept the picture soft for
    * half a second after every hard camera turn.
    */
   private static final double FPS_RELEASE_SECONDS = 0.15;
   /**
    * The render scale every tuned constant in this pass was measured at. Used to
    * re-express the ones whose meaning depends on it -- see
    * {@link #scaleClipGamma} here and the kernel width note in accumulate.fsh.
    *
    * <p>0.70 and not 0.75, because the QUALITY preset's 0.75 has
    * TEMPORAL_SCALE_BONUS subtracted from it on this path. Picking the scale the
    * constants were actually measured at makes both re-expressions exact no-ops
    * at those settings, so lowering the render scale is the only thing that
    * changes and the next acceptance test stays attributable.
    *
    * <p>Used to be duplicated in accumulate.fsh, with a comment ordering the two
    * to be kept equal. Both users -- {@link #scaleClipGamma} and
    * {@link #resampleWidth} -- now live here, so there is nothing left to drift.
    */
   private static final float REFERENCE_SCALE = 0.70F;
   /** Ceiling on the widened clip gamma; matches the config's own validation range. */
   private static final float MAX_CLIP_GAMMA = 8.0F;
   /**
    * Below this render scale the write dither is switched on regardless of the
    * config, because sub-LSB increments stop being a corner case.
    *
    * <p>The dither exists so that a per-frame increment smaller than 1/255
    * survives rounding into the 8-bit history instead of being truncated to
    * nothing. Whether that happens is set by alpha, and the kernel-width fix in
    * accumulate.fsh holds alpha roughly CONSTANT across render scales -- so this
    * is a much narrower case than it looks.
    *
    * <p>What is left below ~0.6 is that the kernel width hits its own cap, alpha
    * does start to fall, and the loss becomes reachable on ordinary content
    * rather than only on nearly-converged pixels.
    *
    * <p>MOSTLY REDUNDANT SINCE 2026-08-21, and kept only as a backstop for a
    * config with the dither turned off by hand. The dither is on by default
    * again, because the truncation is not the harmless stall it was taken for --
    * it deletes the repair while passing the blur, so a dark scene decays without
    * a floor (see the write in accumulate.fsh). The shader now decides per pixel
    * whether the noise is needed, which is what makes leaving it on affordable.
    */
   private static final float DITHER_AUTO_SCALE = 0.6F;
   /**
    * Constant of the frame-rate term in {@link #resampleWidth}, in squared
    * low-res pixels per e-fold of frame time. It is 4/pi^2, derived rather than
    * tuned -- the derivation is in that method.
    */
   private static final float PHASE_WIDEN_K = 0.4053F;
   /**
    * Integral of each kernel shape over its support, in units of the shared
    * normalised coordinate {@code t}, indexed by the shape's ordinal. This is
    * the kernel's MASS, and it is what {@link #shapeStrengthScale} needs.
    *
    * <p>Closed form for all three, so there is nothing to keep in sync with a
    * numerical routine:
    * <ul>
    *   <li>Gaussian {@code (exp(-2t^2) - e) / (1 - e)} with {@code e = exp(-2)},
    *       over |t| &lt; 1: {@code (sqrt(pi/2)*erf(sqrt(2)) - 2e) / (1 - e)}
    *       = 1.07049.
    *   <li>Lanczos-2 evaluated at {@code 2t}: its own integral is 1 over |x| &lt;
    *       2 to five figures, and {@code dt = dx/2}, so 0.50000.
    *   <li>Catmull-Rom at {@code 2t}: every Keys cubic integrates to exactly 1
    *       over |x| &lt; 2, so 0.50000 as well.
    * </ul>
    *
    * <p>ORDER IS THE CONTRACT, same as everywhere the shape ordinal is used.
    */
   private static final double[] KERNEL_MASS = {1.07049, 0.5, 0.5};
   /**
    * Depth below which a low-res texel is the hand rather than the world, with a
    * shaderpack loaded. Iris squashes the hand's depth range (HandRenderer's
    * 0.125 z-scale) to park it where no world geometry can land; this is the
    * same cutoff FrameGenerator's hand mask uses, and the two must agree.
    */
   private static final float IRIS_HAND_DEPTH_MAX = 0.7F;

   /**
    * The hand cutoff, for the geometry-history pass, which has to exclude the
    * hand from its dilation for exactly the reason accumulate.fsh does. Exposed
    * rather than duplicated: two copies of this number quietly disagreeing would
    * show as a band of wrong depth tracing the held item's silhouette.
    */
   public static float handDepthMax() {
      return IRIS_HAND_DEPTH_MAX;
   }

   /**
    * ============== TRANSIENT CAPTURE, 2026-08-26. PEAK HOLD ==============
    *
    * <p>Every number this block keeps is an EXTREMUM over a rolling five-second
    * window, and that is the entire point of it rather than a nicety.
    *
    * <p>The defect being chased is a smear that lasts well under a second and
    * repeats every few seconds on a still camera. Two attempts to catch it with
    * a screenshot failed, both for the same reason and neither because the
    * hypothesis was wrong: the instrument was instantaneous while the event was
    * not. The performance overlay averages the frame time with a weight of 0.1
    * per frame, i.e. a time constant near 40 ms at 250 fps, so a hitch 200 ms
    * before the shutter has already left the number entirely -- while the
    * accumulator's own average, whose constant is 0.5 s, is still in the middle
    * of reacting to it. A reading taken from the first says nothing about the
    * second.
    *
    * <p>Holding the extremum removes the timing problem instead of asking the
    * player to beat it: ONE screenshot, taken at any moment, answers whether an
    * episode happened in the last five seconds and how far each input moved
    * during it. What is held is every CPU-side input to the pass, so a run where
    * all of them sit still is not a weak result -- it clears this whole file and
    * leaves the cause inside the shader.
    */
   private static final int PEAK_BUCKETS = 5;
   private static final long PEAK_BUCKET_NANOS = 1_000_000_000L;
   private static final float[] peakFrameMs = new float[PEAK_BUCKETS];
   private static final float[] peakWidth = new float[PEAK_BUCKETS];
   private static final float[] troughGamma = new float[PEAK_BUCKETS];
   private static final int[] cameraMoved = new int[PEAK_BUCKETS];
   private static long peakBucketNanos;
   private static int peakBucket;
   /** When recordPeaks last ran, so the readers can tell live from stale. */
   private static long lastRecordNanos;
   private static float lastFrameMs;
   private static float lastWidth;
   private static float lastGamma;
   private static double lastFrameSeconds = 1.0 / 120.0;

   private static long lastFrameNanos;
   private static double smoothedFrameSeconds = 1.0 / 120.0;
   private static Tex historyA;
   private static TexView historyAView;
   private static Tex historyB;
   private static TexView historyBView;
   private static int width = -1;
   private static int height = -1;
   private static boolean readingA = true;
   /** Format of the two history textures as ALLOCATED, not as configured. */
   private static boolean historyTenBit;
   private static UboRing accumInfoBuffer;
   /**
    * The race meter -- see {@link UboRing}. Frames where the GPU had not yet run
    * the previous accumulate pass when this one wrote its parameters, i.e. where
    * a single buffer would have handed that pass THIS frame's jitter.
    */
   private static int raceFrames;
   private static int raceTotal;
   private static long raceLogNanos;

   private TemporalAccumulator() {
   }

   /**
    * @param lowResView the LOW-RES world colour. This is the pass's ONLY colour
    *                   input: it resamples those samples onto the output grid by
    *                   their known jittered sub-pixel positions, and builds its
    *                   own fallback from the same taps. The MEASU pass that used
    *                   to be rendered in front of this one purely to supply that
    *                   fallback is gone -- see the header of accumulate.fsh.
    * @param jitterPixX this frame's jitter in LOW-RES pixels (the shader needs
    *                   both this and the NDC jitter: pixels to place the
    *                   samples, NDC to un-jitter the depth unprojection).
    */
   public static TexView accumulate(
      TexView depthView,
      TexView lowResView,
      TexView geomPrevView,
      TexView geomCurrView,
      TexView entityVelView,
      int lowWidth,
      int lowHeight,
      Matrix4f invViewProjCurr,
      Matrix4f viewProjPrev,
      float deltaX,
      float deltaY,
      float deltaZ,
      float jitterX,
      float jitterY,
      float jitterPixX,
      float jitterPixY,
      boolean hasPrev,
      boolean cameraStatic,
      int outWidth,
      int outHeight,
      TaauTuning taau,
      boolean hasHistory
   ) {
      boolean resized = ensure(outWidth, outHeight, ResolutionScalerConfig.get().isTaauHistory10Bit());
      ensureBuffer();
      boolean useHistory = hasHistory && !resized;
      TexView readHistory = readingA ? historyAView : historyBView;
      TexView writeHistory = readingA ? historyBView : historyAView;
      Encoder encoder = GpuCompat.encoder();
      Sampler linear = GpuCompat.sampler(Filter.LINEAR);
      Sampler nearest = GpuCompat.sampler(Filter.NEAREST);

      // Both of these read the frame clock, so they are taken once, in order,
      // before the buffer is filled: frameScale() is what advances it.
      float frameScale = frameScale();
      // The scale the shader itself sees, taken from the two sizes rather than
      // from the config: the temporal path renders slightly below the configured
      // value (TEMPORAL_SCALE_BONUS), and a derived quantity that disagrees with
      // the shader's own `scale` by 0.05 is a bug waiting to be chased.
      float renderScale = Math.max((float)lowWidth / outWidth, (float)lowHeight / outHeight);
      float clampGammaStatic = scaleClipGamma(taau.adaptiveTrust() ? adaptiveClampGammaStatic() : taau.clampGammaStatic(), renderScale);
      float clampFloor = taau.adaptiveTrust() ? adaptiveClampFloor(clampGammaStatic) : taau.clampFloor();
      // 0 = plain round-to-nearest, 1 = gated TPDF dither, 2 = error feedback,
      // 3 = gated TPDF dither at ten bits.
      // The two are alternatives, not layers: error feedback removes the bias the
      // dither exists to remove, and running both would mean paying the dither's
      // noise for a bias that is already gone.
      //
      // A ten-bit history always takes 3. Its two bits of alpha cannot hold the
      // residual, and tools/Ratchet.java bits10 (2026-09-27) found the gated
      // dither at 1/1023 matching or beating eight-bit feedback on every case --
      // night, slow pan: coarse 0.75-0.80 against the unquantised 0.80, fine
      // steady at 0.13-0.17 where feedback swings 0.08-0.35 -- and invisible,
      // a quarter of the display's own step. Plain ten-bit rounding still
      // creeps (0.75 -> 0.70 over 600 frames), so the dither is not optional.
      float writeMode = historyTenBit
         ? 3.0F
         : taau.errorFeedback() ? 2.0F : (taau.dither() || renderScale < DITHER_AUTO_SCALE ? 1.0F : 0.0F);
      // Both widths are resolved here rather than in the shader. Every input is
      // a uniform, so computing them per pixel was three divides and a handful of
      // min/max on 3.7 million pixels to arrive at the same two numbers -- and
      // keeping the render-scale reference in one language instead of two removes
      // the standing hazard that REFERENCE_SCALE drifts apart between them.
      float resampleWidth = resampleWidth(taau.kernelWidth(), renderScale, smoothedFrameSeconds);
      // The widest kernel the 3x3 window supports symmetrically: one low-res
      // pixel. See the fallback note in accumulate.fsh.
      float fallbackWidth = 1.0F / Math.max(renderScale, 0.05F);
      // Filed AFTER both are resolved, so the overlay reports the values that
      // actually reached the shader this frame rather than a second derivation
      // of them that could drift.
      recordPeaks((float)(lastFrameSeconds * 1000.0), resampleWidth, clampGammaStatic, cameraStatic);

      // Rewritten every frame, deliberately: the jitter changes each frame, and
      // a size-only cache guard here would pin it at the first frame's value --
      // the same bug as not passing jitter at all, which cost a round once
      // already in measu.
      recordRace();
      try (MappedBuffer mapped = GpuCompat.map(encoder, accumInfoBuffer.next())) {
         GpuCompat.std140(mapped.data())
            // .z lets the shader skip the depth dilation and the reprojection
            // entirely: with an unchanged camera the motion vector is exactly
            // zero everywhere, so computing it is nine texture fetches and two
            // matrix multiplies per pixel spent to prove it.
            .putVec4(outWidth, outHeight, cameraStatic && useHistory ? 1.0F : 0.0F, useHistory ? 1.0F : 0.0F)
            .putMat4f(invViewProjCurr)
            .putMat4f(viewProjPrev)
            .putVec4(deltaX, deltaY, deltaZ, hasPrev ? 1.0F : 0.0F)
            // .z is the hand cutoff, and it is 0 without a shaderpack because
            // then the hand is not in this buffer at all: vanilla draws it after
            // the level render, at full resolution, into the main target this
            // pass never touches. Iris cancels that and draws it inside the
            // level render instead, which is the only case the accumulator has
            // to defend against -- see the hand note in accumulate.fsh, and
            // handmask.fsh for where the 0.7 comes from.
            // .w IS THE CLIP-SPACE RANGE, 2026-09-20. The slot held the oriented
            // kernel's maximum anisotropy until that kernel was removed on
            // 2026-08-28 (measured worse -- see accumulate.fsh) and has been
            // written as zero since, kept precisely so that something could come
            // back into it without shifting every field after it: the std140
            // layout is verified against ACCUM_INFO_BYTES by hand, and such a
            // shift reads as garbage rather than as an error.
            //
            // What lands here is the SECOND half of the depth convention. The
            // first -- which end of the range is near -- is Entity.w and is
            // answered at every depth read. This one is how wide the range is,
            // and only the unprojection asks: 26.2 turned on glClipControl, so
            // its clip z runs 0..1, and the `d * 2 - 1` this shader had always
            // written put the entire world five centimetres behind the camera
            // there. See VersionCompat#isZeroToOneDepth.
            .putVec4(
               jitterX,
               jitterY,
               IrisCompat.isShaderPackInUse() ? IRIS_HAND_DEPTH_MAX : 0.0F,
               VersionCompat.isZeroToOneDepth() ? 1.0F : 0.0F
            )
            .putVec4(lowWidth, lowHeight, jitterPixX, jitterPixY)
            // The strength that reaches the shader is the configured one scaled
            // by the kernel's mass, so the knob means the same number of
            // accumulated frames whatever shape is selected. See
            // shapeStrengthScale -- without it, changing the shape silently
            // changes the history length by a factor of three and a half.
            // .w CARRIED THE DIAGNOSTIC MODE and is empty again, 2026-09-20 --
            // the modes are gone for the release, shader branches and all. The
            // slot is written as zero rather than reclaimed for the same reason
            // it was left empty the first time they were removed: the std140
            // layout is verified against ACCUM_INFO_BYTES by hand, and shifting
            // every field after it to save four bytes reads as garbage rather
            // than as an error.
            .putVec4(
               taau.kernelShape(),
               resampleWidth,
               taau.accumStrength() * shapeStrengthScale(taau.kernelShape()),
               0.0F
            )
            .putVec4(clampGammaStatic, taau.clampGammaMotion(), taau.motionFullPx(), writeMode)
            .putVec4(clampFloor, frameScale, taau.motionAccumScale(), fallbackWidth)
            .putVec4(
               geomPrevView != null && taau.disocclusion() ? 1.0F : 0.0F,
               geomPrevView != null ? taau.shadingChange() : 0.0F,
               geomPrevView != null ? 1.0F : 0.0F,
               // The coverage term needs BOTH records, so it is gated on both --
               // and on the previous one existing is the stricter half, since
               // the current one is written before this pass on every frame the
               // geometry pass runs at all.
               geomPrevView != null && geomCurrView != null ? taau.coverageReactive() : 0.0F
            )
            // .z says the CURRENT geometry record is bound. It gates the
            // dilation shortcut as well as the coverage test, and the shader
            // keeps its own eight-fetch search for when it is 0 -- see the
            // fallback note in accumulate.fsh.
            .putVec4(
               entityVelView != null ? 1.0F : 0.0F,
               EntityVelocity.MV_RANGE,
               geomCurrView != null ? 1.0F : 0.0F,
               // .w, NOT .z: the shader's block comment claimed "zw unused" and
               // .z has in fact been the record flag since the dilation moved
               // there. Putting the depth convention on .z would have inverted
               // the depth on exactly the frames that have a record.
               VersionCompat.isReversedDepth() ? 1.0F : 0.0F
            );
      }

      GpuTimer.begin(GpuTimer.SPAN_ACCUM);

      try (Pass pass = GpuCompat.pass(encoder, () -> "ResolutionScaler accumulate", writeHistory)) {
         pass.setPipeline(historyTenBit ? ResolutionScalerPipelines.ACCUMULATE_10 : ResolutionScalerPipelines.ACCUMULATE);
         pass.bindTexture("HistorySampler", readHistory, linear);
         pass.bindTexture("DepthSampler", depthView, nearest);
         // texelFetch only, so the filter mode is never consulted -- NEAREST is
         // bound because it is the honest description of what the shader does.
         pass.bindTexture("LowResSampler", lowResView, nearest);
         // The sampler is declared by the pipeline, so SOMETHING has to be bound
         // even on the first frame, when there is no previous record. The colour
         // buffer stands in; Reject.z is 0 then and nothing reads it.
         pass.bindTexture("GeomPrevSampler", geomPrevView != null ? geomPrevView : lowResView, nearest);
         // Same stand-in rule, same NEAREST requirement: the depth is byte-packed
         // and the A channel is a small integer code, neither of which survives
         // interpolation. Entity.z says whether it is the real thing.
         pass.bindTexture("GeomCurrSampler", geomCurrView != null ? geomCurrView : lowResView, nearest);
         // Same stand-in rule as GeomPrevSampler: the pipeline declares the
         // sampler, so something has to be bound even on the frames where no
         // entity moved and no velocity pass ran. Entity.x is 0 then.
         //
         // NEAREST is not a preference here, it is a correctness requirement --
         // the channels are byte halves of two 16-bit numbers. See the sampler's
         // note in accumulate.fsh.
         pass.bindTexture("EntityVelSampler", entityVelView != null ? entityVelView : lowResView, nearest);
         pass.setUniform("AccumInfo", accumInfoBuffer.current());
         GpuCompat.draw(pass, 3);
      }

      accumInfoBuffer.used();

      GpuTimer.end(GpuTimer.SPAN_ACCUM);

      readingA = !readingA;
      return writeHistory;
   }

   /**
    * Frees the two full-resolution history textures. Called when the
    * upscaler is switched off or put on the classic path, where nothing will
    * read them again -- at 2560x1440 that is roughly 30 MB of VRAM held for
    * nothing. Allocation is lazy, so the next temporal frame rebuilds them.
    */
   public static void release() {
      if (historyA != null) {
         historyAView.close();
         historyA.close();
         historyBView.close();
         historyB.close();
         historyA = null;
         historyAView = null;
         historyB = null;
         historyBView = null;
         width = -1;
         height = -1;
         // Nothing to decay across the gap, so the next frame starts fresh
         // instead of measuring the whole time the pass was switched off.
         lastFrameNanos = 0L;
      }
   }

   /**
    * Count the race once per frame and put it in latest.log every five seconds.
    * The acceptance instrument for the ring: at an uncapped frame rate with a
    * shaderpack this is expected near 100 % -- every one of those frames used to
    * smear -- and near 0 under a frame limiter, which is the control.
    */
   private static void recordRace() {
      if (accumInfoBuffer != null) {
         raceTotal++;
         if (accumInfoBuffer.lastUsePending()) {
            raceFrames++;
         }
      }

      long now = System.nanoTime();
      if (raceLogNanos == 0L) {
         raceLogNanos = now;
      } else if (now - raceLogNanos >= 5_000_000_000L && raceTotal > 0) {
         // The ring was accepted on 2026-09-28; the line stays as an instrument,
         // behind the performance overlay like the pacing lines.
         if (neoggtu.resolutionscaler.ResolutionScalerConfig.get().isPerformanceOverlayEnabled()) {
            neoggtu.resolutionscaler.ResolutionScaler.LOGGER.info(
               "ResolutionScaler: параметры накопителя — видеокарта ещё не прочла прошлые в {} % кадров (одиночный буфер здесь смазывал), ожиданий кольца {}, настоящих {} к/с",
               new Object[]{Math.round(100.0F * raceFrames / raceTotal), UboRing.takeWaits(), Math.round(sustainedFps())}
            );
         }

         raceFrames = 0;
         raceTotal = 0;
         raceLogNanos = now;
      }
   }

   /**
    * This frame's duration divided by {@link #REFERENCE_FRAME_SECONDS}. Measured
    * here rather than taken from Minecraft's own delta so it covers the real
    * interval between two accumulations, including any frame this pass was
    * skipped on. The first frame of a session reports 1.0, since there is no
    * previous timestamp and no history to decay either.
    */
   private static float frameScale() {
      long now = System.nanoTime();
      long previous = lastFrameNanos;
      lastFrameNanos = now;
      if (previous == 0L) {
         return 1.0F;
      }

      double seconds = (now - previous) / 1.0e9;
      lastFrameSeconds = seconds;
      // Exponential average with a fixed TIME constant, so its memory does not
      // depend on the frame rate it is measuring.
      //
      // ASYMMETRIC SINCE 2026-09-03, and this is the "half a second of blur after
      // a fast camera turn" report.
      //
      // Two consumers read this average and both make the picture SOFTER as it
      // rises: resampleWidth() widens the kernel with the log of the frame time,
      // and the jitter amplitude falls with the rate. A hard camera turn costs
      // frames -- chunks, geometry, shadow work -- so the average climbs while
      // the player is turning, which is correct and is what those rules are for.
      // Then the camera stops, the frames come back INSTANTLY, and the average
      // does not: one time constant is half a second, so the wide kernel and the
      // shrunken jitter stayed for half a second over a scene that no longer
      // needed either. Soft, with the history still holding what the turn left in
      // it -- "and the geometry is slightly wrong" -- easing back as the average
      // decays. The duration in the report IS this constant, which is what
      // identifies it.
      //
      // The long constant was chosen so a SINGLE SLOW FRAME could not swing the
      // trust bands, and that argument is entirely about the way UP. Coming down
      // means the machine is keeping up again, and there is nothing to protect
      // against: the worst a fast release can do is stop softening slightly too
      // early. So the rise keeps its half second and the fall gets
      // FPS_RELEASE_SECONDS, which is still ~15 frames of smoothing at 100 fps --
      // far more than enough to keep the width from swinging per frame, which is
      // the one thing resampleWidth's own note warns about.
      double constant = seconds < smoothedFrameSeconds ? FPS_RELEASE_SECONDS : FPS_SMOOTHING_SECONDS;
      double weight = Math.min(1.0, seconds / constant);
      smoothedFrameSeconds += (seconds - smoothedFrameSeconds) * weight;
      double scale = seconds / REFERENCE_FRAME_SECONDS;
      return (float)Math.max(FRAME_SCALE_MIN, Math.min(FRAME_SCALE_MAX, scale));
   }

   /**
    * File one frame into the peak-hold window. Called once per accumulation,
    * after every value it records has been resolved, so what it holds is exactly
    * what the shader was handed and not a re-derivation of it.
    *
    * <p>The window is five one-second buckets rotated in place rather than a
    * sliding array of samples: the extremum over the window is then a scan of
    * five floats, and an episode cannot be aged out mid-scan. Buckets are
    * advanced by wall clock, not by frame count, so the window is five seconds
    * at any frame rate.
    */
   private static void recordPeaks(float frameMs, float width, float gamma, boolean cameraStatic) {
      long now = System.nanoTime();
      if (peakBucketNanos == 0L || now - peakBucketNanos > PEAK_BUCKETS * PEAK_BUCKET_NANOS) {
         // First frame, or the window is stale enough that every bucket in it
         // would have been discarded anyway -- a pause menu, an alt-tab, a world
         // load. Rebuilding it beats stepping a loop thousands of times.
         java.util.Arrays.fill(peakFrameMs, 0.0F);
         java.util.Arrays.fill(peakWidth, 0.0F);
         java.util.Arrays.fill(troughGamma, Float.MAX_VALUE);
         java.util.Arrays.fill(cameraMoved, 0);
         peakBucketNanos = now;
         peakBucket = 0;
      }

      while (now - peakBucketNanos >= PEAK_BUCKET_NANOS) {
         peakBucketNanos += PEAK_BUCKET_NANOS;
         peakBucket = (peakBucket + 1) % PEAK_BUCKETS;
         peakFrameMs[peakBucket] = 0.0F;
         peakWidth[peakBucket] = 0.0F;
         troughGamma[peakBucket] = Float.MAX_VALUE;
         cameraMoved[peakBucket] = 0;
      }

      peakFrameMs[peakBucket] = Math.max(peakFrameMs[peakBucket], frameMs);
      peakWidth[peakBucket] = Math.max(peakWidth[peakBucket], width);
      troughGamma[peakBucket] = Math.min(troughGamma[peakBucket], gamma);
      if (!cameraStatic) {
         cameraMoved[peakBucket]++;
      }

      lastFrameMs = frameMs;
      lastWidth = width;
      lastGamma = gamma;
      lastRecordNanos = now;
   }

   /**
    * True when the accumulator has not run recently enough for anything below to
    * still be a fact.
    *
    * <p>WHY EVERY READER IS GATED ON THIS. Each number in the two overlay lines
    * this class feeds is PUSHED from inside {@link #accumulate}, and that method
    * does not run on every frame the overlay is drawn on: the classic path and
    * the upscaler being switched off both bypass the accumulator, and so did the
    * spatial diagnostics while they existed. Nothing used to expire the pushed
    * values, so the overlay went
    * on reporting the last frame the pass happened to run -- five-second "peaks"
    * that were minutes old, a kernel width for a kernel that was not running,
    * and a camera counter frozen mid-count. An instrument that keeps displaying
    * its last reading after the thing it measures has stopped is worse than one
    * that goes blank, because nothing on screen says which of the two it is
    * doing. Reported from the game 2026-08-28 as "the overlay froze".
    *
    * <p>Zero is the blank: a row of zeros cannot be mistaken for a live reading,
    * and it needs no new strings in four locales to say so.
    *
    * <p>The threshold is a whole second because it must not fire on an ordinary
    * hitch -- the peak-hold above exists precisely to catch those, and blanking
    * the line during one would delete the measurement it is there to make.
    */
   private static final long STALE_NANOS = 1_000_000_000L;

   private static boolean diagStale() {
      return lastRecordNanos == 0L || System.nanoTime() - lastRecordNanos > STALE_NANOS;
   }

   /** Frame rate as the ACCUMULATOR sees it -- the 0.5 s average, not the HUD's. */
   public static float sustainedFps() {
      return (float)(1.0 / Math.max(smoothedFrameSeconds, 1.0e-4));
   }

   /** Same number, under the name the overlay asks for it by. */
   public static float diagSustainedFps() {
      return diagStale() ? 0.0F : sustainedFps();
   }

   /** Longest single frame in the last five seconds, in ms. The hitch detector. */
   public static float diagPeakFrameMs() {
      if (diagStale()) {
         return 0.0F;
      }

      float peak = 0.0F;
      for (float value : peakFrameMs) {
         peak = Math.max(peak, value);
      }

      return peak;
   }

   public static float diagFrameMs() {
      return diagStale() ? 0.0F : lastFrameMs;
   }

   public static float diagResampleWidth() {
      return diagStale() ? 0.0F : lastWidth;
   }

   /** Widest the resample kernel got in the last five seconds, in output pixels. */
   public static float diagPeakResampleWidth() {
      if (diagStale()) {
         return 0.0F;
      }

      float peak = 0.0F;
      for (float value : peakWidth) {
         peak = Math.max(peak, value);
      }

      return peak;
   }

   public static float diagClampGamma() {
      return diagStale() ? 0.0F : lastGamma;
   }

   /** Narrowest the clip box got in the last five seconds, in sigmas. */
   public static float diagTroughClampGamma() {
      if (diagStale()) {
         return 0.0F;
      }

      float trough = Float.MAX_VALUE;
      for (float value : troughGamma) {
         trough = Math.min(trough, value);
      }

      return trough == Float.MAX_VALUE ? lastGamma : trough;
   }

   /**
    * Frames in the last five seconds where the camera was NOT bit-for-bit still,
    * i.e. where the pass took the reprojecting path and resampled history through
    * Catmull-Rom rather than reading it straight. That filter is coherent -- it
    * takes the same fraction of contrast off every frame, in the same direction --
    * so a burst of these is a blur that accumulates, and a still camera reporting
    * a non-zero count here is itself the finding.
    */
   public static int diagCameraMovedFrames() {
      if (diagStale()) {
         return 0;
      }

      int moved = 0;
      for (int value : cameraMoved) {
         moved += value;
      }

      return moved;
   }

   /**
    * Half-width of the resample kernel, in OUTPUT pixels, resolved from the
    * configured value, the render scale and the sustained frame rate.
    *
    * <p>=====================================================================
    * WHY THE IMAGE SHAKES AT A LOW FRAME RATE -- 2026-08-20, THE SECOND HALF
    * =====================================================================
    *
    * <p>The narrow kernel is not an anti-aliasing filter, it is a deliberately
    * UNDER-sampled one: each frame's estimate is sparse and aliased, and only the
    * accumulation over many jitter phases turns it into an image. Written out,
    * the estimate at an output pixel is
    *
    * <pre>   S(f0) * K(f0)  +  sum over n != 0 of  S(f0 + n) * K(f0 + n) * exp(i*2*pi*n*phi)</pre>
    *
    * where {@code phi} is this frame's jitter phase. The aliased terms carry that
    * phase, so they are a DIFFERENT error every frame: the estimate wobbles, and
    * the wobble is largest exactly on the detailed content the kernel is narrow
    * for. That is by design -- averaging over phases is what cancels it and
    * leaves the detail -- and how well it cancels is set by how many frames the
    * average runs over, i.e. by alpha.
    *
    * <p>alpha is re-based onto a fixed span of TIME (see Clamp2.y), so it grows
    * with the frame time: about 0.15 at 120 fps, 0.28 at 60, 0.48 at 30. The
    * residual wobble goes as {@code sqrt(alpha / (2 - alpha))}, so halving the
    * frame rate leaves roughly 40% more of it -- while the flicker it produces
    * drops from 120 Hz to 60 or 30, where the eye stops integrating it away.
    * Both factors move the same direction, which is why the shaking appears to
    * switch on below a frame rate rather than growing gently. Nothing in the
    * clamp, the clip box or the dither touches this term; it is the sparse
    * estimate itself.
    *
    * <p>THE ONLY LEVER IS THE KERNEL WIDTH, and the trade it makes is the honest
    * one: super-resolution requires many frames, so a machine that can only
    * average two or three of them cannot super-resolve anyway, and trying reads
    * as shake. Widening the kernel gives up the part of the band it can no longer
    * fill and keeps the image still.
    *
    * <p>The Gaussian's response at the low-res Nyquist, where the aliased terms
    * live, is {@code exp(-pi^2 * w^2 / 8)} for a width w in LOW-RES pixels
    * (sigma = w/2). Holding the product of that and {@code sqrt(alpha/2)} at its
    * 120 fps value, with alpha proportional to the frame time for small alpha,
    * gives
    *
    * <pre>   w' = sqrt(w^2 + (4/pi^2) * ln(dt / dtRef))</pre>
    *
    * which is the whole rule. It is a strict NO-OP at and above the reference
    * frame time, so nothing changes on a fast machine and the next acceptance
    * test stays attributable. At 60 fps it takes 0.79 low-res pixels to 0.95, and
    * by ~45 fps it reaches the window's own ceiling of one low-res pixel, where
    * the pass has become an honest band-limited reconstruction -- soft, sharpened
    * afterwards by MCAS, and STILL.
    *
    * <p>Fed the SMOOTHED frame time on purpose. The instantaneous one swings from
    * frame to frame, and a width that swings with it swings wsum, hence alpha,
    * hence how much of each frame reaches the screen -- which would be a new
    * shimmer introduced by the fix for the old one.
    */
   /**
    * Multiplier that keeps {@code alpha} -- i.e. the HISTORY LENGTH -- where it
    * was when the kernel shape changes.
    *
    * <p>The problem it fixes was written into accumulate.fsh as an assumption
    * and measured false on 2026-08-25: "wsum is in units of kernel peaks landed
    * on this pixel, so strength is directly comparable across kernel shapes as
    * long as both peak at 1.0". Peaking at 1.0 is not enough. Averaged over the
    * sub-pixel phase, the weight sum an axis collects is the kernel's MASS times
    * the tap spacing -- Poisson summation -- and the mass of a Gaussian is 1.070
    * against a cubic's 0.500. The shader multiplies the two axes, so the mean
    * wsum a shape produces goes as the SQUARE of that ratio.
    *
    * <p>Left alone, switching to the cubic drops alpha from 0.153 to 0.044: a
    * history three and a half times longer, which ghosts on everything without
    * a motion vector. That is not a filter change, it is a different upscaler.
    *
    * <p>STILL NEEDED after the 2026-08-26 coverage fix, and it is worth being
    * explicit about why, because that fix removed a neighbouring correction. The
    * hole test moved off the resolve sum; alpha did NOT, because the correlation
    * between how much weight a pixel collected and how good its estimate is IS
    * the super-resolution mechanism (driving alpha from coverage instead was
    * measured and cost more fine detail than the Gaussian ever had). alpha
    * therefore still scales with the kernel's mass, and this still cancels it.
    *
    * <p>WIDTH is deliberately NOT normalised the same way. Widening the kernel
    * is supposed to raise alpha -- the frame-rate widening rule in
    * {@link #resampleWidth} is derived from that coupling holding.
    *
    * <p>Not exact, and the size of the error is measured rather than assumed:
    * the factor this returns for the cubic is 0.2182 against a measured optimum
    * of 0.194, which lands alpha at 0.144 against the Gaussian's 0.153. The gap
    * is {@code max(wsum, 0)} in the shader, which no product of one-dimensional
    * integrals can carry. Erring 6% short means a marginally shorter history,
    * i.e. less ghosting rather than more.
    */
   private static float shapeStrengthScale(int shape) {
      if (shape <= 0 || shape >= KERNEL_MASS.length) {
         return 1.0F;
      }

      double ratio = KERNEL_MASS[shape] / KERNEL_MASS[0];
      return (float)(ratio * ratio);
   }

   private static float resampleWidth(float configured, float renderScale, double frameSeconds) {
      float scale = Math.max(renderScale, 0.05F);
      // One low-res pixel, in output pixels: the widest kernel the 3x3 window can
      // hold without truncating on one side. See the note at maxWidth in
      // accumulate.fsh -- exceeding it is a per-pixel directional bias, not a
      // gentle over-blur.
      float maxWidth = 1.0F / scale;
      // Hold the support constant in LOW-RES pixels as the render scale drops, so
      // the same number of jittered samples lands inside the kernel and the
      // accumulation stays scale-invariant.
      float width = Math.min(configured * Math.max(1.0F, REFERENCE_SCALE / scale), maxWidth);

      float lowWidth = width * scale;
      double phase = Math.max(1.0, Math.min(FRAME_SCALE_MAX, frameSeconds / REFERENCE_FRAME_SECONDS));
      lowWidth = (float)Math.sqrt(lowWidth * lowWidth + PHASE_WIDEN_K * Math.log(phase));
      return Math.min(lowWidth, 1.0F) / scale;
   }

   /**
    * Clip-box width for a still camera, chosen from the sustained frame rate.
    *
    * <p>The two things this trades between both scale with the frame time, in the
    * same direction. A wide box keeps resolved detail across frames that miss it,
    * which is where the temporal path's sharpness comes from. It also keeps
    * anything the reprojection cannot follow -- mobs, items, particles, water,
    * leaves, none of which Iris gives motion vectors for -- and the length of the
    * trail that leaves behind is (time held) x (pixels moved per frame), i.e. it
    * grows with the SQUARE of the frame time. So at a high frame rate the box can
    * be generous almost for free, and at a low one it has to be tight.
    *
    * <p>The bands are the ones asked for on 2026-08-17: under 100 fps 1.7, to 150
    * 2.5, to 200 3.5, above that 6.0. Each boundary is crossed over a +/-8 fps
    * ramp rather than as a step -- a machine sitting exactly on a boundary would
    * otherwise flip its ghosting behaviour back and forth several times a second,
    * which reads as the image "breathing". Outside those ramps the value is
    * exactly the requested one.
    */
   private static float adaptiveClampGammaStatic() {
      double fps = 1.0 / Math.max(smoothedFrameSeconds, 1.0e-4);
      float gamma = 1.7F;
      gamma = mix(gamma, 2.5F, smoothstep(92.0, 108.0, fps));
      gamma = mix(gamma, 3.5F, smoothstep(142.0, 158.0, fps));
      gamma = mix(gamma, 6.0F, smoothstep(192.0, 208.0, fps));
      return gamma;
   }

   /**
    * Widen the still-camera clip box as the render scale drops.
    *
    * <p>gamma says how far outside the low-res neighbourhood's own range history
    * is allowed to sit, in units of that neighbourhood's standard deviation. It
    * exists because super-resolution means producing values that are NOT in that
    * range: a feature narrower than one low-res texel is read by every one of the
    * nine samples as a partial blend, and its true value sits outside all of
    * them.
    *
    * <p>How far outside depends on the render scale, and gamma did not know that.
    * One low-res texel spans 1/scale output pixels, so as the scale falls, more
    * features fall entirely inside a single texel and the dilution of each one
    * grows. A gamma tuned at 0.75 is therefore systematically too tight at 0.5 --
    * it pulls exactly the reconstructed detail back down to the low-res range,
    * every frame, which is the hard ceiling this box was widened to remove in the
    * first place. Linear in 1/scale is the thin-line case and the conservative
    * one; a point feature dilutes as the square.
    *
    * <p>Never NARROWS: above the reference scale the factor would drop below one,
    * and tightening the box there is a behaviour change nobody asked for. So this
    * is a no-op at 0.75 and above, and the fix stays attributable.
    *
    * <p>Feeding the widened value into {@link #adaptiveClampFloor} is deliberate
    * and self-consistent: a wider box fires less often, and a clip that fires
    * less often can afford to be applied harder when it does.
    */
   private static float scaleClipGamma(float gamma, float renderScale) {
      float widened = gamma * Math.max(1.0F, REFERENCE_SCALE / Math.max(renderScale, 0.05F));
      // Same ceiling the config validates the manual knob against. Past roughly
      // this width the box contains everything and stops rejecting at all, so
      // widening further buys no detail and only costs ghosting -- reachable
      // otherwise at a very low render scale on a machine fast enough for the
      // adaptive trust's top band (6.0 x 1.5 = 9.0).
      return Math.min(widened, MAX_CLIP_GAMMA);
   }

   /**
    * How much of the neighbourhood clip is applied per frame with a still camera,
    * derived from the box width that was just chosen.
    *
    * <p>=====================================================================
    * WHY THE SHAKING CAME BACK BELOW 60 FPS -- 2026-08-20
    * =====================================================================
    *
    * <p>Two facts about this shader were each correct on their own and wrong
    * together.
    *
    * <p>ONE: the clip box is built from the low-res samples, and those move with
    * the jitter, so the box lands somewhere slightly different every frame. A
    * HARD projection onto its surface makes the output track that moving
    * boundary. That is the shimmer of 2026-08-13, and the soft clamp -- pulling
    * history only part of the way toward the clipped value -- is what was written
    * to stop it.
    *
    * <p>TWO: on 2026-08-14 the floor was measured back up to 1.0, i.e. the soft
    * clamp switched off, and it was better on both sharpness and noise. The
    * config note flagged honestly that the shimmer's absence at full strength was
    * NOT explained. Here is the explanation: those measurements ran with a wide
    * box (gamma 3.0-4.0), and a wide box hardly ever clips. A hard clamp that
    * almost never fires cannot track anything.
    *
    * <p>{@link #adaptiveClampGammaStatic} then arrived on 2026-08-17 and narrowed
    * the box to 1.7 sigma below ~100 fps. That makes the clip fire on most
    * textured pixels EVERY frame, against a boundary that moves every frame,
    * with the snap at full strength -- the exact 2026-08-13 mechanism, re-armed
    * by a feature that knew nothing about it. Below roughly 60 fps two further
    * things make it plain to see rather than merely present: alpha is re-based by
    * dt/dtRef and so is twice its 120 fps value, which doubles how far the output
    * follows the box each frame; and the wobble itself drops under flicker
    * fusion, where the eye stops integrating it away.
    *
    * <p>So the rule is one rule, not two knobs: THE TIGHTER THE BOX, THE SOFTER
    * THE CLAMP. A wide box may snap, because it only fires on history that is
    * genuinely wrong; a narrow box must approach, because most of what it
    * rejects is the jitter it is standing on. Full strength is reached at gamma
    * 3.5 -- the band the 2026-08-14 measurements were actually taken in, so that
    * result is preserved exactly where it was obtained.
    *
    * <p>Only used when the adaptive trust is on. With it off, the configured
    * floor is passed through untouched so a manual sweep still measures what it
    * sets.
    */
   private static float adaptiveClampFloor(float clampGamma) {
      return Math.max(0.25F, Math.min(1.0F, (clampGamma - 1.5F) / 2.0F));
   }

   private static float mix(float a, float b, float t) {
      return a + (b - a) * t;
   }

   private static float smoothstep(double edge0, double edge1, double x) {
      double t = Math.max(0.0, Math.min(1.0, (x - edge0) / (edge1 - edge0)));
      return (float)(t * t * (3.0 - 2.0 * t));
   }

   /**
    * @return true when the textures were (re)made, which the caller treats like
    *         a resize: no history to read. A format flip counts -- a ten-bit
    *         history cannot be read back as the eight-bit one's residual.
    */
   private static boolean ensure(int w, int h, boolean tenBit) {
      if (historyA != null && width == w && height == h && historyTenBit == tenBit) {
         return false;
      }

      if (historyA != null) {
         historyAView.close();
         historyA.close();
         historyBView.close();
         historyB.close();
      }

      TexFmt format = tenBit ? TexFmt.RGB10A2 : TexFmt.RGBA8;
      historyA = GpuCompat.createTexture(() -> "resolutionscaler_accum_history_a", format, w, h);
      historyAView = GpuCompat.view(historyA);
      historyB = GpuCompat.createTexture(() -> "resolutionscaler_accum_history_b", format, w, h);
      historyBView = GpuCompat.view(historyB);
      width = w;
      height = h;
      historyTenBit = tenBit;
      readingA = true;
      return true;
   }

   private static void ensureBuffer() {
      if (accumInfoBuffer == null) {
         accumInfoBuffer = new UboRing(() -> "resolutionscaler_accum_info", ACCUM_INFO_BYTES);
      }
   }
}
