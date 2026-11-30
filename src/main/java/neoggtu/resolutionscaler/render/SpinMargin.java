package neoggtu.resolutionscaler.render;

/**
 * How early a precise wait has to stop sleeping and start spinning, LEARNED from
 * how late this machine's sleeps actually wake -- instead of a constant.
 *
 * <p>=====================================================================
 * WHY, 2026-09-27
 * =====================================================================
 *
 * <p>Both precise waits in the mod -- {@link FramePacer}'s on the render thread
 * and {@link AsyncPresenter}'s on its own -- park until a margin before the
 * instant and spin the rest. The margins were constants (1.5 ms and 0.6 ms),
 * sized for the worst Windows timer. Spinning is not free: at x3 the render
 * thread waits several times a cycle, and every wait burned the full 1.5 ms of
 * a core that the chunk builders on a 4-core CPU wanted. The 2026-09-04 audit
 * flagged it; it stayed open.
 *
 * <p>The margin only has to cover how late a park WAKES. That is a property of
 * the machine (timer resolution, JDK, load), so it is measured: every park
 * reports its oversleep, the margin follows a high percentile of the recent
 * ones (see WINDOW), and it never exceeds the old constant. So a machine with a coarse
 * timer keeps exactly the old behaviour, and one with a fine timer stops
 * spinning for time it was never going to lose.
 *
 * <p>Not thread-safe: one instance per waiting thread.
 */
final class SpinMargin {
   /**
    * THE MARGIN IS A HIGH PERCENTILE OF RECENT OVERSLEEPS, NOT THEIR PEAK --
    * 2026-09-30. It used to follow a slowly decaying peak, and one rare late
    * wake held it at the 1.5 ms ceiling for seconds: in game the render thread
    * spun 88-175 ms a second on Solas with parks that mostly woke 0.2-0.5 ms
    * late. tools/Park.java, the high-resolution timer, 1500 waits: peak 0.51 ms
    * of spin per wait, p99 0.40, p95 0.34, with 0-6 late wakes adding up to
    * about a millisecond in total. p98 of the last {@link #WINDOW} parks.
    */
   private static final int WINDOW = 256;
   private static final double PERCENTILE = 0.98;
   /** Samples before the percentile is trusted; the ceiling holds until then. */
   private static final int MIN_SAMPLES = 32;
   /** Slack over the percentile. */
   private static final long SLACK_NANOS = 100_000L;

   private final long floorNanos;
   private final long capNanos;
   private final long[] oversleeps = new long[WINDOW];
   private final long[] sorted = new long[WINDOW];
   private long recorded;
   private long marginNanos;

   private long spunNanos;
   private long lateWakes;
   private long samples;

   /**
    * @param floorNanos the least margin ever used, whatever the measurements say
    * @param capNanos   the most, and the starting value: the old constant, so the
    *                   first frames behave exactly as before
    */
   SpinMargin(long floorNanos, long capNanos) {
      this.floorNanos = floorNanos;
      this.capNanos = capNanos;
      this.marginNanos = capNanos;
   }

   long margin() {
      return this.marginNanos;
   }

   /**
    * One park's outcome.
    *
    * @param wakeAt   when the park was asked to end
    * @param wokeAt   when it did
    * @param deadline the instant the whole wait is for: waking past it means the
    *                 margin was too small, which is counted
    */
   void recordPark(long wakeAt, long wokeAt, long deadline) {
      long oversleep = Math.max(0L, wokeAt - wakeAt);
      this.oversleeps[(int)(this.recorded % WINDOW)] = oversleep;
      this.recorded++;
      // Re-derived every 16 parks: a sort of 256 longs, a few microseconds.
      if (this.recorded >= MIN_SAMPLES && (this.recorded & 15L) == 0L) {
         int filled = (int)Math.min(this.recorded, WINDOW);
         System.arraycopy(this.oversleeps, 0, this.sorted, 0, filled);
         java.util.Arrays.sort(this.sorted, 0, filled);
         long wanted = this.sorted[Math.min(filled - 1, (int)(filled * PERCENTILE))] + SLACK_NANOS;
         this.marginNanos = Math.max(this.floorNanos, Math.min(this.capNanos, wanted));
      }
      this.samples++;
      if (wokeAt > deadline) {
         this.lateWakes++;
      }
   }

   void recordSpin(long nanos) {
      this.spunNanos += nanos;
   }

   /** Spin time since the last call, then zeroed -- for a per-interval log line. */
   long takeSpunNanos() {
      long spun = this.spunNanos;
      this.spunNanos = 0L;
      return spun;
   }

   /** Parks that woke past their deadline since the last call, then zeroed. */
   long takeLateWakes() {
      long late = this.lateWakes;
      this.lateWakes = 0L;
      return late;
   }

   long takeSamples() {
      long n = this.samples;
      this.samples = 0L;
      return n;
   }
}
