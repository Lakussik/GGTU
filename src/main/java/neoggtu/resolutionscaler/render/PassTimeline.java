package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScaler;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL33;

/**
 * Where on the GPU's own clock each render pass of a frame ends, measured one
 * cycle back -- and, from that, at WHICH pass boundary each mid image has to be
 * sent to reach the screen at its share of the cycle.
 *
 * <p>=====================================================================
 * WHY THE QUEUE LIMIT ALONE READ 0-5 % ON THE SCREEN -- 2026-09-26
 * =====================================================================
 *
 * <p>The first in-game run of {@link FrameThrottle} (1.21.11, Rethinking Voxels
 * + DH, x2 at 43 real fps, 165 Hz) had the images on the screen at 18 ms and
 * 5 ms of a 23 ms cycle, every cycle: "even" 0-4 %. The CPU column said why --
 * the mid image was SENT 3 ms after the cycle-end image and SHOWN 18 ms after
 * it. Whatever the GPU still had queued in front of it took 15 ms.
 *
 * <p>{@link FramePacer#isMidDueOnTimeline} had predicted otherwise, and the
 * prediction was built on a false identity: it took the instant the render
 * thread came out of the throttle's wait at boundary k as the instant the GPU
 * finished pass k. With a lead of three the wait releases on the marker THREE
 * boundaries back; and the boundaries a shaderpack frame reaches blaze3d with
 * are nothing like evenly spread over its GPU time. Sodium's terrain, Distant
 * Horizons and the whole Iris shadow and composite chains are drawn outside
 * blaze3d's render passes, so the frame is a few blaze3d boundaries separated
 * by long stretches of GPU work the hook never sees. CPU instants cannot say
 * where those stretches are. The offline harness missed it for the same
 * reason: its passes were submitted evenly on the CPU.
 *
 * <p>=====================================================================
 * THE MEASUREMENT, AND WHY IT NEEDS NO MODEL
 * =====================================================================
 *
 * <p>A {@code glQueryCounter(GL_TIMESTAMP)} goes in behind every pass boundary
 * and one behind each cycle-end image. The GPU writes its clock into each when
 * it gets there, so a finished cycle reads back as the exact position of every
 * boundary as a SHARE of the cycle on the screen's clock: an image sent at
 * boundary j appears when the GPU reaches boundary j, and nothing about queue
 * depth, throttle lead or CPU timing enters into it. The command stream is
 * executed in order -- which is exactly what made the CPU clock useless -- and
 * it is also what makes the pass ORDINAL a stable key: the pass that ended at
 * 47 % of the last cycle ends near 47 % of this one.
 *
 * <p>Shares rather than milliseconds, so a cycle that is uniformly slower than
 * the one measured lands the image at the same share of itself. What cannot be
 * predicted this way is a cycle that is slower in one part only -- a chunk
 * rebuild -- and no pacing can predict that.
 *
 * <p>So at the start of every cycle each mid image i gets the boundary of the
 * newest measured cycle nearest {@code i / M}, among those an image may be
 * shown at (not inside the shaderpack's shadow pass, see
 * {@link FramePresenter#onRenderPassFinished}), and goes out when this cycle
 * reaches that ordinal.
 *
 * <p>THE LIMIT THIS DOES NOT REMOVE is the structure itself: an image can only
 * go out between two passes, and if the frame has no boundary within a quarter
 * of a slot of the target the best placement is still uneven. That is why the
 * log carries the map -- the longest stretch of the cycle without a boundary
 * says in one number whether the pacing or the frame's pass structure is the
 * limit, and which part of the frame to hook next if it is the latter.
 *
 * <p>Below the grid only, like the throttle. On the grid the pacer parks the
 * render thread through the images' instants and presents between frames.
 */
public final class PassTimeline {
   /** {@link #onPassBoundary}: no plan this cycle, the CPU-clock rules apply. */
   public static final int NO_PLAN = -1;
   /** {@link #onPassBoundary}: planned, and the next image is not due here. */
   public static final int WAIT = 0;
   /** {@link #onPassBoundary}: planned, and the next image goes out here. */
   public static final int PRESENT = 1;

   /** Cycles in flight at once: the one being recorded, and up to three the GPU has not finished reporting. */
   private static final int RECORDS = 4;
   /**
    * Boundaries timed per cycle. A 1.21.11 shaderpack frame has a few dozen to
    * a couple of hundred blaze3d passes; MinecraftForge 1.20.1 reports every
    * BufferUploader draw, thousands. Past this many the boundaries are timed at
    * a fixed ordinal stride, so the SAME ordinals are timed every cycle and the
    * plan can always be matched.
    */
   private static final int MAX_STAMPS = 128;
   /** One query per boundary plus the cycle-end image that opens the record. */
   private static final int PER_RECORD = MAX_STAMPS + 1;
   private static final long MAX_CYCLE_NANOS = 250_000_000L;
   /** A plan from a cycle further back than this describes a different scene. */
   private static final int STALE_RECORDS = 8;
   /** The pacing meter's own tolerance, so "reachable" here means "even" there. See PresentPacing. */
   private static final double EVEN_TOLERANCE = 0.25;

   /** The GL side of it. Swapped only by the offline harness. */
   static PresentClock.Stamps stamps = new GlStamps(RECORDS * PER_RECORD);

   private static final long[] seqOf = new long[RECORDS];
   private static final int[] stampCount = new int[RECORDS];
   private static final int[] passCount = new int[RECORDS];
   private static final int[] frameCount = new int[RECORDS];
   /** Closed and not yet read back. */
   private static final boolean[] pending = new boolean[RECORDS];
   private static final int[][] ordinalOf = new int[RECORDS][MAX_STAMPS];
   private static final boolean[][] showableAt = new boolean[RECORDS][MAX_STAMPS];
   /** Records opened so far; the open one is {@code started - 1}. */
   private static long started;
   private static int current;
   private static boolean open;
   private static int stride = 1;

   /** THE REFERENCE: the newest cycle read back in full, each boundary as a share of it. */
   private static final int[] refOrdinal = new int[MAX_STAMPS];
   private static final double[] refShare = new double[MAX_STAMPS];
   private static final boolean[] refShowable = new boolean[MAX_STAMPS];
   private static int refCount;
   private static int refPasses;
   private static long refSeq = -1L;
   private static double refCycleMs;

   /** THE PLAN for the cycle being recorded: image i goes out at ordinal planOrdinal[i]. */
   private static final int[] planOrdinal = new int[FramePacer.MAX_MULTIPLIER];
   private static final double[] planShare = new double[FramePacer.MAX_MULTIPLIER];
   private static int planCount;
   private static boolean planned;
   /** Scratch for {@link #plan}: the showable boundaries, and the programme's tables. */
   private static final double[] candShare = new double[MAX_STAMPS];
   private static final int[] candOrdinal = new int[MAX_STAMPS];
   private static final double[][] best = new double[FramePacer.MAX_MULTIPLIER][MAX_STAMPS];
   private static final int[][] from = new int[FramePacer.MAX_MULTIPLIER][MAX_STAMPS];
   /** The map's resolution in the log: one character per this share of the cycle. */
   private static final int MAP_BINS = 20;

   /** Images sent by the plan and without one, since the last report. */
   private static int presentedPlanned;
   private static int presentedUnplanned;
   private static boolean failed;

   private PassTimeline() {
   }

   /**
    * The cycle-end image has just been blitted: time it, close the cycle being
    * recorded, and plan the one that starts here. Called between the blit and
    * the swap, like {@link PresentClock#stamp}.
    */
   public static void onCycleEnd() {
      if (failed) {
         return;
      }

      if (!FramePacer.wantsTimeline()) {
         if (open || refSeq >= 0L) {
            // Leaving the regime -- the grid took over, or generation stopped.
            // Whatever was measured belongs to a pacing that is no longer
            // running, and coming back must measure again.
            forget();
         }

         return;
      }

      try {
         collect();
         if (open) {
            pending[current] = true;
         }

         int r = (int)(started % RECORDS);
         // This slot's previous occupant, if the GPU never reported it, is
         // given up: its queries are about to be reissued.
         pending[r] = false;
         stamps.issue(r * PER_RECORD);
         seqOf[r] = started;
         stampCount[r] = 0;
         passCount[r] = 0;
         frameCount[r] = 0;
         started++;
         current = r;
         open = true;
         // Fixed for the whole cycle, and only ever derived from a measured
         // pass count: see MAX_STAMPS.
         stride = refPasses > MAX_STAMPS ? (refPasses + MAX_STAMPS - 1) / MAX_STAMPS : 1;
         plan();
      } catch (Throwable t) {
         fail(t);
      }
   }

   /** One frame measured by the pacer; a record that saw more than one is not one cycle. */
   public static void onFrame() {
      if (open) {
         frameCount[current]++;
      }
   }

   /** Whether boundaries are being timed right now -- cheap, for the caller's own gating. */
   public static boolean isRecording() {
      return open && !failed;
   }

   /** Whether this cycle's images are placed by a plan -- every other mid path stands aside. */
   public static boolean isPlanning() {
      return open && planned && !failed;
   }

   /**
    * One render pass has just been submitted. Time it if its ordinal is due a
    * stamp, and say whether the next image goes out here.
    *
    * @param showable whether an image may be shown at this boundary at all --
    *                 false inside the shaderpack's shadow pass
    */
   public static int onPassBoundary(boolean showable) {
      if (!open || failed) {
         return NO_PLAN;
      }

      int r = current;
      int p = passCount[r]++;
      if (p % stride == 0 && stampCount[r] < MAX_STAMPS) {
         try {
            stamps.issue(r * PER_RECORD + 1 + stampCount[r]);
         } catch (Throwable t) {
            fail(t);
            return NO_PLAN;
         }

         ordinalOf[r][stampCount[r]] = p;
         showableAt[r][stampCount[r]] = showable;
         stampCount[r]++;
      }

      return decide(p);
   }

   /** The same question again, at the boundary just reported -- after an image went out there. */
   public static int decideAgain() {
      return open && !failed ? decide(passCount[current] - 1) : NO_PLAN;
   }

   private static int decide(int ordinal) {
      if (!planned) {
         return NO_PLAN;
      }

      if (!FramePacer.isMidPending()) {
         return WAIT;
      }

      int k = FramePacer.midIndex();
      return k < planCount && ordinal >= planOrdinal[k] ? PRESENT : WAIT;
   }

   /** Counted by the presenter, for the log's "by plan / without" figures. */
   public static void notePresented(boolean byPlan) {
      if (byPlan) {
         presentedPlanned++;
      } else {
         presentedUnplanned++;
      }
   }

   /**
    * Read back every closed cycle the GPU has finished, oldest first. Never
    * waits: a cycle is only read once the image that closes it -- the next
    * record's opening stamp, later in the stream than all of its boundaries --
    * has been reported.
    */
   private static void collect() {
      for (long s = Math.max(0L, started - RECORDS); s < started - 1L; s++) {
         int r = (int)(s % RECORDS);
         if (!pending[r] || seqOf[r] != s) {
            continue;
         }

         int next = (int)((s + 1L) % RECORDS);
         int last = r * PER_RECORD + stampCount[r];
         if (!stamps.ready(next * PER_RECORD) || !stamps.ready(last)) {
            // In order: nothing newer can be complete either.
            return;
         }

         pending[r] = false;
         if (frameCount[r] != 1 || stampCount[r] == 0) {
            // A cycle that was two frames (no synthetic image on one of them)
            // or had no boundary at all teaches the next one nothing.
            continue;
         }

         long opened = stamps.read(r * PER_RECORD);
         long cycle = stamps.read(next * PER_RECORD) - opened;
         if (cycle <= 0L || cycle > MAX_CYCLE_NANOS) {
            continue;
         }

         int n = stampCount[r];
         for (int j = 0; j < n; j++) {
            double share = (stamps.read(r * PER_RECORD + 1 + j) - opened) / (double)cycle;
            refShare[j] = Math.max(0.0, Math.min(1.0, share));
            refOrdinal[j] = ordinalOf[r][j];
            refShowable[j] = showableAt[r][j];
         }

         refCount = n;
         refPasses = passCount[r];
         refSeq = s;
         refCycleMs = cycle / 1.0e6;
      }
   }

   /**
    * The M-1 showable boundaries whose GAPS -- end image to first, first to
    * second, ..., last to the next end image -- come closest to M equal ones,
    * by least squares over all of them at once.
    *
    * <p>NOT "each image to its nearest boundary". That was the first version,
    * and the harness took it apart at x3: with boundaries clustered at 47-54 %
    * and the next at 83 %, both images went to the cluster (47 % and 54 %) --
    * each individually nearest, together gaps of 47/7/46 and not one of them
    * even. The meter and the eye judge gaps; so does this. 47 % and 83 % give
    * 47/36/17.
    *
    * <p>An exact small dynamic programme: best[k][j] is the least cost of
    * placing images 1..k with image k at boundary j. At most 3 x 128 x 128
    * steps, once a cycle.
    */
   private static void plan() {
      planned = false;
      planCount = 0;
      if (refSeq < 0L || started - 1L - refSeq > STALE_RECORDS) {
         return;
      }

      int m = FramePacer.multiplier();
      int images = Math.min(m - 1, planOrdinal.length);
      int n = 0;
      for (int j = 0; j < refCount; j++) {
         if (refShowable[j]) {
            candShare[n] = refShare[j];
            candOrdinal[n] = refOrdinal[j];
            n++;
         }
      }

      if (images <= 0) {
         return;
      }

      if (n < images) {
         // Too few places to show at: the ones there are, in order, and the
         // rest with the flush at the top of the next cycle, as always.
         for (int i = 0; i < images; i++) {
            planOrdinal[i] = i < n ? candOrdinal[i] : Integer.MAX_VALUE;
            planShare[i] = i < n ? candShare[i] : 1.0;
         }

         planCount = images;
         planned = true;
         return;
      }

      double slot = 1.0 / m;
      for (int j = 0; j < n; j++) {
         double d = candShare[j] - slot;
         best[0][j] = d * d;
         from[0][j] = -1;
      }

      for (int k = 1; k < images; k++) {
         for (int j = 0; j < n; j++) {
            best[k][j] = Double.MAX_VALUE;
            from[k][j] = -1;
            for (int i = k - 1; i < j; i++) {
               if (best[k - 1][i] == Double.MAX_VALUE) {
                  continue;
               }

               double d = candShare[j] - candShare[i] - slot;
               double c = best[k - 1][i] + d * d;
               if (c < best[k][j]) {
                  best[k][j] = c;
                  from[k][j] = i;
               }
            }
         }
      }

      int last = -1;
      double lastCost = Double.MAX_VALUE;
      for (int j = images - 1; j < n; j++) {
         if (best[images - 1][j] == Double.MAX_VALUE) {
            continue;
         }

         double d = 1.0 - candShare[j] - slot;
         double c = best[images - 1][j] + d * d;
         if (c < lastCost) {
            lastCost = c;
            last = j;
         }
      }

      if (last < 0) {
         return;
      }

      for (int k = images - 1, j = last; k >= 0; j = from[k][j], k--) {
         planOrdinal[k] = candOrdinal[j];
         planShare[k] = candShare[j];
      }

      planCount = images;
      planned = true;
   }

   /**
    * The map, for the log: how many boundaries, where the images are planned
    * against where they should be, and the longest stretch of the cycle with
    * nowhere to show an image. Null when there is nothing measured to say.
    */
   public static String describe(double seconds) {
      // Failure is said once, by fail(); a line a second repeating it is noise.
      if (failed || refSeq < 0L) {
         return null;
      }

      int shadow = 0;
      double prev = 0.0;
      double holeFrom = 0.0;
      double holeTo = 0.0;
      // THE MAP ITSELF: one character per twentieth of the cycle -- '#' has a
      // boundary an image may go out at, 's' only shadow-pass ones, '.' none.
      // Read left to right it is the frame on the GPU, and where the dots are
      // is where the next hook has to go.
      char[] bins = new char[MAP_BINS];
      java.util.Arrays.fill(bins, '.');
      for (int j = 0; j < refCount; j++) {
         int b = Math.min(MAP_BINS - 1, (int)(refShare[j] * MAP_BINS));
         if (!refShowable[j]) {
            shadow++;
            if (bins[b] == '.') {
               bins[b] = 's';
            }

            continue;
         }

         bins[b] = '#';
         if (refShare[j] - prev > holeTo - holeFrom) {
            holeFrom = prev;
            holeTo = refShare[j];
         }

         prev = refShare[j];
      }

      if (1.0 - prev > holeTo - holeFrom) {
         holeFrom = prev;
         holeTo = 1.0;
      }

      // The plan as the meter will judge it: every gap of the cycle, end image
      // to end image, and how many fall inside the meter's tolerance.
      int m = FramePacer.multiplier();
      StringBuilder gaps = new StringBuilder();
      int even = 0;
      double at = 0.0;
      for (int i = 0; i <= planCount; i++) {
         double next = i < planCount ? planShare[i] : 1.0;
         double gap = next - at;
         if (Math.abs(gap * m - 1.0) <= EVEN_TOLERANCE) {
            even++;
         }

         gaps.append(i == 0 ? "" : "/").append(Math.round(gap * 100.0));
         at = next;
      }

      String line = String.format(
         "карта кадра на видеокарте (цикл %.1f мс) — [%s] проходов %d, замеров %d%s, в тенях %d | план: промежутки %s %% цикла, ровных %d из %d | самый длинный участок без мест показа: %d–%d %% | по плану %d/с, без плана %d/с",
         refCycleMs,
         new String(bins),
         refPasses,
         refCount,
         stride > 1 ? " (каждый " + stride + "-й)" : "",
         shadow,
         planCount == 0 ? "нет" : gaps.toString(),
         planCount == 0 ? 0 : even,
         planCount + 1,
         Math.round(holeFrom * 100.0),
         Math.round(holeTo * 100.0),
         Math.round(presentedPlanned / seconds),
         Math.round(presentedUnplanned / seconds)
      );
      presentedPlanned = 0;
      presentedUnplanned = 0;
      return line;
   }

   /** Drop everything measured; the next cycle in the regime starts from nothing. */
   public static void reset() {
      forget();
      presentedPlanned = 0;
      presentedUnplanned = 0;
   }

   private static void forget() {
      open = false;
      planned = false;
      planCount = 0;
      refSeq = -1L;
      refCount = 0;
      refPasses = 0;
      stride = 1;
      for (int r = 0; r < RECORDS; r++) {
         pending[r] = false;
      }
   }

   private static void fail(Throwable t) {
      failed = true;
      forget();
      ResolutionScaler.LOGGER.warn("ResolutionScaler: карта кадра на видеокарте отключена до конца сессии — места показа выбираются по часам процессора", t);
   }

   /** Timestamp queries, core since OpenGL 3.3 -- the same as {@link PresentClock}'s, with a ring of its own. */
   private static final class GlStamps implements PresentClock.Stamps {
      private final int size;
      private int[] ids;

      GlStamps(int size) {
         this.size = size;
      }

      @Override
      public void issue(int i) {
         if (this.ids == null) {
            if (GL15.glGetQueryi(GL33.GL_TIMESTAMP, GL15.GL_QUERY_COUNTER_BITS) <= 0) {
               throw new IllegalStateException("GL_TIMESTAMP: 0 бит счётчика");
            }

            this.ids = new int[this.size];
            GL15.glGenQueries(this.ids);
         }

         GL33.glQueryCounter(this.ids[i], GL33.GL_TIMESTAMP);
      }

      @Override
      public boolean ready(int i) {
         return this.ids != null && GL15.glGetQueryObjecti(this.ids[i], GL15.GL_QUERY_RESULT_AVAILABLE) != 0;
      }

      @Override
      public long read(int i) {
         return GL33.glGetQueryObjecti64(this.ids[i], GL15.GL_QUERY_RESULT);
      }

      @Override
      public long gpuNow() {
         return GL32.glGetInteger64(GL33.GL_TIMESTAMP);
      }
   }
}
