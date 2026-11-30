package neoggtu.resolutionscaler.render;

/**
 * The sub-pixel offset sequence the whole temporal path is built on.
 *
 * <p>=====================================================================
 * WHY THERE IS A SECOND ORDERING, ADDED 2026-08-27
 * =====================================================================
 *
 * <p>A smear on a still camera was bisected to exactly two necessary
 * conditions -- the temporal path and the jitter -- and to which shaderpack is
 * loaded (Solas and BSL show it, Bliss and Complementary do not). Lowering the
 * jitter AMPLITUDE removes it, and in game it is gone by 50%, but amplitude
 * pays for that twice because it shrinks two different things at once:
 *
 * <ul>
 *   <li>the SPREAD of the point set, which is where super-resolution comes
 *       from -- every frame has to land somewhere new for the accumulator to
 *       have anything to resolve;
 *   <li>the STEP between consecutive frames, which is what a shaderpack's own
 *       temporal passes see. They resample their history every frame, and a
 *       history whose sub-pixel phase moved is resampled with a filter that
 *       takes the same bite out of contrast every time -- a coherent per-frame
 *       low-pass, which is exactly the measured signature of the smear.
 * </ul>
 *
 * <p>Those two are separable, because the step depends on the ORDER the points
 * are visited in and the spread does not. Walking the same Halton set
 * nearest-neighbour instead of in its natural order takes the mean step to 43%
 * of what it was -- about what an amplitude of 0.43 would give -- while the set
 * of positions, and therefore the coverage the accumulator eventually gets,
 * is bit-for-bit identical.
 *
 * <p>MEASURED BEFORE IT WAS BUILT, {@code tools/Ratchet.java jitter}: fine MTF
 * 0.427 reordered against 0.428 natural, i.e. no loss, where amplitude 50%
 * costs 0.404. What the simulation CANNOT show is the benefit -- the pack runs
 * where nothing here can see it -- so the acceptance test is in game, and this
 * ships DEFAULTED OFF so the A/B is one toggle.
 *
 * <p>The honest risk, stated because it is not zero: super-resolution lives
 * inside the history window (~13 frames at the shipped alpha), not over the
 * whole cycle, and a nearest-neighbour walk clusters neighbouring frames. The
 * measurement above says that cost is below the noise at 16 points; at the
 * longer sequences low render scales ask for, it is not re-measured.
 *
 * <p>THAT RISK CAME TRUE AT A LOW FRAME RATE, and it is now a rule rather than
 * a warning -- see {@link #smoothForRate}. The window is not a constant number
 * of frames: alpha is re-based onto time, so the window is roughly a constant
 * number of SECONDS and therefore shrinks, in frames, exactly as the frame rate
 * falls. Below the crossover the walk is spending a history that is shorter
 * than the cycle on a cluster of nearly equal phases, which is a systematic
 * phase bias rather than a shorter step, and the player sees it as thin content
 * crawling.
 */
public final class TemporalJitter {
   /**
    * =====================================================================
    * A CYCLE TIED TO TIME WAS TRIED AND REVERTED, 2026-08-27. DO NOT REDO.
    * =====================================================================
    *
    * <p>The reasoning was that anything the jitter drives repeats with the
    * sequence, so its frequency is {@code fps / points}: 15.6 Hz at 250 fps
    * where the eye integrates it away, 3.75 Hz at 60 where the eye is most
    * sensitive. The build shortened the sequence at low frame rates to hold the
    * cycle near 64 ms. IN GAME IT CHANGED NOTHING -- the ripple at 60 fps was
    * exactly as visible with four points as with sixteen.
    *
    * <p>Reverted rather than left in, because it was not free: four points cost
    * 6% of fine MTF at 60 fps ({@code tools/Ratchet.java jitter}), and paying
    * for a disproved hypothesis is worse than not having tried it.
    *
    * <p>What the same session then measured is that the lever at a low frame
    * rate is the jitter AMPLITUDE, not the cycle -- see {@link #rateScale}.
    *
    * <p>Reference frame time the automatic amplitude is expressed against, kept
    * equal to the accumulator's own 1/120 s so every frame-rate rule in this mod
    * agrees on where "no correction" is.
    */
   private static final float REFERENCE_FPS = 120.0F;
   /**
    * Floor on the automatic amplitude. At 30 fps and below the history is three
    * frames long and there is no super-resolution left to protect; the floor is
    * there so the pattern does not collapse to a single phase, which would turn
    * the temporal path into a plain blur.
    */
   private static final float MIN_RATE_SCALE = 0.15F;
   /**
    * Floor on the automatic amplitude under the NATURAL order, i.e. everywhere
    * the nearest-neighbour walk is not allowed to run. The player's call, and a
    * deliberate middle: the 0.15 floor above was calibrated against a defect the
    * walk was causing, and cutting to 25% at 60 fps costs 15% of fine MTF, but a
    * four-frame history is still a four-frame history, and 26.08 recorded the
    * screen shaking at 60 fps before the walk existed at all.
    */
   private static final float NATURAL_MIN_RATE_SCALE = 0.75F;
   /**
    * Fraction of the jitter cycle the history window has to cover before the
    * nearest-neighbour walk is allowed to run.
    *
    * <p>Half, and the number is the player's: they asked for the walk to start
    * at 150 fps, and at the shipped 16 points that is what half a cycle comes
    * to. Keeping it written as a fraction of the CYCLE rather than as a
    * frame-rate constant is what makes it move with the render scale -- 8 points
    * put the crossover near 75 fps, 16 near 150, 32 near 300.
    *
    * <p>THE FIRST BUILD OF THIS RULE USED THREE QUARTERS (~231 fps at 16
    * points), on the argument that the phases a short window misses are a
    * CONTIGUOUS block of the walk, so what never reaches the accumulator is a
    * one-sided piece of the sub-pixel range rather than a scattered quarter of
    * it. That argument is unchanged and still says three quarters is the safe
    * side; it was lowered deliberately, to cover a 165 Hz display, and the
    * exposure it buys is the band from 150 to ~230 fps where the smear the walk
    * cures does not occur (measured: it appears above 250) and the walk is
    * therefore running for nothing. If thin content crawls at 165 with vsync on,
    * this constant is the thing to put back.
    *
    * <p>0.49 -> 0.438 ON 2026-09-20, ON REQUEST: the crossover was to sit at 160
    * fps rather than 179. It is still expressed as a fraction of the CYCLE and
    * not as a frame rate, so it moves with the render scale the way it always
    * did -- what the request pins is one point on that curve, the player's own:
    * a render scale of 0.65 asks for {@code round(8 / 0.65^2)} = 19 points, and
    * {@code 0.438 * 19 / 0.052} = 160. The rest of the ladder follows from the
    * same arithmetic: 13 points cross at 110, 20 at 168, 40 at 337.
    *
    * <p>The exposure this buys is named above and has not changed in kind, only
    * in width: between the crossover and ~250 fps the walk runs where the smear
    * it cures has not been measured to occur. What DID change is the cost of
    * being wrong -- below the scale gate the walk is now the BOUNDED one, whose
    * crawl is held under {@link #CRAWL_BUDGET} by construction.
    */
   private static final float ORDER_COVERAGE = 0.438F;
   /**
    * Length of the history window in seconds, from the alpha column of
    * {@code tools/Ratchet.java fps}: 1/alpha divided by the frame rate lands on
    * 0.070 / 0.058 / 0.052 / 0.049 s at 60 / 120 / 240 / 480 fps. The asymptote
    * is what matters here, because the gate only ever opens at the fast end.
    */
   private static final float HISTORY_SECONDS = 0.052F;
   /** Width of the band around the crossover, as a ratio. */
   private static final float ORDER_HYSTERESIS = 1.12F;
   /**
    * The widest sub-pixel swing, IN OUTPUT PIXELS, the walk is allowed to carry.
    *
    * <p>=====================================================================
    * THE RATE GATE MODELS WHETHER THE RESIDUAL EXISTS, NOT HOW BIG IT LOOKS
    * =====================================================================
    *
    * <p>{@link #smoothForRate}'s coverage rule asks one question: does the
    * history window still span the cycle? Where it does not, the walk averages
    * adjacent phases and leaves "a standing sub-pixel bias that walks slowly
    * across the cycle" -- that method's own words, and the defect it was written
    * to gate out.
    *
    * <p>What neither that rule nor the amplitude rule in {@link #rateScale} ever
    * modelled is HOW LARGE that bias is ON THE SCREEN. The jitter is half a
    * LOW-RES pixel either way, and one low-res pixel is {@code 1/renderScale}
    * output pixels, so the same bias is drawn two and a half times bigger at a
    * render scale of 0.45 than at 0.8. The coverage rule cannot see that: it is
    * expressed in frames and phases, which are the same at every scale.
    *
    * <p>WHY IT HAD TO BE A SEPARATE CONDITION, and not a tweak to ORDER_COVERAGE:
    * the two rules disagree about direction. A lower render scale asks for a
    * LONGER sequence, which RAISES the coverage crossover and makes the walk
    * harder to earn -- so coverage already pushes the right way, and it is still
    * not enough, because the visibility grows at the same time. One rule is about
    * whether the accumulator can cancel the residual; this one is about whether
    * the eye can see what is left.
    *
    * <p>WHY THE ACCUMULATOR CANNOT CANCEL IT AT ALL, which is the part worth
    * keeping: accumulation is an exponential moving average, i.e. a low-pass
    * filter over frames. The natural Halton order is the most HIGH-frequency
    * sequence available -- consecutive points sit on opposite sides of the pixel
    * -- so the average kills it. The nearest-neighbour walk is by construction
    * the most LOW-frequency ordering of the same points, so it passes through the
    * filter untouched and reads as a slow, coherent drift rather than as noise.
    * That is why it shows on a smooth sky and not on texture, where there is no
    * steady gradient for a sub-pixel drift to slide along.
    *
    * <p>THE NUMBER IS FITTED TO TWO MEASURED POINTS, and that is stated plainly
    * rather than dressed up as a derivation. In game, 2026-09-20, with the
    * overlay confirming "smooth, 100%": the sky sways at the Performance and
    * Balance scales and does not at Quality. Half a low-res pixel in output
    * pixels is 1.111 at 0.45, 0.781 at 0.64, 0.694 at 0.72 and 0.625 at 0.80, so
    * the boundary lies between 0.64 and 0.72 and this sits in the middle of it.
    * Switching the walk off by hand removed the sway in the same session, which
    * is the control.
    *
    * <p>No hysteresis on this one, unlike the rate gate, and it needs none: the
    * render scale changes only when the player changes a setting, and that path
    * already calls {@link #reset()} when the target is resized.
    */
   private static final float ORDER_MAX_OUTPUT_SWING = 0.74F;
   /**
    * How much CRAWL the bounded order may carry, in OUTPUT pixels.
    *
    * <p>=====================================================================
    * WHAT CRAWL IS, AND WHY IT REPLACED AMPLITUDE AS THE CRITERION
    * =====================================================================
    *
    * <p>{@link #ORDER_MAX_OUTPUT_SWING} above gates the walk out where its
    * residual is large. That left the scales below it on the natural order,
    * and the natural order is what the walk was built to escape: 2026-09-20 in
    * game, at 936p and 200 fps, the overlay read "natural 100%" and the smear
    * was back. Both orders are wrong there, so the fix is a third one.
    *
    * <p>The two known orders are the two EXTREMES of one axis. What the eye
    * sees is not the size of the history window's centre of mass but how FAST
    * it moves: a centre that hops every frame is ordinary TAA shimmer, fused by
    * the display and the eye, while a centre that sweeps smoothly is a picture
    * that crawls. Measured with {@code tools/Jitter.java} as the first two
    * harmonics of the centre's trajectory over the closed cycle -- the slowest
    * thing a permutation can produce -- in output pixels:
    *
    * <pre>
    *   scale 0.64, 20 points, window 13     natural 0.035   walk 0.308
    *   scale 0.45, 40 points, window 13     natural 0.082   walk 0.682
    * </pre>
    *
    * <p>The walk is eight times the natural order on a quantity where the two
    * are within a factor of two on raw amplitude. That is the same lesson the
    * sky-noise guard learned twice over: amplitude is the wrong feature, the
    * discriminator is FREQUENCY. See the coherence guard in {@code denoise.fsh}.
    *
    * <p>0.10 is the noticeability line quoted by the tool, and both measured
    * facts sit on the right side of it: every natural-order figure is below it
    * and the walk at 0.64, which visibly swayed the sky, is three times above.
    */
   private static final float CRAWL_BUDGET = 0.10F;
   /** The natural Halton order: no permutation at all. */
   public static final int ORDER_NATURAL = 0;
   /** The unconstrained nearest-neighbour walk. */
   public static final int ORDER_WALK = 1;
   /** The walk with a bound on how far the history window's centre may drift. */
   public static final int ORDER_BOUNDED = 2;
   private static int frameIndex = 0;
   /** Whether the frame rate currently allows a walk of either kind. */
   private static boolean smoothActive = false;
   /**
    * Whether the history window spans the whole cycle, with its own band --
    * the only place the unleashed walk is allowed. See orderForRate.
    */
   private static boolean fullCover = false;
   /**
    * DIAGNOSTIC, session only: an order forced by Ctrl+U instead of the rule,
    * or -1 for the rule. See {@link #cycleForcedOrder}.
    */
   private static int forcedOrder = -1;

   /**
    * Ctrl+U: rule -> natural -> walk -> bounded -> rule. Returns the new value
    * (-1 = rule). Not saved: it exists to answer one question -- does the order
    * itself make the smear, at an unchanged frame rate -- and a forced order
    * surviving a restart would be a trap.
    */
   public static int cycleForcedOrder() {
      forcedOrder = forcedOrder >= ORDER_BOUNDED ? -1 : forcedOrder + 1;
      return forcedOrder;
   }

   public static int forcedOrder() {
      return forcedOrder;
   }

   private static long stateLogNanos;
   private static int loggedOrder = -2;
   private static int loggedForced = -2;

   /**
    * The jitter state in latest.log -- on every change of order and every five
    * seconds otherwise. Added 2026-09-27 because a screenshot pair could not be
    * told apart: the overlay is hidden under F1, and without this the log says
    * nothing about which order a given moment ran.
    *
    * <p>The five-second repeat only with the performance overlay on (release
    * cleanup, 2026-09-30): a change of order is rare and always worth a line, the
    * same state every five seconds is a quarter of an ordinary player's log.
    */
   public static void logState(float sustainedFps, int points, int width, int height, float renderScale) {
      long now = System.nanoTime();
      boolean changed = activeOrder != loggedOrder || forcedOrder != loggedForced;
      boolean repeat = neoggtu.resolutionscaler.ResolutionScalerConfig.get().isPerformanceOverlayEnabled();
      if (!changed && (!repeat || now - stateLogNanos < 5_000_000_000L)) {
         return;
      }

      stateLogNanos = now;
      loggedOrder = activeOrder;
      loggedForced = forcedOrder;
      String name = activeOrder == ORDER_WALK ? "ходьба" : activeOrder == ORDER_BOUNDED ? "поводок" : "натуральный";
      neoggtu.resolutionscaler.ResolutionScaler.LOGGER.info(
         "ResolutionScaler: джиттер — порядок {}{}, настоящих {} к/с, амплитуда {} %, точек {}, рендер {}x{} ({})",
         new Object[]{name, forcedOrder >= 0 ? " (ПРИНУДИТЕЛЬНО, Ctrl+U)" : "", Math.round(sustainedFps), activePercent(), points, width, height,
            String.format(java.util.Locale.ROOT, "%.2f", renderScale)}
      );
   }
   /** Which of the three orders was resolved last frame, for the overlay. */
   private static int activeOrder = ORDER_NATURAL;
   /** Cached nearest-neighbour permutation, rebuilt when the length changes. */
   private static int[] smoothOrder;
   private static int smoothOrderLength;
   /** Cached bounded permutation; the scale is part of the key, it sets the budget. */
   private static int[] boundedOrder;
   private static int boundedOrderLength;
   private static float boundedOrderScale;
   /** Amplitude actually used last frame, for the diagnostic overlay. */
   private static float activeScale = 1.0F;

   private TemporalJitter() {
   }

   /**
    * Stop the walk, and say so on the overlay.
    *
    * <p>THE AMPLITUDE IS CLEARED HERE, and that is the fix for an instrument
    * that lied. Every caller of this method is a path where the world is about
    * to be rendered with NO jitter at all -- the upscaler off, the classic path,
    * diagnostic 5, diagnostic 1 -- and {@code activeScale} used to keep whatever
    * the last jittered frame put there. So the overlay went on announcing
    * "jitter 100%" while nothing was being jittered, which is the worst possible
    * reading for the one line whose entire job is to let the rate rule be
    * checked from inside the game. Reported 2026-08-28 as part of "the overlay
    * froze".
    *
    * <p>Harmless on the one caller that is NOT a stop -- the resize branch --
    * because it goes straight on to resolve and record this frame's amplitude a
    * few lines later.
    */
   public static void reset() {
      frameIndex = 0;
      activeScale = 0.0F;
   }

   /**
    * The amplitude in use right now, in percent, for the overlay. Without it
    * the rule in {@link #rateScale} is unfalsifiable from inside the game: the
    * whole claim is that this number moves with the frame rate.
    */
   public static int activePercent() {
      return Math.round(activeScale * 100.0F);
   }

   /** Records what the caller resolved, so the overlay reports fact, not formula. */
   public static void recordScale(float scale) {
      activeScale = scale;
   }

   /**
    * The amplitude the frame rate asks for, as a multiplier on the user's own
    * setting. 1.0 at and above the reference rate, falling with the frame time.
    *
    * <p>=====================================================================
    * WHY AMPLITUDE IS THE LEVER AT A LOW FRAME RATE
    * =====================================================================
    *
    * <p>alpha is re-based onto time, so at 60 fps it lands near 0.235 and the
    * history is about four frames long. Four aliased samples cannot cancel the
    * alias of high-frequency content no matter how they are arranged -- which
    * is why neither the ordering nor the cycle length changed anything there,
    * and why the accumulator has always shaken at 60 fps. The excursion of the
    * sub-pixel phase is what carries that alias, so shrinking it shrinks the
    * shake directly, instead of attenuating the band it lives in.
    *
    * <p>MEASURED at 60 fps with alpha held constant, {@code Ratchet.java
    * shimmer}, foliage shake against fine MTF:
    *
    * <pre>
    *   kernel width 1.90   shake -15%   detail -27%
    *   amplitude    75%    shake -12%   detail  -2%
    *   amplitude    50%    shake -35%   detail  -8%
    * </pre>
    *
    * <p>Amplitude dominates the width rule by roughly eight to one. The old note
    * in TemporalAccumulator that "the only lever is the kernel width" was
    * written before this was measured and is superseded.
    *
    * <p>=====================================================================
    * WHY IT IS THE SQUARE OF THE RATIO, AND NOT THE RATIO
    * =====================================================================
    *
    * <p>The first version of this shipped {@code REFERENCE_FPS / fps}, which is
    * inverted -- at 60 fps it returns 2, the clamp takes it to 1, and the rule
    * did NOTHING. That is not a rounding error: it cost a whole in-game test,
    * and it was caught only because the overlay prints the RESOLVED amplitude
    * and the player read 25% back at a slider setting of 25%. Printing the
    * resolved value rather than the formula is what made a silent no-op
    * visible; keep it printed.
    *
    * <p>With the direction fixed, the ratio itself is still too weak, and that
    * is a measurement rather than a guess: at 60 fps the ripple stays visible
    * down to an amplitude of 37% and disappears at 25%, while the linear rule
    * asks for 50%. The reason is that the defect's own frequency is the FRAME
    * RATE -- it is a per-frame residual. At 250 Hz the eye fuses it whatever
    * its size, at 60 Hz it does not, so the visibility threshold falls much
    * faster than linearly while the amplitude rule was compensating linearly.
    *
    * <p>Squaring lands the rule on the measured points: 100% at 120 fps and
    * above (250 fps untouched, which is the control), 25% at 60 -- exactly what
    * the player found by hand -- and it keeps falling below that, where the
    * floor takes over. The floor exists because at those rates the honest
    * answer is the classic path, not a temporal one with no jitter left.
    *
    * <p>=====================================================================
    * WHY IT NOW APPLIES ONLY UNDER THE NEAREST-NEIGHBOUR WALK, 2026-08-28
    * =====================================================================
    *
    * <p>Every number above was measured with the walk ON -- it was the shipped
    * setting the day the ripple was bisected -- so the rule was paying for a
    * defect the walk was causing. With {@link #smoothForRate} keeping the walk
    * off below its crossover, the natural order at a low frame rate no longer
    * has that defect, and most of the cut is a pure loss there: 25% at 60 fps
    * costs 15% of fine MTF ({@code Ratchet.java jitter}, 0.367 against 0.432),
    * plus the anti-aliasing that fewer phases would have given.
    *
    * <p>So the curve is the same and only the FLOOR differs -- 0.15 under the
    * walk, {@link #NATURAL_MIN_RATE_SCALE} without it. Since the square is
    * already clamped to 1.0 at 120 fps and the walk is gated well above that,
    * what ships is: full amplitude at 120 and up, easing to three quarters just
    * under it, three quarters all the way down. The 0.15 branch is unreachable
    * as configured and is kept because the crossover is a constant someone may
    * lower again -- and the overlay prints the resolved amplitude, so which
    * branch ran is visible rather than assumed.
    */
   public static float rateScale(float sustainedFps, boolean smoothOrder) {
      if (!(sustainedFps > 1.0F)) {
         return 1.0F;
      }

      // Under the natural order the same curve runs into a much higher floor:
      // the walk's defect is not there to be paid for, but a four-frame history
      // still cannot average the alias away, and the player asked for a quarter
      // off rather than nothing. The floor is what actually bites -- the square
      // reaches 0.75 already at 104 fps -- so this reads as "full amplitude at
      // 120 and above, easing to 75% just below it, 75% from there down".
      float floor = smoothOrder ? MIN_RATE_SCALE : NATURAL_MIN_RATE_SCALE;

      float ratio = sustainedFps / REFERENCE_FPS;
      return Math.max(floor, Math.min(1.0F, ratio * ratio));
   }

   /**
    * Whether the nearest-neighbour walk is allowed to run right now.
    *
    * <p>=====================================================================
    * WHY THE ORDERING IS GATED ON THE FRAME RATE
    * =====================================================================
    *
    * <p>The walk trades the ORDER of the phases for a shorter per-frame step,
    * and it is free only while the history window is long enough to still see
    * every phase in the cycle. Whether it is depends on the frame rate, because
    * alpha is re-based onto time: measured with {@code tools/Ratchet.java fps},
    * 1/alpha is 4.2 frames at 60 fps, 7.0 at 120, 12.5 at 240 and 23.6 at 480 --
    * i.e. the window holds roughly a fixed 0.05 s and its length IN FRAMES is
    * proportional to the rate.
    *
    * <p>So the same reordering means two different things at the two ends. Where
    * the window covers the cycle, clustering only changes the sequence the
    * accumulator sees the phases in, and the in-game result was the smear gone.
    * Where the window is a quarter of the cycle -- 60 fps, 16 points -- it
    * averages four ADJACENT phases instead of four spread ones, which is not a
    * smaller step but a standing sub-pixel bias that walks slowly across the
    * cycle. The player reported exactly that: smear cured, thin content
    * crawling, and worst between 60 and 120 fps.
    *
    * <p>Hence the gate: allow the walk only while the window covers at least
    * {@link #ORDER_COVERAGE} of the cycle. It is written in terms of the CYCLE
    * rather than as a frame-rate constant so that a lower render scale, which
    * asks for a longer sequence, raises the bar by itself -- at 8 points the
    * crossover is near 115 fps, at 16 near 230, at 32 near 460.
    *
    * <p>Sanity check against the one number the player measured independently:
    * the smear this ordering exists to cure was found to appear above 250 fps
    * and to be absent under any frame limiter. At the shipped 16 points the gate
    * opens at 231. The cure switches on just where the disease starts, which is
    * the coincidence one wants and which no fitting went into.
    *
    * <p>The hysteresis is not decoration. The ordering is a PERMUTATION, so
    * flipping it mid-cycle can revisit or skip a phase; the smoothed frame rate
    * this reads is already a 0.5 s average, and the band keeps a rate hovering
    * on the crossover from renumbering the phases under the accumulator. Same
    * argument that the reverted cycle-length rule needed, and the reason it was
    * asymmetric there too.
    */
   public static int orderForRate(boolean enabled, float sustainedFps, int sequenceLength, float renderScale) {
      if (forcedOrder >= 0) {
         // A/B at the SAME frame rate (Ctrl+U, 2026-09-27): the automatic rule
         // ties the order to the frame rate, so "natural fixed it" always came
         // with a different fps too. The bands keep running underneath so that
         // releasing the force lands where the rule would have been.
         smoothActive = forcedOrder != ORDER_NATURAL;
         activeOrder = forcedOrder;
         return activeOrder;
      }

      if (!enabled) {
         smoothActive = false;
         activeOrder = ORDER_NATURAL;
         return ORDER_NATURAL;
      }

      float onAbove = ORDER_COVERAGE * sequenceLength / HISTORY_SECONDS;
      float offBelow = onAbove / ORDER_HYSTERESIS;
      if (smoothActive ? sustainedFps < offBelow : sustainedFps > onAbove) {
         smoothActive = !smoothActive;
      }

      if (!smoothActive) {
         activeOrder = ORDER_NATURAL;
         return ORDER_NATURAL;
      }

      // HOW BIG THE RESIDUAL LOOKS, which the coverage rule above cannot see --
      // see ORDER_MAX_OUTPUT_SWING. Half a low-res pixel, in output pixels.
      //
      // WHAT CHANGED 2026-09-20: this used to fall back to the natural order,
      // and the natural order is what the walk exists to avoid -- the player hit
      // exactly that at 936p and 200 fps, with the smear back. The scale rule
      // still stands, it just no longer picks between "walk" and "nothing": below
      // it the walk is rebuilt with a bound on its crawl instead of abandoned.
      //
      // Checked AFTER the hysteresis band now rather than before it, and that is
      // safe for the reason the band exists at all: the band protects a crossover
      // the frame rate wanders across, while the scale is a setting, and changing
      // it resizes the target, which calls reset() anyway.
      if (0.5F / Math.max(renderScale, 0.05F) > ORDER_MAX_OUTPUT_SWING) {
         fullCover = false;
         activeOrder = ORDER_BOUNDED;
         return activeOrder;
      }

      // THE UNLEASHED WALK ONLY WHERE IT IS ACTUALLY FREE, 2026-09-27.
      //
      // Above the scale gate this used to hand out the plain walk from the
      // coverage crossover up, on the strength of "0.80 / 13 points: walk and
      // natural bit-for-bit the same". That measurement was taken at a window of
      // 13 frames -- the WHOLE cycle, where any permutation has the same centre
      // of mass. Between the crossover and full cover the window is 44-99 % of
      // the cycle, and nobody measured there. Measured now, on this class itself
      // (crawlAt, output pixels, budget 0.10):
      //
      //   scale 0.80, 12 points   110 fps  150 fps  165 fps  200 fps  240 fps
      //     natural                0.071    0.046    0.034    0.021    0.000
      //     walk                   0.365    0.237    0.172    0.110    0.000
      //     bounded                0.087    0.073    0.075    0.058    0.000
      //
      // and the same shape at 0.70 / 0.72 / 0.75 / 0.85 / 0.90 -- the walk two to
      // four times over budget in exactly the band a shaderpack runs at on a
      // strong card. Reported 2026-09-27 on 26.x: a static camera smearing with
      // every pack, not in vanilla (hundreds of fps: the window covers the
      // cycle), gone the moment the overlay flips to natural.
      //
      // So below full cover the bounded order runs here too -- the one whose
      // crawl is held under CRAWL_BUDGET by construction -- and the plain walk,
      // with its shortest hop, is kept for where the window spans the cycle and
      // its crawl is zero by arithmetic rather than by hope. The band sits ABOVE
      // the cover point (on at 1.12x, off at 1.0x), so the walk never runs at a
      // window shorter than the cycle; and it has one because the two orders are
      // different permutations, the hazard ORDER_HYSTERESIS exists for.
      float coverAt = sequenceLength / HISTORY_SECONDS;
      if (fullCover ? sustainedFps < coverAt : sustainedFps > coverAt * ORDER_HYSTERESIS) {
         fullCover = !fullCover;
      }

      activeOrder = fullCover ? ORDER_WALK : ORDER_BOUNDED;
      return activeOrder;
   }

   /**
    * What the gate resolved to last frame, for the overlay. Printed for the same
    * reason the amplitude is: a rule nobody can read back is a rule nobody can
    * disprove, and an inverted ratio already shipped once behind exactly that.
    */
   public static boolean isSmoothActive() {
      return smoothActive;
   }

   /** Which of the three orders ran last frame, for the overlay. */
   public static int activeOrderKind() {
      return activeOrder;
   }

   public static void next(int sequenceLength, int orderKind, float renderScale, float[] out) {
      int slot = frameIndex % sequenceLength;
      frameIndex++;
      int[] permutation = orderKind == ORDER_WALK
         ? order(sequenceLength)
         : orderKind == ORDER_BOUNDED ? bounded(sequenceLength, renderScale) : null;
      int haltonIndex = (permutation != null ? permutation[slot] : slot) + 1;
      out[0] = halton(haltonIndex, 2) - 0.5F;
      out[1] = halton(haltonIndex, 3) - 0.5F;
   }

   /**
    * Nearest-neighbour walk over the point set: start at the first point, then
    * always take the closest one not visited yet. Same points, same spread,
    * shorter hops.
    */
   private static int[] order(int length) {
      if (smoothOrder != null && smoothOrderLength == length) {
         return smoothOrder;
      }

      float[] px = new float[length];
      float[] py = new float[length];
      for (int i = 0; i < length; i++) {
         px[i] = halton(i + 1, 2);
         py[i] = halton(i + 1, 3);
      }

      int[] built = new int[length];
      boolean[] used = new boolean[length];
      used[0] = true;
      for (int k = 1; k < length; k++) {
         int prev = built[k - 1];
         int best = -1;
         float bestDistance = Float.MAX_VALUE;
         for (int c = 0; c < length; c++) {
            if (used[c]) {
               continue;
            }

            float dx = px[c] - px[prev];
            float dy = py[c] - py[prev];
            float d = dx * dx + dy * dy;
            if (d < bestDistance) {
               bestDistance = d;
               best = c;
            }
         }

         built[k] = best;
         used[best] = true;
      }

      smoothOrder = built;
      smoothOrderLength = length;
      return built;
   }

   /**
    * The walk with a leash: the shortest hops that keep the history window's
    * centre of mass from sweeping.
    *
    * <p>=====================================================================
    * BUILT AND THEN CHECKED, WHICH IS THE WHOLE POINT
    * =====================================================================
    *
    * <p>The tolerance is not a fitted constant. The build is run at a series of
    * tolerances, the result is MEASURED, and the loosest tolerance whose crawl
    * fits {@link #CRAWL_BUDGET} wins -- loosest, because a looser leash is a
    * shorter hop, and the hop is what cures the smear. So the order carries a
    * property rather than a hope, and if the point set or the budget ever
    * changes the number moves with it instead of going quietly stale.
    *
    * <p>WHY THE WORST WINDOW AND NOT THE CURRENT ONE. The window is
    * {@code 0.052 * fps} frames, so it moves with the frame rate, while the
    * permutation may not: rebuilding it mid-cycle would skip or repeat phases,
    * which is the same hazard {@link #ORDER_HYSTERESIS} exists to prevent. So
    * the order is built once per length and scale, and it has to hold across
    * every window it will be used at -- from the coverage gate's floor up to the
    * cycle length, above which the centre of mass stops depending on the order
    * at all. The first draft of this checked only one window and was WRONG:
    * crawl is not monotonic in the window, and an order tuned at 10 frames read
    * 0.0997 there and 0.1165 at 13. Measured, not reasoned.
    *
    * <p>WHY THE NATURAL ORDER IS STILL A CANDIDATE. A greedy walk is myopic:
    * with a tight leash it can paint itself into a corner and end up with hops
    * LONGER than the natural order's while buying nothing. At a render scale of
    * 0.45 that is exactly what happens. Comparing against the natural order and
    * keeping the better of the two costs one comparison and removes a whole
    * class of silent regression.
    */
   private static int[] bounded(int length, float renderScale) {
      if (boundedOrder != null && boundedOrderLength == length && boundedOrderScale == renderScale) {
         return boundedOrder;
      }

      // CENTRED, unlike the plain walk above. The nearest-neighbour rule only
      // ever looks at differences, so the half-pixel offset cancels there; the
      // leash is on the centre of mass RELATIVE TO THE PIXEL CENTRE, and with
      // uncentred points it would be measuring the distance to the corner.
      float[] px = new float[length];
      float[] py = new float[length];
      for (int i = 0; i < length; i++) {
         px[i] = halton(i + 1, 2) - 0.5F;
         py[i] = halton(i + 1, 3) - 0.5F;
      }

      int[] natural = new int[length];
      for (int i = 0; i < length; i++) {
         natural[i] = i;
      }

      // The shortest window this order can meet, straight out of the coverage
      // gate: below it the natural order runs instead, so nothing here has to
      // hold there.
      int from = Math.max(1, (int)Math.ceil(ORDER_COVERAGE * length));
      float budget = CRAWL_BUDGET * renderScale;
      float lo = 0.0F;
      float hi = 1.0F;
      int[] best = null;
      // Fourteen halvings pin the tolerance to 6e-5 of a low-res pixel, which is
      // far finer than anything downstream can tell apart.
      for (int i = 0; i < 14; i++) {
         float mid = 0.5F * (lo + hi);
         int[] candidate = constrained(px, py, length, from, mid);
         if (worstCrawl(px, py, candidate, from) <= budget) {
            best = candidate;
            lo = mid;
         } else {
            hi = mid;
         }
      }

      int[] chosen = best == null || meanStep(px, py, best) >= meanStep(px, py, natural) ? natural : best;
      boundedOrder = chosen;
      boundedOrderLength = length;
      boundedOrderScale = renderScale;
      return chosen;
   }

   /**
    * Nearest unvisited point among those that keep the trailing window's centre
    * of mass within {@code tolerance} of the pixel centre; if none qualifies,
    * the one that leaves the centre closest. That fallback is what makes the
    * constraint total -- the walk can always be continued, it just stops being
    * short -- so there is no failure branch anywhere above.
    */
   private static int[] constrained(float[] px, float[] py, int length, int window, float tolerance) {
      int[] built = new int[length];
      boolean[] used = new boolean[length];
      used[0] = true;
      for (int k = 1; k < length; k++) {
         int prev = built[k - 1];
         int best = -1;
         float bestDistance = Float.MAX_VALUE;
         int fallback = -1;
         float fallbackDrift = Float.MAX_VALUE;
         for (int c = 0; c < length; c++) {
            if (used[c]) {
               continue;
            }

            // The tail as it would be WITH this candidate: itself plus the
            // frames already chosen, up to the window. Early in the cycle the
            // tail is shorter than the window, which is correct -- the history
            // fills from the first frame too.
            int count = Math.min(window, k + 1);
            float cx = px[c];
            float cy = py[c];
            for (int back = 1; back < count; back++) {
               cx += px[built[k - back]];
               cy += py[built[k - back]];
            }

            cx /= count;
            cy /= count;
            float drift = (float)Math.sqrt(cx * cx + cy * cy);
            if (drift < fallbackDrift) {
               fallbackDrift = drift;
               fallback = c;
            }

            if (drift > tolerance) {
               continue;
            }

            float dx = px[c] - px[prev];
            float dy = py[c] - py[prev];
            float d = dx * dx + dy * dy;
            if (d < bestDistance) {
               bestDistance = d;
               best = c;
            }
         }

         built[k] = best >= 0 ? best : fallback;
         used[built[k]] = true;
      }

      return built;
   }

   /** The worst crawl across every window the order will be used at. */
   private static float worstCrawl(float[] px, float[] py, int[] order, int from) {
      float worst = 0.0F;
      for (int window = from; window < order.length; window++) {
         worst = Math.max(worst, crawlAt(px, py, order, window));
      }

      return worst;
   }

   /**
    * The visible part of the drift: the first two harmonics of the history
    * window's centre of mass around the closed cycle, in LOW-RES pixels.
    *
    * <p>The accumulator is an exponential moving average, so what it shows is
    * that centre. The fundamental is the slowest motion a permutation of a cycle
    * can produce -- one sweep per cycle, {@code fps / length} hertz -- and the
    * second harmonic is taken as well because a figure-of-eight tour would put
    * a zero in the first and still crawl. Everything faster is shimmer the eye
    * and the display fuse, which is what the natural order has always been.
    */
   private static float crawlAt(float[] px, float[] py, int[] order, int window) {
      int n = order.length;
      int count = Math.min(window, n);
      float[] cx = new float[n];
      float[] cy = new float[n];
      for (int s = 0; s < n; s++) {
         float sx = 0.0F;
         float sy = 0.0F;
         for (int k = 0; k < count; k++) {
            // The cycle repeats without end, so windows that straddle the seam
            // are as real as any other and are measured the same way.
            int idx = order[(s + k) % n];
            sx += px[idx];
            sy += py[idx];
         }

         cx[s] = sx / count;
         cy[s] = sy / count;
      }

      float worst = 0.0F;
      for (int harmonic = 1; harmonic <= 2; harmonic++) {
         double reX = 0.0;
         double imX = 0.0;
         double reY = 0.0;
         double imY = 0.0;
         for (int s = 0; s < n; s++) {
            double angle = -2.0 * Math.PI * harmonic * s / n;
            double cos = Math.cos(angle);
            double sin = Math.sin(angle);
            reX += cx[s] * cos;
            imX += cx[s] * sin;
            reY += cy[s] * cos;
            imY += cy[s] * sin;
         }

         // Amplitude of the sinusoid rather than the series coefficient: *2/n.
         double ampX = 2.0 * Math.sqrt(reX * reX + imX * imX) / n;
         double ampY = 2.0 * Math.sqrt(reY * reY + imY * imY) / n;
         worst = Math.max(worst, (float)Math.sqrt(ampX * ampX + ampY * ampY));
      }

      return worst;
   }

   /** Mean hop between consecutive frames over the closed cycle -- the thing being bought. */
   private static float meanStep(float[] px, float[] py, int[] order) {
      int n = order.length;
      double step = 0.0;
      for (int k = 0; k < n; k++) {
         float dx = px[order[(k + 1) % n]] - px[order[k]];
         float dy = py[order[(k + 1) % n]] - py[order[k]];
         step += Math.sqrt(dx * dx + dy * dy);
      }

      return (float)(step / n);
   }

   private static float halton(int index, int base) {
      float result = 0.0F;
      float fraction = 1.0F / base;

      for (int i = index; i > 0; fraction /= base) {
         result += fraction * (i % base);
         i /= base;
      }

      return result;
   }
}
