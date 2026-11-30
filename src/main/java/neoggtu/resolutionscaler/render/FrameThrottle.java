package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScaler;
import org.lwjgl.opengl.GL32;

/**
 * Keeps the render thread at most {@link #lead} RENDER PASSES ahead of the GPU
 * while frame generation paces below the refresh grid -- the same thing NVIDIA
 * Reflex and AMD Anti-Lag do, and for a reason that goes beyond latency here.
 *
 * <p>=====================================================================
 * WHY THE PACING WAS RIGHT ON THE CPU AND WRONG ON THE SCREEN -- 2026-09-25
 * =====================================================================
 *
 * <p>Every instant this mod schedules is a CPU instant: a present goes out when
 * {@code System.nanoTime()} reaches its deadline, and {@link PresentPacing}
 * judges the result at the moment the swap RETURNS on the CPU. But the GPU does
 * not execute a present when the CPU issues it. OpenGL has one command queue per
 * context, and everything in it runs in the order it was submitted: a blit and
 * its flip go on the screen when the GPU REACHES them, after all the work queued
 * in front of them.
 *
 * <p>When the GPU is the bottleneck -- a shaderpack at 20 real frames a second on
 * any card -- the render thread submits a frame's commands in a few milliseconds
 * and is then a whole frame ahead of the GPU, held back only by the driver's
 * limit on queued swaps. So the mid present that the pacer sends "half a cycle
 * after the last image" is queued BEHIND the frame the GPU is still drawing and
 * in FRONT of the next one, and the GPU executes it right after the end-of-cycle
 * image, a fraction of a millisecond later. The display receives both images back
 * to back and shows the synthetic one for almost no time at all -- while the CPU
 * meter, timing swaps that return on the CPU's clock, reports the cadence as
 * even.
 *
 * <p>The players' own logs carry the signature: below the grid the end-of-cycle
 * swap blocks for 10-14 ms every cycle (1.21.11, BSL + DH, 20 real fps), which
 * is exactly the render thread waiting for a GPU that is a frame behind it.
 *
 * <p>=====================================================================
 * THE MECHANISM
 * =====================================================================
 *
 * <p>At every render pass boundary a sync object is dropped into the command
 * stream, and the thread waits until the one from {@link #lead} boundaries back
 * has been reached. Then the markers themselves are asked how many of the
 * passes since are still unfinished -- that is how long an image sent now would
 * wait behind them -- and {@link FramePacer#isMidDueOnTimeline} places the image
 * on the screen's clock with it.
 *
 * <p>SINCE 2026-09-26 THE PLACEMENT IS NOT THIS CLASS'S. In game the timeline
 * built on this wait put the x2 mid at 18 ms of a 23 ms cycle: a released wait
 * is not the end of a pass on the GPU, and a shaderpack frame does most of its
 * GPU work between boundaries nobody marks. Images are now placed by
 * {@link PassTimeline} from the GPU's own timestamps, which do not depend on how
 * far ahead this lets the render thread run. What remains here is the latency
 * the queue limit buys -- and its price, which the harness put at up to a tenth
 * of the real frames on an Iris-shaped frame, so it is worth an A/B in game.
 *
 * <p>WHY THREE PASSES AND NOT ONE. One pass of lead is the tightest timeline,
 * and it cost a fifth of the real frames when CPU and GPU were both near their
 * limits: the thread waited out every heavy GPU pass and then could not get
 * ahead during the light ones, so the GPU idled in turn. Three passes let the
 * two overlap again, and because the placement asks how far behind the GPU
 * actually IS rather than assuming the lead is used, it loses nothing for it.
 *
 * <p>MEASURED on the SHIPPED FramePacer, PresentPacing, PresentClock and this
 * class, driven in real time against a modelled in-order GPU queue with a
 * driver swap limit; "even" is on the screen's clock, against each cycle's own
 * split (see PresentPacing):
 *
 * <pre>
 *                                        before          after
 *                                     even   fps      even   fps
 *   GPU-bound 20 fps x2, steady         0 %  21.2     100 %  21.2
 *   GPU-bound 20 fps x2, unsteady       2 %  19.3      98 %  21.7
 *   GPU-bound 35 fps x2, unsteady      61 %  21.3      97 %  38.2
 *   CPU ~ GPU 30 fps x2, unsteady      39 %  27.7     100 %  30.3
 *   CPU-bound 30 fps x2 / x3           65 / 60 %      100 / 100 %
 *   one frame in 12 taking 2.2x         0 %  20.8     100 %  23.7
 *   GPU-bound 20 fps x3                 0 %  16.0      64 %  20.3
 * </pre>
 *
 * <p>The x3 row is bounded by the pass structure, not by this class: a
 * shaderpack frame has passes of ten milliseconds and more with no boundary
 * inside them, and an image can only go out between passes.
 *
 * <p>WHAT IT COSTS: most of the queue in front of the GPU is gone, so a hitch on the CPU
 * -- a garbage collection, a chunk upload -- now reaches the GPU instead of being
 * absorbed by a frame of buffered work. That is the trade every latency limiter
 * makes, and it pays back the other way: the frame the player sees is up to a
 * whole frame younger. With frame generation adding a slot of latency of its own,
 * that is the right side of the trade -- which is why the vendors made their
 * limiters mandatory with their frame generators.
 *
 * <p>ONLY BELOW THE GRID. On the grid the pacer parks the render thread every
 * cycle anyway, the GPU catches up inside that park, and the cadence there was
 * measured even AND confirmed by eye ("at 55 it is smooth"). Nothing is changed
 * there.
 */
public final class FrameThrottle {
   /**
    * Never wait longer than this for one pass, whatever the GPU is doing. A sync
    * object that is never reached -- a lost context, a driver that dropped a
    * flush -- must cost one bounded stall and not a frozen client.
    */
   private static final long MAX_WAIT_NANOS = 100_000_000L;
   private static final long MIN_MARK_INTERVAL_NANOS = 250_000L;
   /** One blocking wait inside the driver; the loop around it enforces {@link #MAX_WAIT_NANOS}. */
   private static final long WAIT_SLICE_NANOS = 5_000_000L;
   private static final double EMA_ALPHA = 0.1;
   private static long lastMarkNanos;

   /** How the sync objects are made and asked. Swapped only by the offline harness. */
   static Sync sync = new GlSync();

   /**
    * Marked boundaries the GPU is allowed to be behind by. See the header; the
    * value is the harness's to settle, and package-private so it can.
    */
   static int lead = 3;
   /** Markers not yet waited on, oldest first, as a ring; 0 is an empty slot. */
   private static final int RING = 8;
   private static final long[] marks = new long[RING];
   private static int markCount;
   /** Waited during the cycle that is running, and its smoothed per-cycle value. */
   private static long waitedNanos;
   private static double waitedMsEma;
   /** Boundaries this cycle, and how many of them found the GPU behind. */
   private static int boundaries;
   private static int behind;
   private static double behindShareEma;
   private static boolean active;
   private static boolean failed;
   private static boolean loggedActive;

   private FrameThrottle() {
   }

   /**
    * {@link #onPassBoundary}: not throttling, or this boundary was not marked.
    * Any other value is the number of marked passes the GPU still has to
    * finish, 0 meaning it has already run out of work.
    */
   public static final int OFF_TIMELINE = -1;

   /**
    * One render pass has just been submitted. Drop a marker behind it and wait
    * until the GPU has reached the one before.
    *
    * <p>NOTHING IS PRESENTED WHILE WAITING, and that is not an omission: the
    * pass just submitted is already queued, so an image sent during the wait
    * reaches the screen at exactly the same moment as one sent right after it
    * -- when that pass ends. Deciding after the wait decides on better
    * information for the same result; see {@link FramePacer#isMidDueOnTimeline}.
    *
    * @return {@link #OFF_TIMELINE}, or how many marked passes the GPU is still
    *         behind by -- which is how long an image sent now would wait
    */
   public static int onPassBoundary() {
      if (failed || !FramePacer.wantsThrottle()) {
         release();
         return OFF_TIMELINE;
      }

      // RATE-LIMITED, for one version in particular: on MinecraftForge 1.20.1
      // the "pass boundary" is every BufferUploader draw, thousands a frame, and
      // a sync object per draw call is overhead with nothing to show for it. A
      // quarter of a millisecond between markers is still far finer than any
      // slot this pacing aims at.
      long now = System.nanoTime();
      if (markCount > 0 && now - lastMarkNanos < MIN_MARK_INTERVAL_NANOS) {
         return OFF_TIMELINE;
      }

      long here;
      try {
         here = sync.mark();
      } catch (Throwable t) {
         disable(t);
         return OFF_TIMELINE;
      }

      lastMarkNanos = now;
      int slot = markCount % RING;
      if (marks[slot] != 0L) {
         // Only reachable with a lead of RING or more; never let one leak.
         freeQuietly(marks[slot]);
      }

      marks[slot] = here;
      markCount++;
      int waitSlot = (markCount - 1 - lead) % RING;
      long waitFor = markCount > lead ? marks[waitSlot] : 0L;
      active = true;
      if (!loggedActive) {
         loggedActive = true;
         ResolutionScaler.LOGGER
            .info("ResolutionScaler: генерация кадров ниже частоты монитора — поток рендера держится не дальше трёх проходов впереди видеокарты, чтобы картинки попадали на экран в свои моменты");
      }

      try {
         if (waitFor != 0L) {
            boundaries++;
            if (!sync.reached(waitFor, false)) {
               behind++;
               long start = System.nanoTime();
               // The first ask did not flush, so the driver may still be holding
               // the commands in front of the marker; this one hands them over.
               // Without it a poll loop can wait for work nobody has submitted.
               // THE DRIVER WAITS, NOT A LOOP HERE. Neither a park nor a yield
               // will do: a park on Windows rounds up to the timer tick -- a
               // millisecond at best, 15.6 at worst -- and every microsecond of
               // overshoot is a microsecond the GPU sits with less queued; a
               // yield loop is precise but burns a core for tens of milliseconds
               // a frame, and on the weak four-core laptop this is FOR that is
               // heat, then thermal throttling, then fewer frames. A blocking
               // client wait is woken by the GPU's own signal. Sliced, so the
               // overall cap still holds on a driver that never signals.
               while (!sync.await(waitFor, WAIT_SLICE_NANOS)) {
                  if (System.nanoTime() - start > MAX_WAIT_NANOS) {
                     break;
                  }
               }

               waitedNanos += System.nanoTime() - start;
            }
         }

         FramePacer.noteTimelineBoundary();
         // How many of the passes still marked the GPU has yet to finish -- the
         // number of passes an image sent NOW would wait behind. Asked newest
         // first, and the first one reached answers for every older one, since
         // the GPU finishes them in order. Flushed once, because otherwise the
         // newest answers "no" for the trivial reason that nothing was sent.
         int trailing = 0;
         boolean flush = true;
         for (int back = 0; back < lead && back < markCount; back++) {
            long marker = marks[(markCount - 1 - back) % RING];
            if (marker == 0L || sync.reached(marker, flush)) {
               break;
            }

            flush = false;
            trailing++;
         }

         return trailing;
      } catch (Throwable t) {
         disable(t);
         return OFF_TIMELINE;
      } finally {
         if (waitFor != 0L && markCount > lead) {
            freeQuietly(waitFor);
            marks[waitSlot] = 0L;
         }
      }
   }

   private static void freeQuietly(long marker) {
      try {
         sync.free(marker);
      } catch (Throwable ignored) {
         // Freeing is best effort; the context may already be gone.
      }
   }

   /**
    * Close the books on one cycle. Called at the end-of-frame present, where
    * the pacer measures its own cycle.
    */
   public static void onCycle() {
      if (!active) {
         return;
      }

      waitedMsEma += EMA_ALPHA * (waitedNanos / 1.0e6 - waitedMsEma);
      if (boundaries > 0) {
         behindShareEma += EMA_ALPHA * ((double)behind / boundaries - behindShareEma);
      }

      waitedNanos = 0L;
      boundaries = 0;
      behind = 0;
   }

   /** Let go of the marker when throttling stops, so no sync object outlives it. */
   public static void release() {
      if (markCount > 0) {
         for (int i = 0; i < RING; i++) {
            if (marks[i] != 0L) {
               freeQuietly(marks[i]);
               marks[i] = 0L;
            }
         }

         markCount = 0;
      }

      if (active) {
         active = false;
         waitedNanos = 0L;
         waitedMsEma = 0.0;
         boundaries = 0;
         behind = 0;
         behindShareEma = 0.0;
      }
   }

   /** Whether the throttle ran this cycle -- for the overlay and the log. */
   public static boolean isActive() {
      return active;
   }

   /** Smoothed milliseconds per cycle the render thread waited for the GPU. */
   public static double waitedMillis() {
      return waitedMsEma;
   }

   /** Smoothed share of pass boundaries at which the GPU was behind. */
   public static double behindShare() {
      return behindShareEma;
   }

   private static void disable(Throwable t) {
      failed = true;
      release();
      ResolutionScaler.LOGGER.warn("ResolutionScaler: ограничитель очереди видеокарты отключён до конца сессии — генерация продолжит работать без него", t);
   }

   /** The three operations the throttle needs from the GPU. */
   interface Sync {
      /** A marker behind everything submitted so far; never 0. */
      long mark();

      /** Whether the GPU has passed the marker; never blocks. */
      boolean reached(long marker, boolean flush);

      /** Block until the GPU passes the marker or the timeout runs out; flushes first. */
      boolean await(long marker, long timeoutNanos);

      void free(long marker);
   }

   /**
    * Raw GL 3.2 sync objects, identical on every version this mod builds for.
    *
    * <p>NOT blaze3d's GpuFence, for two reasons read out of its bytecode: its
    * poll passes no flush flag, so a loop over it can wait for commands the
    * driver has not submitted yet; and creating one inside a render pass throws.
    * A raw sync object is the same thing one layer down, with the flag.
    */
   private static final class GlSync implements Sync {
      @Override
      public long mark() {
         long handle = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
         if (handle == 0L) {
            throw new IllegalStateException("glFenceSync вернул 0");
         }

         return handle;
      }

      @Override
      public boolean reached(long marker, boolean flush) {
         return this.clientWait(marker, flush, 0L);
      }

      @Override
      public boolean await(long marker, long timeoutNanos) {
         // Always flushed: a blocking wait on commands the driver is still
         // holding back would simply sit out its whole timeout.
         return this.clientWait(marker, true, timeoutNanos);
      }

      private boolean clientWait(long marker, boolean flush, long timeoutNanos) {
         int result = GL32.glClientWaitSync(marker, flush ? GL32.GL_SYNC_FLUSH_COMMANDS_BIT : 0, timeoutNanos);
         if (result == GL32.GL_WAIT_FAILED) {
            throw new IllegalStateException("glClientWaitSync: GL_WAIT_FAILED");
         }

         return result == GL32.GL_ALREADY_SIGNALED || result == GL32.GL_CONDITION_SATISFIED;
      }

      @Override
      public void free(long marker) {
         GL32.glDeleteSync(marker);
      }
   }
}
