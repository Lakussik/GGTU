package neoggtu.resolutionscaler.hardware;

import neoggtu.resolutionscaler.ResolutionScaler;
import neoggtu.resolutionscaler.compat.VersionCompat;

public final class DisplayResolutionDetector {
   private static final int QHD_WIDTH = 2560;
   private static final int QHD_HEIGHT = 1440;
   private static final int FALLBACK_REFRESH_HZ = 60;
   private static Boolean lowResolution;
   private static Integer refreshRateHz;

   private DisplayResolutionDetector() {
   }

   public static int getRefreshRateHz() {
      if (refreshRateHz == null) {
         refreshRateHz = detectRefreshRate();
      }

      return refreshRateHz;
   }

   private static int detectRefreshRate() {
      try {
         // {width, height, hz}, or null -- see VersionCompat#primaryDisplayMode.
         int[] mode = VersionCompat.primaryDisplayMode();
         if (mode != null && mode[2] > 0) {
            ResolutionScaler.LOGGER.info("ResolutionScaler: частота обновления монитора {} Гц", mode[2]);
            return mode[2];
         }
      } catch (Throwable t) {
         ResolutionScaler.LOGGER.warn("Не удалось определить частоту обновления монитора", t);
      }

      return 60;
   }

   public static boolean isLowResolution() {
      if (lowResolution == null) {
         lowResolution = detect();
      }

      return lowResolution;
   }

   private static boolean detect() {
      try {
         int[] mode = VersionCompat.primaryDisplayMode();
         if (mode == null) {
            return false;
         }

         boolean low = mode[0] < 2560 || mode[1] < 1440;
         ResolutionScaler.LOGGER
            .info(
               "ResolutionScaler: разрешение монитора {}x{} -> {}",
               new Object[]{mode[0], mode[1], low ? "<= FullHD (надбавка к renderScale)" : ">= QHD (без надбавки)"}
            );
         return low;
      } catch (Throwable t) {
         ResolutionScaler.LOGGER.warn("Не удалось определить разрешение монитора — надбавка к renderScale не применяется", t);
         return false;
      }
   }
}
