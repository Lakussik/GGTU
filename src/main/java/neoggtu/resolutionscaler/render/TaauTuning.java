package neoggtu.resolutionscaler.render;

/**
 * The temporal upsampler's tunable parameters, bundled so the accumulate pass
 * takes one argument instead of seven.
 *
 * <p>These live in the config JSON rather than as shader constants for a
 * process reason, not an architectural one: every previous tuning round in this
 * shader cost a rebuild and a client restart, and {@code gradlew build} does not
 * even compile GLSL, so a typo only surfaces in-game. Being able to sweep the
 * kernel width across three values without leaving the world is the difference
 * between measuring and guessing, and guessing has already cost this project
 * days.
 *
 * @param kernelShape       0 = Gaussian, 1 = Lanczos-2, 2 = Catmull-Rom cubic
 *                          (the default since 2026-08-25 -- see
 *                          accumulate.fsh for the sweep that chose it).
 *                          {@link TemporalAccumulator#shapeStrengthScale} keeps
 *                          {@code accumStrength} meaning the same thing across
 *                          the three, so this field can be A/B'd on its own.
 * @param kernelWidth       Kernel half-width in OUTPUT pixels. The constant that
 *                          decides whether accumulation can exceed native -- see
 *                          the header of accumulate.fsh.
 * @param accumStrength     Denominator in {@code alpha = wsum / (wsum + s)}.
 * @param clampGammaStatic  Clip box width, in standard deviations, with a still
 *                          camera.
 * @param clampGammaMotion  Clip box width once motion reaches motionFullPx.
 * @param motionFullPx      Screen motion, in output pixels per frame, at which
 *                          clampGammaMotion is reached.
 * @param dither            Stochastic rounding on write, to keep sub-LSB
 *                          increments alive in the 8-bit history. Enables the
 *                          shader's own per-pixel gate rather than forcing noise
 *                          everywhere -- see the write in accumulate.fsh.
 * @param clampFloor        How much of the clip is applied per frame with a
 *                          still camera. Below 1 the clip becomes an
 *                          exponential approach instead of a hard snap, which
 *                          is what keeps the jitter-borne motion of the clip
 *                          box out of the picture.
 * @param adaptiveTrust     Derive clampGammaStatic from the measured frame rate
 *                          instead of using the value above. See
 *                          {@link TemporalAccumulator#adaptiveClampGammaStatic()}.
 * @param motionAccumScale  Multiplies accumStrength once motion reaches
 *                          motionFullPx. Below 1 the history is SHORTER while
 *                          moving, which is what keeps a panning image sharp --
 *                          each retained frame costs one more history resample,
 *                          and that is the loss the still image never pays.
 * @param errorFeedback     Carry the eight-bit write's quantisation residual in
 *                          the history's alpha and add it back next frame, in
 *                          place of the TPDF dither. Same unbiased accumulation
 *                          without the noise -- see the write in accumulate.fsh.
 *                          Takes precedence over {@code dither} when both are on.
 * @param disocclusion      Throw history away where the previous frame's depth
 *                          says the surface was hidden. FSR2's {@code depth
 *                          clip} pass, fed by GeometryHistory rather than by a
 *                          scattered reconstruction -- see accumulate.fsh.
 * @param shadingChange     Strength of the previous-frame luma comparison, the
 *                          FSR 3.1 shading-change term. 0 switches it off. It
 *                          shortens trails behind anything whose colour changes
 *                          without moving -- water, fire, torches, animated
 *                          blocks -- none of which Minecraft gives motion
 *                          vectors for.
 * @param entityMotion      Splat real screen-space motion vectors for entities
 *                          (A1). Everything else on this path reconstructs
 *                          motion from depth, which is exact for world geometry
 *                          and simply wrong for anything that moves on its own;
 *                          this is the only term that knows a mob from the wall
 *                          behind it. See EntityVelocity.
 * @param coverageReactive  Strength of the coverage-flicker term: how much
 *                          reactivity a pixel gets when the depth under it keeps
 *                          changing between frames. Aimed at alpha-tested
 *                          foliage, whose in/out coverage decision flips with
 *                          the jitter and whose pattern the history then
 *                          averages away -- measured 2026-08-28, see the
 *                          coverage block in accumulate.fsh. 0 switches it off,
 *                          and it is a trade rather than a fix: the same
 *                          flicker is what anti-aliases an ordinary silhouette.
 */
public record TaauTuning(
   int kernelShape,
   float kernelWidth,
   float accumStrength,
   float clampGammaStatic,
   float clampGammaMotion,
   float motionFullPx,
   boolean dither,
   float clampFloor,
   boolean adaptiveTrust,
   float motionAccumScale,
   boolean errorFeedback,
   boolean disocclusion,
   float shadingChange,
   boolean entityMotion,
   float coverageReactive
) {
   public static final TaauTuning DEFAULT =
      new TaauTuning(2, 1.13F, 4.0F, 1.5F, 0.75F, 1.0F, true, 0.25F, true, 0.4F, true, true, 0.5F, true, 0.0F);

   /**
    * Whether anything on this path needs the geometry record.
    *
    * <p>The coverage term counts, and it is the reason this is no longer only
    * about the PREVIOUS frame: it compares the two records, so switching the
    * pass off would take away the current one as well -- and with it the
    * dilation answer the accumulator now reads instead of recomputing.
    */
   public boolean needsGeometryHistory() {
      return this.disocclusion || this.shadingChange > 0.0F || this.coverageReactive > 0.0F;
   }
}
