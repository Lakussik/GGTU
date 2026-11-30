package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScaler;
import neoggtu.resolutionscaler.ResolutionScalerConfig;

/**
 * How evenly the images actually reach the display -- the one thing the frame
 * counter cannot say.
 *
 * <p>=====================================================================
 * WHY COUNTING FRAMES WAS NEVER GOING TO SETTLE THIS
 * =====================================================================
 *
 * <p>The counter reports "55 real + 110 generated" and that number is correct
 * and useless for the complaint it is asked about. Three images a cycle count as
 * three whether they leave a slot apart or three microseconds apart, and in the
 * second case the display shows ONE of them: the other two are overwritten
 * before it ever scans them out. Every 3x report so far -- "generated frames
 * exist but it is not smoother", "it judders as if there were no frames" -- is
 * the shape of that failure, and the counter agreed with the mod every time.
 *
 * <p>So this measures the GAP between consecutive presents against the gap the
 * pacer intended ({@link FramePacer#slotNanos()}), and reports four numbers per
 * second, each of which rules something out:
 *
 * <ul>
 *   <li>EVEN -- share of gaps within a quarter of a slot of the target. This is
 *       the headline: at 100 % the pacing is doing exactly what it claims and
 *       any remaining complaint is about something else entirely (interpolation
 *       artefacts, input sampled once per real frame, or simply that above half
 *       the refresh rate 3x cannot be smoother than 2x -- see FramePacer).
 *   <li>CLUMPED -- gaps under half a slot, per second. These are the images that
 *       cost their full render and reached nobody. A non-zero clump count next
 *       to a healthy frame counter IS the "generated but not smoother" bug, in
 *       one number.
 *   <li>WORST -- the largest deviation in the window, in milliseconds. A high
 *       even-share with a large worst value is a periodic hitch rather than a
 *       broken cadence, and those have different causes.
 *   <li>SHADOWS -- how many images were held back because they came due inside
 *       the shaderpack's shadow pass, where presenting would corrupt the shadow
 *       map ({@link FramePresenter#onRenderPassFinished}). This is counted
 *       separately because it is a SUSPECT, not a side note: at 3x the first mid
 *       present falls very early in the frame's work -- roughly a slot after the
 *       work begins -- which is exactly where a shaderpack renders shadows,
 *       while at 2x the single mid present falls in the middle of the frame and
 *       misses that window entirely. That asymmetry would produce judder on 3x
 *       and none on 2x, which is the report.
 * </ul>
 *
 * <p>The numbers are taken on the CPU, at the instant the swap RETURNS. That is
 * where the pacer acts, so it is the right place to judge the pacer; it is NOT
 * the instant the pixels change if the GPU is running a queue behind. If this
 * line ever reads 100 % even while the picture still judders, that gap is the
 * next thing to measure, and it is a different instrument.
 *
 * <p>=====================================================================
 * THE SECOND LINE: WHICH OF THE THREE IMAGES IS THE BAD ONE -- 2026-09-05
 * =====================================================================
 *
 * <p>The four numbers above are a per-second average over ALL gaps, and at 3x
 * that turned out to be exactly the wrong shape of summary. Two builds in a row
 * they read "even 30 %, then even 34 %" -- pinned to one gap in three while the
 * clump count swung between 13 % and 32 % -- which says one gap is right and the
 * other two are wrong in ways that average into a number that does not move. A
 * fix was aimed at the budget on that evidence ({@link FramePacer#SLACK_USE},
 * 0.7 to 0.9) and changed nothing, because the average could not say WHICH gap
 * was failing and therefore could not say why.
 *
 * <p>So every present now carries its POSITION IN THE CYCLE and the numbers are
 * kept per position: 0 is the image that ends the cycle (the last synthetic one,
 * presented by the render loop), 1 and 2 are the mid presents the park places
 * ({@link FramePacer#parkThroughMids}). A gap is attributed to the present that
 * ENDS it. Alongside each one:
 *
 * <ul>
 *   <li>MEAN GAP and its min/max -- where that image actually lands, and how much
 *       it moves. The park is precise to a fraction of a millisecond, so a wide
 *       spread on a parked image means something after the park is moving it.
 *   <li>BLOCK -- how long {@code glfwSwapBuffers} held the render thread for THAT
 *       present. This is the suspect the aggregate slack number cannot see: the
 *       park wakes at the deadline and only then calls the present, so a swap
 *       that blocks half a slot pushes the NEXT deadline into the past and the
 *       image after it clumps. The mechanism would then be breaking its own
 *       schedule, and no budget could fix that.
 *   <li>UNPLACED -- mid images per second the below-grid park did not place at
 *       all, so they fell through to {@link FramePresenter#flushPending} at the
 *       top of the next cycle and went out adjacent to something else. This is
 *       the budget hypothesis in one number: if it is near zero the budget is
 *       fine and the fault is in the block column.
 * </ul>
 *
 * <p>Plus the cycle length itself (mean, min, max) against the slot the pacer
 * derived from it. Below the grid the slot is one third of a SMOOTHED cycle, so
 * a cycle that swings +-30 % from frame to frame makes the last gap absorb every
 * bit of that swing -- a third hypothesis, and this pair of numbers is what
 * tests it.
 */
public final class PresentPacing {
   private static final long REPORT_INTERVAL_NANOS = 1000000000L;
   /** Anything longer is a hitch or a load screen, not a frame interval. */
   private static final long MAX_PLAUSIBLE_GAP_NANOS = 200000000L;
   /** How far off the slot a gap may be and still count as even. */
   private static final double EVEN_TOLERANCE = 0.25;
   /** Under this share of a slot, two images are one image to the display. */
   private static final double CLUMP_SHARE = 0.5;
   /**
    * Positions an image can occupy in one cycle: the end-of-loop present and up
    * to three mid presents. Sized by the multiplier's maximum, not by the current
    * one, so the arrays never have to be resized underneath a running window.
    *
    * <p>MUST FOLLOW {@code FramePacer.MAX_MULTIPLIER}. Everything out of range is
    * folded into {@link #SLOT_CYCLE_END} below, so a short array does not crash
    * -- it silently files the last image of the cycle under the first one's
    * column and makes the instrument lie about the very mode being measured.
    */
   private static final int SLOTS = FramePacer.MAX_MULTIPLIER;
   /** Position of the image that ends the cycle, i.e. the one the loop presents. */
   public static final int SLOT_CYCLE_END = 0;

   private static long lastPresentNanos;
   private static long windowStartNanos;
   private static int gaps;
   private static int evenGaps;
   private static int clumpedGaps;
   private static long worstDeviationNanos;
   private static int shadowDefers;
   private static boolean shadowDeferPending;

   /** Per-position accumulators for the breakdown line -- see the header. */
   private static final int[] slotGaps = new int[SLOTS];
   private static final int[] slotEvenGaps = new int[SLOTS];
   private static final long[] slotGapSumNanos = new long[SLOTS];
   private static final long[] slotGapMinNanos = new long[SLOTS];
   private static final long[] slotGapMaxNanos = new long[SLOTS];
   private static final int[] slotBlocks = new int[SLOTS];
   private static final long[] slotBlockSumNanos = new long[SLOTS];
   private static int unplacedMids;
   /**
    * Images placed from a point BETWEEN frames rather than at a render pass
    * boundary -- the framerate limiter's sleep, or one of the tick points. Below
    * the grid that is where almost every image goes, so a zero here next to a
    * non-zero "unplaced" is the signature of the pacing having nowhere to work.
    */
   private static int tickPoints;
   private static int endHolds;
   private static long endHoldSumNanos;
   /** Start of the cycle being timed, i.e. the last end-of-loop present. */
   private static long cycleStartNanos;
   private static int cycles;
   private static long cycleSumNanos;
   private static long cycleMinNanos;
   private static long cycleMaxNanos;

   private static volatile int displayEvenPercent = -1;
   private static volatile int displayClumped;
   private static volatile double displayWorstMs;
   private static volatile int displayShadowDefers;

   /**
    * THE SCREEN'S CLOCK -- 2026-09-25. The same four numbers, taken from the
    * instants {@link PresentClock} reads off the GPU, i.e. when each image
    * actually became the one on screen. See that class for the two ways the
    * CPU-side numbers above turned out to be wrong: 90 % for images the GPU
    * showed back to back, and 4 % for a cadence even to the millisecond.
    *
    * <p>AND JUDGED AGAINST ITS OWN CYCLE, not against the smoothed slot. A gap
    * is even if it is within a quarter of (this cycle's length / images in it).
    * The frame rate itself -- a real frame taking 30 % longer than the last --
    * is the game's to fix, not the pacing's; it is still on the breakdown line
    * as the cycle's own min and max, where it can be read as what it is. What
    * this number answers is the question the pacing owns: were the images of
    * each real frame spread evenly across it.
    */
   private static long lastShownNanos;
   private static long cycleShownStartNanos;
   private static final int CYCLE_GAP_CAP = 16;
   private static final long[] cycleGap = new long[CYCLE_GAP_CAP];
   private static final int[] cycleGapSlot = new int[CYCLE_GAP_CAP];
   private static int cycleGapCount;
   private static int shownGaps;
   private static int shownEven;
   private static int shownClumped;
   private static long shownWorstNanos;
   private static final int[] shownSlotGaps = new int[SLOTS];
   private static final int[] shownSlotEven = new int[SLOTS];
   private static final long[] shownSlotSumNanos = new long[SLOTS];
   private static final long[] shownSlotMinNanos = new long[SLOTS];
   private static final long[] shownSlotMaxNanos = new long[SLOTS];
   /** Whether the numbers on the overlay come from the screen's clock. */
   private static volatile boolean displayFromScreen;
   /** The CPU-side "even", kept for the log line next to the screen's. */
   private static int cpuEvenPercent = -1;

   private PresentPacing() {
   }

   /**
    * One image became the one on screen at {@code shownNanos}, as read off the
    * GPU by {@link PresentClock} -- a few frames after it was presented, in the
    * order they were shown.
    */
   public static void onDisplayed(int slotId, long shownNanos) {
      int id = slotId >= 0 && slotId < SLOTS ? slotId : SLOT_CYCLE_END;
      if (lastShownNanos != 0L) {
         long gap = shownNanos - lastShownNanos;
         if (gap >= 0L && gap < MAX_PLAUSIBLE_GAP_NANOS && cycleGapCount < CYCLE_GAP_CAP) {
            cycleGap[cycleGapCount] = gap;
            cycleGapSlot[cycleGapCount] = id;
            cycleGapCount++;
         } else {
            // A hitch, a load screen, a reset: this cycle cannot be judged, and
            // the next one starts from the image after it.
            cycleGapCount = 0;
            cycleShownStartNanos = 0L;
         }
      }

      lastShownNanos = shownNanos;
      if (id == SLOT_CYCLE_END) {
         if (cycleShownStartNanos != 0L && cycleGapCount > 0) {
            judgeShownCycle(shownNanos - cycleShownStartNanos);
         }

         cycleShownStartNanos = shownNanos;
         cycleGapCount = 0;
      }
   }

   /** Every gap of one finished cycle, against that cycle's own even split. */
   private static void judgeShownCycle(long cycleNanos) {
      double own = cycleNanos / (double)cycleGapCount;
      for (int g = 0; g < cycleGapCount; g++) {
         long gap = cycleGap[g];
         int id = cycleGapSlot[g];
         long deviation = (long)Math.abs(gap - own);
         boolean even = deviation <= own * EVEN_TOLERANCE;
         shownGaps++;
         if (even) {
            shownEven++;
            shownSlotEven[id]++;
         }

         if (gap < own * CLUMP_SHARE) {
            shownClumped++;
         }

         if (deviation > shownWorstNanos) {
            shownWorstNanos = deviation;
         }

         if (shownSlotGaps[id] == 0 || gap < shownSlotMinNanos[id]) {
            shownSlotMinNanos[id] = gap;
         }

         if (gap > shownSlotMaxNanos[id]) {
            shownSlotMaxNanos[id] = gap;
         }

         shownSlotGaps[id]++;
         shownSlotSumNanos[id] += gap;
      }
   }

   /**
    * One image has just been handed to the display, from a path that has no
    * cycle of its own to speak of: generation off, bypassed, or a cycle whose
    * synthetic frame never got built. Those present exactly one image per cycle,
    * so it is the one that ends it.
    */
   public static void onPresented() {
      onPresented(SLOT_CYCLE_END);
   }

   /**
    * One image has just been handed to the display. Called from every path that
    * blits, generation on or off, so the interval series has no holes in it.
    *
    * @param slotId where in the cycle this image sits: 0 ends the cycle, 1..3 are
    *               the mid presents in display order. See the header for why the
    *               numbers are kept apart.
    */
   public static void onPresented(int slotId) {
      onPresented(slotId, System.nanoTime());
   }

   /**
    * The same, for a present made at {@code now} on another thread and reported
    * here afterwards -- see AsyncPresenter#drain, which delivers them in order
    * before the render thread's own next one.
    */
   public static void onPresented(int slotId, long now) {
      long slot = FramePacer.slotNanos();
      int id = slotId >= 0 && slotId < SLOTS ? slotId : SLOT_CYCLE_END;
      if (lastPresentNanos != 0L && slot > 0L) {
         long gap = now - lastPresentNanos;
         if (gap > 0L && gap < MAX_PLAUSIBLE_GAP_NANOS) {
            gaps++;
            long deviation = Math.abs(gap - slot);
            boolean even = deviation <= (long)(slot * EVEN_TOLERANCE);
            if (even) {
               evenGaps++;
            }

            if (gap < (long)(slot * CLUMP_SHARE)) {
               clumpedGaps++;
            }

            if (deviation > worstDeviationNanos) {
               worstDeviationNanos = deviation;
            }

            // Attributed to the image that ENDS the gap: that is the one whose
            // placement the pacer got right or wrong.
            if (slotGaps[id] == 0 || gap < slotGapMinNanos[id]) {
               slotGapMinNanos[id] = gap;
            }

            if (gap > slotGapMaxNanos[id]) {
               slotGapMaxNanos[id] = gap;
            }

            slotGaps[id]++;
            slotGapSumNanos[id] += gap;
            if (even) {
               slotEvenGaps[id]++;
            }
         }
      }

      if (id == SLOT_CYCLE_END) {
         if (cycleStartNanos != 0L) {
            long cycle = now - cycleStartNanos;
            if (cycle > 0L && cycle < MAX_PLAUSIBLE_GAP_NANOS) {
               if (cycles == 0 || cycle < cycleMinNanos) {
                  cycleMinNanos = cycle;
               }

               if (cycle > cycleMaxNanos) {
                  cycleMaxNanos = cycle;
               }

               cycles++;
               cycleSumNanos += cycle;
            }
         }

         cycleStartNanos = now;
      }

      if (shadowDeferPending) {
         shadowDeferPending = false;
         shadowDefers++;
      }

      lastPresentNanos = now;
      report(now);
   }

   /**
    * How long the driver held the render thread inside the swap of the image at
    * {@code slotId}. Recorded separately from the aggregate slack because the
    * park calls the present AT the deadline and pays this cost afterwards, so a
    * block worth half a slot moves every image after it -- a fault the sum
    * cannot show.
    */
   public static void noteSwapBlock(int slotId, long blockedNanos) {
      int id = slotId >= 0 && slotId < SLOTS ? slotId : SLOT_CYCLE_END;
      slotBlocks[id]++;
      slotBlockSumNanos[id] += blockedNanos;
   }

   /**
    * Mid images the below-grid park did not place, so they fell through to the
    * flush at the top of the next cycle. Non-zero means the park ran out of
    * budget before the image's instant; near zero clears the budget of blame.
    */
   public static void noteUnplaced(int count) {
      unplacedMids += count;
   }

   /**
    * Nanoseconds {@link FramePacer#awaitLastGapBelowGrid} held the cycle-end
    * present back. Reported because that hold lengthens the cycle if it is not
    * absorbed by the driver's queue, and "how much am I holding" next to "what
    * did the cycle cost" is the only way to tell the two apart -- an uncapped
    * hold once reached a flawless 100 % even at a third fewer real frames.
    */
   public static void noteEndHold(long heldNanos) {
      endHolds++;
      endHoldSumNanos += heldNanos;
   }

   /**
    * An image came due inside the shadow pass and had to wait. Fires at every
    * pass boundary until it is finally shown, so it only ARMS a flag -- the
    * image is counted once, when it actually goes out.
    */
   public static void noteShadowDefer() {
      shadowDeferPending = true;
   }

   /** @see #tickPoints */
   public static void noteTickPoint() {
      tickPoints++;
   }

   public static void reset() {
      lastPresentNanos = 0L;
      windowStartNanos = 0L;
      gaps = 0;
      evenGaps = 0;
      clumpedGaps = 0;
      worstDeviationNanos = 0L;
      shadowDefers = 0;
      shadowDeferPending = false;
      cycleStartNanos = 0L;
      clearBreakdown();
      displayEvenPercent = -1;
      displayClumped = 0;
      displayWorstMs = 0.0;
      displayShadowDefers = 0;
      displayFromScreen = false;
      cpuEvenPercent = -1;
      lastShownNanos = 0L;
      cycleShownStartNanos = 0L;
      cycleGapCount = 0;
      // Whatever the GPU has not reported yet belongs to the series just ended.
      PresentClock.reset();
   }

   /** Share of gaps that matched the intended slot, or -1 before the first window. */
   public static int evenPercent() {
      return displayEvenPercent;
   }

   /** Images per second that arrived on top of the previous one. */
   public static int clumpedPerSecond() {
      return displayClumped;
   }

   /** Largest deviation from the intended gap in the last window, in ms. */
   public static double worstMillis() {
      return displayWorstMs;
   }

   /** Images per second held back by the shaderpack's shadow pass. */
   public static int shadowDefersPerSecond() {
      return displayShadowDefers;
   }

   private static void report(long now) {
      if (windowStartNanos == 0L) {
         windowStartNanos = now;
         return;
      }

      long elapsed = now - windowStartNanos;
      if (elapsed < REPORT_INTERVAL_NANOS) {
         return;
      }

      double seconds = elapsed / 1.0e9;
      if (gaps > 0) {
         cpuEvenPercent = (int)Math.round(100.0 * evenGaps / gaps);
         // The screen's clock when it has spoken this window, the CPU's when it
         // has not: a driver without timestamp queries, or the first second.
         displayFromScreen = shownGaps > 0;
         if (displayFromScreen) {
            displayEvenPercent = (int)Math.round(100.0 * shownEven / shownGaps);
            displayClumped = (int)Math.round(shownClumped / seconds);
            displayWorstMs = shownWorstNanos / 1.0e6;
         } else {
            displayEvenPercent = cpuEvenPercent;
            displayClumped = (int)Math.round(clumpedGaps / seconds);
            displayWorstMs = worstDeviationNanos / 1.0e6;
         }

         displayShadowDefers = (int)Math.round(shadowDefers / seconds);
         // Logged as well as shown: the report that starts these investigations
         // is a sentence, and latest.log is the only place a number survives
         // being retold.
         // The slack rides along on this line rather than on one of its own: it
         // is only ever read next to these four numbers -- "even is low, is
         // there anything to pay for making it high" -- and a second line a
         // second would double the noise in the log for nothing.
         //
         // BEHIND THE OVERLAY SETTING SINCE THE RELEASE PREP. A line a second,
         // times two, is a megabyte an hour in someone else's latest.log, and
         // every one of these numbers is on the overlay already -- the log copy
         // exists so a number can be QUOTED back here, which is a thing only
         // someone who has turned the overlay on is doing. The counters keep
         // running either way, so the overlay is correct the instant it opens.
         if (!ResolutionScalerConfig.get().isPerformanceOverlayEnabled()) {
            windowStartNanos = now;
            gaps = 0;
            evenGaps = 0;
            clumpedGaps = 0;
            worstDeviationNanos = 0L;
            shadowDefers = 0;
            clearBreakdown();
            return;
         }

         ResolutionScaler.LOGGER
            .info(
               "ResolutionScaler: разнос картинок ({}) — ровно {} % | слипшихся {}/с | худшее отклонение {} мс | отложено тенями {}/с | по часам процессора ровно {} % | ожидание видеокарты {} мс ({} % границ) | запас обмена {} мс | сон лимитера {} мс",
               new Object[]{
                  displayFromScreen ? "по экрану" : "по процессору",
                  displayEvenPercent,
                  displayClumped,
                  String.format("%.1f", displayWorstMs),
                  displayShadowDefers,
                  cpuEvenPercent,
                  String.format("%.1f", FrameThrottle.waitedMillis()),
                  Math.round(100.0 * FrameThrottle.behindShare()),
                  String.format("%.1f", FramePacer.slackMillis()),
                  String.format("%.1f", FramePacer.limiterSleepMillis())
               }
            );
         reportBreakdown(seconds);
         // The third line, below the grid only: where the frame's boundaries
         // sit on the GPU's clock. When "even" stays low with a plan in force,
         // its longest empty stretch is the answer to "pacing or structure".
         String map = PassTimeline.describe(seconds);
         if (map != null) {
            ResolutionScaler.LOGGER.info("ResolutionScaler: {}", new Object[]{map});
         }

         String async = AsyncPresenter.describe(seconds);
         if (async != null) {
            ResolutionScaler.LOGGER.info("ResolutionScaler: {}", new Object[]{async});
         }

         // WHAT GENERATION COSTS, on the GPU's clock (2026-09-26): the player's
         // "generation eats a lot of performance" cannot be answered from frame
         // counts, because on the grid the real frame rate is set by the pacing,
         // not by the cost. Next to it the world and the upscale for scale.
         double gen = GpuTimer.millis(GpuTimer.SPAN_FRAMEGEN);
         if (gen > 0.0 && cycles > 0) {
            double cycleMs = cycleSumNanos / 1.0e6 / cycles;
            ResolutionScaler.LOGGER
               .info(
                  "ResolutionScaler: цена на видеокарте — генерация {} мс за цикл ({} % цикла), мир {} мс, апскейл {} мс",
                  new Object[]{
                     String.format("%.2f", gen),
                     Math.round(100.0 * gen / cycleMs),
                     String.format("%.2f", GpuTimer.millis(GpuTimer.SPAN_WORLD)),
                     String.format("%.2f", GpuTimer.millis(GpuTimer.SPAN_UPSCALE))
                  }
               );
         }

         // Out of video memory is what the multi-second freezes of 2026-09-30
         // looked like -- see VramMonitor.
         String vram = VramMonitor.describe();
         if (vram != null) {
            ResolutionScaler.LOGGER.info("ResolutionScaler: {}", new Object[]{vram});
         }
      }

      windowStartNanos = now;
      gaps = 0;
      evenGaps = 0;
      clumpedGaps = 0;
      worstDeviationNanos = 0L;
      shadowDefers = 0;
      clearBreakdown();
   }

   /** Whether {@link #evenPercent()} and its neighbours are on the screen's clock right now. */
   public static boolean isFromScreen() {
      return displayFromScreen;
   }

   /**
    * The per-position line -- the whole of the 2026-09-05 instrument. Printed
    * only while more than one image a cycle is actually being placed, because
    * with generation off it would repeat the line above with extra punctuation.
    */
   private static void reportBreakdown(double seconds) {
      int positions = Math.min(SLOTS, Math.max(1, FramePacer.multiplier()));
      if (positions < 2 || seconds <= 0.0) {
         return;
      }

      StringBuilder line = new StringBuilder();
      for (int id = 0; id < positions; id++) {
         if (id > 0) {
            line.append(" | ");
         }

         line.append(id == SLOT_CYCLE_END ? "[конец] " : "[" + id + "] ");
         if (shownSlotGaps[id] > 0) {
            // On the screen's clock, against each cycle's own split -- see the
            // fields. The CPU's figure for the same position follows in
            // brackets, because the difference between the two is itself the
            // diagnosis: a large one means the GPU is running a queue behind.
            line.append(
               String.format(
                  "%.1f (%.1f–%.1f) ровно %d %% [ЦП %s]",
                  shownSlotSumNanos[id] / 1.0e6 / shownSlotGaps[id],
                  shownSlotMinNanos[id] / 1.0e6,
                  shownSlotMaxNanos[id] / 1.0e6,
                  Math.round(100.0 * shownSlotEven[id] / shownSlotGaps[id]),
                  slotGaps[id] == 0 ? "нет" : String.format("%.1f", slotGapSumNanos[id] / 1.0e6 / slotGaps[id])
               )
            );
         } else if (slotGaps[id] == 0) {
            line.append("нет");
         } else {
            line.append(
               String.format(
                  "%.1f (%.1f–%.1f) ровно %d %%",
                  slotGapSumNanos[id] / 1.0e6 / slotGaps[id],
                  slotGapMinNanos[id] / 1.0e6,
                  slotGapMaxNanos[id] / 1.0e6,
                  Math.round(100.0 * slotEvenGaps[id] / slotGaps[id])
               )
            );
         }

         line.append(
            slotBlocks[id] == 0
               ? " блок нет"
               : String.format(" блок %.1f мс", slotBlockSumNanos[id] / 1.0e6 / slotBlocks[id])
         );
      }

      ResolutionScaler.LOGGER
         .info(
            "ResolutionScaler: настоящих {}/с | места показа — {} || слот {} мс, цикл {} мс, придержка {}, не размещено {}/с, между кадрами {}/с",
            new Object[]{
               String.format("%.1f", cycles / seconds),
               line.toString(),
               String.format("%.1f", FramePacer.slotNanos() / 1.0e6),
               cycles == 0
                  ? "нет"
                  : String.format(
                     "%.1f (%.1f–%.1f)", cycleSumNanos / 1.0e6 / cycles, cycleMinNanos / 1.0e6, cycleMaxNanos / 1.0e6
                  ),
               endHolds == 0 ? "нет" : String.format("%.1f мс x%d/с", endHoldSumNanos / 1.0e6 / endHolds, (int)Math.round(endHolds / seconds)),
               (int)Math.round(unplacedMids / seconds),
               (int)Math.round(tickPoints / seconds)
            }
         );
   }


   private static void clearBreakdown() {
      for (int id = 0; id < SLOTS; id++) {
         slotGaps[id] = 0;
         slotEvenGaps[id] = 0;
         slotGapSumNanos[id] = 0L;
         slotGapMinNanos[id] = 0L;
         slotGapMaxNanos[id] = 0L;
         slotBlocks[id] = 0;
         slotBlockSumNanos[id] = 0L;
         shownSlotGaps[id] = 0;
         shownSlotEven[id] = 0;
         shownSlotSumNanos[id] = 0L;
         shownSlotMinNanos[id] = 0L;
         shownSlotMaxNanos[id] = 0L;
      }

      // The screen's window, but NOT the cycle being assembled: that one spans
      // the window edge and is judged whole when its last image arrives.
      shownGaps = 0;
      shownEven = 0;
      shownClumped = 0;
      shownWorstNanos = 0L;
      unplacedMids = 0;
      tickPoints = 0;
      endHolds = 0;
      endHoldSumNanos = 0L;
      cycles = 0;
      cycleSumNanos = 0L;
      cycleMinNanos = 0L;
      cycleMaxNanos = 0L;
   }
}
