package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScaler;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL33;

/**
 * When each image actually reached the screen -- read off the GPU's own clock,
 * not the CPU's.
 *
 * <p>=====================================================================
 * THE INSTRUMENT {@link PresentPacing} ASKED FOR IN ITS OWN HEADER
 * =====================================================================
 *
 * <p>The pacing meter has always timed a present at the instant its swap
 * RETURNED on the CPU, and said in its header that this is not the instant the
 * pixels change "if the GPU is running a queue behind" -- and that if the meter
 * ever read well while the picture juddered, this was the next instrument to
 * build. 2026-09-25 is that day, from both directions at once:
 *
 * <ul>
 *   <li>below the grid, with the GPU a frame behind, the meter read 90 % and
 *       more on cycles whose images the GPU was executing back to back (see
 *       {@link FrameThrottle});
 *   <li>with the throttle on, the opposite: the images are placed a pass ahead
 *       of the moment they appear, and the CPU meter read 4 % for a cadence
 *       that was even on screen to within a millisecond.
 * </ul>
 *
 * <p>So the meter now reads THIS. A {@code glQueryCounter(GL_TIMESTAMP)} is
 * issued right behind each present's blit; the GPU writes its clock into it when
 * it gets there, which is the moment the new image becomes the one the flip
 * shows. The results are collected a few frames later, whenever they are ready
 * -- never waited for, since waiting for a query result is a pipeline stall --
 * and converted to {@code System.nanoTime()} with an offset re-measured once a
 * second, so the pacer can use them next to its own instants.
 *
 * <p>WHAT IT DOES NOT SEE: with the game in a window, the compositor shows the
 * image at its next refresh, so the screen is quantised to the refresh interval
 * on top of this. The instant measured is the one the mod controls; the
 * quantisation is the display's.
 */
public final class PresentClock {
   /** Stamps in flight. Results arrive two to four frames late, at most three per frame are issued. */
   private static final int RING = 64;
   /** How often the GPU clock is re-read against the CPU clock. */
   private static final long CALIBRATE_EVERY_NANOS = 1_000_000_000L;

   /** The GL side of it. Swapped only by the offline harness. */
   static Stamps stamps = new GlStamps();

   private static final int[] slotOf = new int[RING];
   private static final long[] issuedAt = new long[RING];
   /** Stamps issued, and stamps handed on; the ones in between are in flight. */
   private static long issued;
   private static long collected;
   /** GPU clock minus CPU clock, in nanoseconds. */
   private static long offsetNanos;
   private static long calibratedAt;
   private static boolean failed;

   private PresentClock() {
   }

   /**
    * Right after a present's blit and before its swap -- the image is complete
    * on the GPU exactly when this point in the command stream is reached.
    *
    * @param slotId where in the cycle this image sits, as for
    *               {@link PresentPacing#onPresented(int)}
    */
   /**
    * Not an image: the point in the command stream where frame generation's
    * own passes end, for FramePacer#noteGpuBusy. Delivered to the pacer only,
    * never to the meter.
    */
   public static final int MARK_GENERATED = -2;
   /** The same, where generation's passes START; the difference is what generation cost the GPU this cycle. */
   public static final int MARK_GENERATING = -3;

   public static void stamp(int slotId) {
      if (failed) {
         return;
      }

      if (issued - collected >= RING) {
         // Nobody has collected for a whole ring: the oldest one is about to be
         // reused, so it is given up rather than read back as garbage.
         collected = issued - RING + 1;
      }

      int i = (int)(issued % RING);
      try {
         stamps.issue(i);
      } catch (Throwable t) {
         fail(t);
         return;
      }

      slotOf[i] = slotId;
      issuedAt[i] = System.nanoTime();
      issued++;
   }

   /**
    * Hand every stamp the GPU has resolved, oldest first, to the meter and to
    * the pacer. Called once per frame; stops at the first one not ready yet, so
    * the order images reached the screen in is the order they are reported in.
    */
   public static void collect() {
      if (failed || collected == issued && AsyncPresenter.peekShown() == null) {
         return;
      }

      try {
         long now = System.nanoTime();
         if (calibratedAt == 0L || now - calibratedAt > CALIBRATE_EVERY_NANOS) {
            offsetNanos = stamps.gpuNow() - System.nanoTime();
            calibratedAt = now;
         }

         // TWO QUEUES, ONE SERIES (2026-09-26). With AsyncPresenter the mid images
         // are stamped in a context of their own, and the meter needs every image
         // in the order it reached the screen. Merged on the GPU clock, which both
         // contexts share. A stamp of ours that is ready is only handed on once
         // the other thread has nothing reported-but-earlier and nothing still
         // unreported that could be; one of ours that is NOT ready is later than
         // anything the other thread has reported, since the GPU has not got
         // there yet.
         while (true) {
            int i = (int)(collected % RING);
            boolean ready = collected != issued && stamps.ready(i);
            long[] other = AsyncPresenter.peekShown();
            if (ready) {
               long raw = stamps.read(i);
               if (other != null && other[1] < raw) {
                  AsyncPresenter.pollShown();
                  PresentPacing.onDisplayed((int)other[0], other[1] - offsetNanos);
                  continue;
               }

               if (other == null && AsyncPresenter.hasUnreported()) {
                  break;
               }

               long shown = raw - offsetNanos;
               collected++;
               if (slotOf[i] == MARK_GENERATED) {
                  FramePacer.onGenerated(shown);
                  continue;
               }

               if (slotOf[i] == MARK_GENERATING) {
                  FramePacer.onGenerating(shown);
                  continue;
               }

               PresentPacing.onDisplayed(slotOf[i], shown);
               FramePacer.onDisplayed(slotOf[i], shown, issuedAt[i]);
               continue;
            }

            if (other != null) {
               AsyncPresenter.pollShown();
               PresentPacing.onDisplayed((int)other[0], other[1] - offsetNanos);
               continue;
            }

            break;
         }
      } catch (Throwable t) {
         fail(t);
      }
   }

   /** Whether the screen's clock is being read at all. False on a driver without timestamp queries. */
   public static boolean isAvailable() {
      return !failed && issued > 0L;
   }

   /**
    * Forget what is in flight -- after a reset of the pacing, whose meter would
    * otherwise receive the tail of a series it no longer belongs to.
    */
   public static void reset() {
      collected = issued;
      while (AsyncPresenter.peekShown() != null) {
         AsyncPresenter.pollShown();
      }
   }

   private static void fail(Throwable t) {
      failed = true;
      ResolutionScaler.LOGGER.warn("ResolutionScaler: метки времени видеокарты недоступны — разнос картинок меряется по часам процессора", t);
   }

   /** What the clock needs from the GPU. */
   interface Stamps {
      /** Write the GPU's clock into stamp {@code i} when the command stream reaches here. */
      void issue(int i);

      /** Whether stamp {@code i} has been written; never blocks. */
      boolean ready(int i);

      /** The GPU clock stamp {@code i} recorded, in nanoseconds. */
      long read(int i);

      /** The GPU clock now, in nanoseconds. */
      long gpuNow();
   }

   /** Timestamp queries, core since OpenGL 3.3 -- every version this mod builds for. */
   private static final class GlStamps implements Stamps {
      private int[] ids;

      @Override
      public void issue(int i) {
         if (this.ids == null) {
            // A counter with no bits is a driver that accepts the call and
            // records nothing -- the spec allows it. Better to say so once than
            // to feed the meter zeros.
            if (GL15.glGetQueryi(GL33.GL_TIMESTAMP, GL15.GL_QUERY_COUNTER_BITS) <= 0) {
               throw new IllegalStateException("GL_TIMESTAMP: 0 бит счётчика");
            }

            this.ids = new int[RING];
            GL15.glGenQueries(this.ids);
         }

         GL33.glQueryCounter(this.ids[i], GL33.GL_TIMESTAMP);
      }

      @Override
      public boolean ready(int i) {
         return GL15.glGetQueryObjecti(this.ids[i], GL15.GL_QUERY_RESULT_AVAILABLE) != 0;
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
