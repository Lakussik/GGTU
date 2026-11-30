package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScaler;
import neoggtu.resolutionscaler.ResolutionScalerConfig;
import org.lwjgl.opengl.GL33;

/**
 * GPU-side stopwatch for the two spans that decide whether this mod can help at
 * all: the world render it shrinks, and the upscale chain it adds.
 *
 * <p>WHY THIS EXISTS. "Upscaling gives almost no frame rate" and "with BSL no
 * preset changed anything" are not answerable from the frame counter, because it
 * measures the whole frame and the mod only touches part of it. If the world
 * render is 2 ms of a 10 ms frame, shrinking it to 1 ms is a 10% gain no matter
 * how good the upscaler is, and the remaining 8 ms -- shadow maps, which are
 * rendered at their own fixed resolution, chunk building, entity work, driver
 * time -- do not care about the render scale at all. That is a diagnosis, not a
 * tuning problem, and it needs numbers.
 *
 * <p>The timings are read back three frames late from a ring of query objects,
 * never in the same frame they were issued: asking for a result immediately is a
 * pipeline stall, which would make the profiler itself the slowest thing in the
 * frame.
 *
 * <p>Only one GL_TIME_ELAPSED query may be active at a time, so the spans must
 * not overlap. They do not: the world span ends before the upscale span begins.
 */
public final class GpuTimer {
   public static final int SPAN_WORLD = 0;
   public static final int SPAN_UPSCALE = 1;
   /**
    * =====================================================================
    * THE BREAKDOWN, AND WHY IT ALTERNATES FRAMES
    * =====================================================================
    *
    * <p>The upscale chain went from 0.18 ms to 0.27 ms over a week of passes
    * being added, and the only honest way to say where it went is to time each
    * pass rather than reason about which one looks heavy. Every span below is
    * one {@code RenderPass}.
    *
    * <p>The constraint that shapes this: ONLY ONE {@code GL_TIME_ELAPSED} query
    * may be active at a time, so a part cannot be measured inside the whole --
    * {@link #begin} would simply drop it, which is a silent zero, the worst
    * possible failure for an instrument. Dropping the whole and summing the
    * parts instead would lose the number the last week of measurements is
    * written in, and would quietly hide anything that happens BETWEEN passes.
    *
    * <p>So the frames alternate: on one frame the outer upscale span is timed,
    * on the next the parts are. Both sides are smoothed with the same EMA and
    * converge to the same thing they would have measured every frame, at half
    * the update rate. It also makes "everything else" computable as whole minus
    * the sum of parts -- clears, target swaps, driver work -- which is exactly
    * the term a summed-only breakdown would have silently dropped.
    */
   public static final int SPAN_DENOISE = 2;
   public static final int SPAN_GEOM = 3;
   public static final int SPAN_ENTITY_VEL = 4;
   public static final int SPAN_ACCUM = 5;
   public static final int SPAN_FXAA = 6;
   public static final int SPAN_SHARPEN = 7;
   /** The classic path's single pass, so both paths can be compared in one place. */
   public static final int SPAN_SPATIAL = 8;
   /**
    * Frame generation's own chain at the end of the frame -- the masks, every
    * phase's rejection and composite, and the copy of the real frame. Timed every
    * frame like the world, and outside the breakdown group: it overlaps neither
    * the world nor the upscale, and it is not part of the upscale's whole.
    */
   public static final int SPAN_FRAMEGEN = 9;
   /** First span belonging to the breakdown group. */
   private static final int FIRST_PART = SPAN_DENOISE;
   /** Last one; SPAN_FRAMEGEN after it is not a part of anything. */
   private static final int LAST_PART = SPAN_SPATIAL;
   private static final int SPANS = 10;
   private static final int RING = 4;
   private static final int GL_TIME_ELAPSED = 35007;
   private static final double EMA_ALPHA = 0.1;
   private static final int[][] queries = new int[SPANS][RING];
   private static final boolean[][] issued = new boolean[SPANS][RING];
   private static final double[] emaMs = new double[SPANS];
   /**
    * Frames since each span was last measured, so a pass that STOPS running
    * stops being reported.
    *
    * <p>The breakdown line's own documentation promises that "a pass that is
    * switched off costs 0.00", and that was only true of a pass which had never
    * run at all. Once a span had been measured, its EMA was never touched again
    * -- nothing writes to it except a collected result -- so switching temporal
    * FXAA or the denoiser off left its last millisecond frozen on screen, and
    * the reader had no way to tell that from a pass still costing exactly that
    * much every frame. Same defect as the accumulator's peak hold, same day.
    *
    * <p>Eight frames, because the parts group is issued on alternate frames and
    * read four frames after that: anything under six would blank a pass that is
    * running perfectly normally.
    */
   private static final int STALE_FRAMES = 8;
   private static final int[] lastIssuedFrame = new int[SPANS];
   private static int frames;
   private static int slot;
   private static int active = -1;
   private static boolean created;
   private static boolean broken;
   /**
    * Latched once per frame in {@link #beginFrame}, not read per span: a config
    * flip between begin and end would otherwise leave a query open forever and
    * block every later one, since only one GL_TIME_ELAPSED query may be active.
    */
   private static boolean enabled;
   /** True on frames that time the parts, false on frames that time the whole. */
   private static boolean partsFrame;

   private GpuTimer() {
   }

   /**
    * Whole-chain time minus the sum of the parts: clears, target swaps, barriers
    * and driver work between the passes. Never negative -- the two sides are
    * measured on different frames, so a scene changing between them can make the
    * difference come out slightly the wrong way, and a negative "other" would
    * read as a bug in the instrument rather than as the noise it is.
    */
   public static double otherMillis() {
      double parts = 0.0;

      for (int span = FIRST_PART; span <= LAST_PART; span++) {
         parts += emaMs[span];
      }

      return Math.max(0.0, emaMs[SPAN_UPSCALE] - parts);
   }

   /**
    * Call once per frame, before any {@link #begin}.
    *
    * <p>THE WHOLE PROFILER IS GATED ON THE OVERLAY BEING VISIBLE -- 2026-08-21.
    * It used to run every frame whether anyone was reading it or not: two
    * begin/end query pairs written into the command stream, plus a
    * glGetQueryObject probe per span in {@link #collect}. None of that is
    * expensive, and none of it was buying anything either, since the numbers
    * went nowhere unless the overlay was on -- and the overlay is off by
    * default. The queries are still created lazily, so switching it on picks up
    * from the next frame.
    */
   public static void beginFrame() {
      enabled = ResolutionScalerConfig.get().isPerformanceOverlayEnabled();
      partsFrame = !partsFrame;
      if (enabled && !broken) {
         ensureCreated();
         if (!broken) {
            // A QUERY LEFT OPEN ACROSS A FRAME BOUNDARY IS FATAL AND SILENT.
            // Only one GL_TIME_ELAPSED may be active, so a begin whose end never
            // ran -- an exception inside a pass, a code path that returns
            // between the two -- blocks EVERY later begin for the rest of the
            // session, and the whole overlay simply stops moving. Nothing here
            // is known to leak today; this is the recovery that turns a future
            // one from "the profiler died" into one lost frame.
            if (active >= 0) {
               try {
                  GL33.glEndQuery(GL_TIME_ELAPSED);
               } catch (RuntimeException e) {
                  fail(e);
               }

               active = -1;
            }

            frames++;
            slot = (slot + 1) % RING;
            collect(slot);
            expireStale();
         }
      }
   }

   /**
    * Zero any span that has stopped being measured. See {@link #STALE_FRAMES} --
    * without this a switched-off pass keeps reporting the last millisecond it
    * ever cost.
    */
   private static void expireStale() {
      for (int span = 0; span < SPANS; span++) {
         if (emaMs[span] != 0.0 && frames - lastIssuedFrame[span] > STALE_FRAMES) {
            emaMs[span] = 0.0;
         }
      }
   }

   public static void begin(int span) {
      // Which half of the alternation this span belongs to. Decided here rather
      // than at the call sites so instrumenting a new pass stays a one-liner and
      // cannot get the rule wrong. The world span is in neither group: it does
      // not overlap anything, so it is timed every frame.
      if (span != SPAN_WORLD && span != SPAN_FRAMEGEN && partsFrame != (span >= FIRST_PART)) {
         return;
      }

      if (enabled && !broken && created && active < 0) {
         try {
            GL33.glBeginQuery(GL_TIME_ELAPSED, queries[span][slot]);
            active = span;
         } catch (RuntimeException e) {
            fail(e);
         }
      }
   }

   public static void end(int span) {
      if (!broken && created && active == span) {
         try {
            GL33.glEndQuery(GL_TIME_ELAPSED);
            issued[span][slot] = true;
            // Marked where the query is ISSUED, not where it is collected: a
            // pass that ran is alive whether or not its result has come back
            // yet, and gating on the collection would blank a live pass for the
            // four frames its first result is in flight.
            lastIssuedFrame[span] = frames;
            active = -1;
         } catch (RuntimeException e) {
            fail(e);
         }
      }
   }

   /** Smoothed GPU milliseconds for a span, or 0 before the first result. */
   public static double millis(int span) {
      return emaMs[span];
   }

   public static boolean isAvailable() {
      return enabled && created && !broken;
   }

   /**
    * Reads whatever the ring slot about to be reused was holding. By the time it
    * comes round again the GPU is three frames past it, so the result is there
    * and the read does not block.
    */
   private static void collect(int readSlot) {
      for (int span = 0; span < SPANS; span++) {
         if (issued[span][readSlot]) {
            issued[span][readSlot] = false;

            try {
               if (GL33.glGetQueryObjecti(queries[span][readSlot], 34919) != 0) {
                  long nanos = GL33.glGetQueryObjecti64(queries[span][readSlot], 34918);
                  double ms = nanos / 1.0e6;
                  emaMs[span] = emaMs[span] == 0.0 ? ms : emaMs[span] + EMA_ALPHA * (ms - emaMs[span]);
               }
            } catch (RuntimeException e) {
               fail(e);
               return;
            }
         }
      }
   }

   private static void ensureCreated() {
      if (!created) {
         try {
            for (int span = 0; span < SPANS; span++) {
               for (int i = 0; i < RING; i++) {
                  queries[span][i] = GL33.glGenQueries();
               }
            }

            created = true;
         } catch (RuntimeException e) {
            fail(e);
         }
      }
   }

   private static void fail(RuntimeException e) {
      broken = true;
      active = -1;
      ResolutionScaler.LOGGER.info("ResolutionScaler: замер времени GPU недоступен ({})", e.toString());
   }
}
