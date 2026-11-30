package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScaler;
import neoggtu.resolutionscaler.ResolutionScalerConfig;

public final class FrameGenStats {
   private static final long REPORT_INTERVAL_NANOS = 1000000000L;
   private static long windowStartNanos;
   private static int realFrames;
   private static int generatedFrames;
   private static volatile int displayRealFps;
   private static volatile int displayGeneratedFps;

   private FrameGenStats() {
   }

   /**
    * One real frame plus however many synthetic ones went with it: 1 at 2x, 2 at
    * 3x. Counted as a cycle rather than as a pair since 5.0.0, because the
    * multiplier is now chosen per cycle and a fixed "+1" would under-report 3x
    * by exactly the frames it exists to add.
    */
   public static void recordCycle(int generated) {
      realFrames++;
      generatedFrames += Math.max(0, generated);
      report();
   }

   public static void recordRealOnly() {
      realFrames++;
      report();
   }

   public static void reset() {
      windowStartNanos = 0L;
      realFrames = 0;
      generatedFrames = 0;
      displayRealFps = 0;
      displayGeneratedFps = 0;
   }

   public static int getDisplayRealFps() {
      return displayRealFps;
   }

   public static int getDisplayGeneratedFps() {
      return displayGeneratedFps;
   }

   private static void report() {
      long now = System.nanoTime();
      if (windowStartNanos == 0L) {
         windowStartNanos = now;
      } else {
         long elapsed = now - windowStartNanos;
         if (elapsed >= 1000000000L) {
            double seconds = elapsed / 1.0E9;
            displayRealFps = (int)Math.round(realFrames / seconds);
            displayGeneratedFps = (int)Math.round(generatedFrames / seconds);
            // Counted always, LOGGED only behind the overlay setting: the counter
            // itself feeds the overlay and must never have a hole in it, but a
            // line a second in someone else's latest.log is a megabyte an hour
            // of something they did not ask to be told.
            if (generatedFrames > 0 && ResolutionScalerConfig.get().isPerformanceOverlayEnabled()) {
               ResolutionScaler.LOGGER
                  .info(
                     "ResolutionScaler: на экран уходит {} кадров/с = {} настоящих + {} сгенерированных (F3 показывает только настоящие)",
                     new Object[]{displayRealFps + displayGeneratedFps, displayRealFps, displayGeneratedFps}
                  );
            }

            windowStartNanos = now;
            realFrames = 0;
            generatedFrames = 0;
         }
      }
   }
}
