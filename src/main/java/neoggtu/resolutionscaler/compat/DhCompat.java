package neoggtu.resolutionscaler.compat;

import neoggtu.resolutionscaler.ClientBoot;
import neoggtu.resolutionscaler.ResolutionScaler;
import neoggtu.resolutionscaler.ResolutionScalerConfig;
import java.util.Objects;

public final class DhCompat {
   private static final boolean DH_LOADED = VersionCompat.isModLoaded("distanthorizons");
   private static volatile DhSettings pending;
   private static boolean pollerRegistered;
   /** What {@link #syncDitherFade()} last handed DH, and whether it got there. */
   private static Boolean ditherWanted;
   private static boolean ditherPushed;

   private DhCompat() {
   }

   public static boolean isDhLoaded() {
      return DH_LOADED;
   }

   /**
    * Keeps DH's LOD dither in step with our setting, and does nothing at all on
    * the ticks where it is already there.
    *
    * <p>DELIBERATELY SEPARATE FROM {@link #apply}, which carries the hardware
    * tier's DhSettings. Those values are the player's picture quality and are
    * pushed once; this one is a RENDERING-PIPELINE fact that has to follow the
    * upscaler being on or off, and it must be able to hand the setting back. Not
    * folding it into the DhSettings record also leaves the tier table in
    * HardwareDetector byte-for-byte as it was, which is where it should stay.
    *
    * <p>Called from the client tick, next to
    * {@code ShaderProfileSync.ensureAntiAliasingDisabled}, and for the same
    * reason: it is self-healing. If the player changes DH's own setting, or ours,
    * or switches the upscaler off, the next tick converges. The comparison below
    * is what keeps that free -- reflection runs only when the answer changes.
    *
    * <p>See {@code DhWrapper#trySetDitherFade} for why the dither is a problem
    * and why this is an API override rather than a write.
    */
   public static void syncDitherFade() {
      if (DH_LOADED) {
         ResolutionScalerConfig config = ResolutionScalerConfig.get();
         // null hands the setting back to the player: no upscaler, no reason for
         // us to have an opinion about it.
         // The switch this used to read is gone with the release cleanup: the
         // override is unconditional while the upscaler runs, which is the state
         // it shipped in and the only one it was ever measured in. With the
         // upscaler off the dither is doing its job and null hands the setting
         // straight back to the player's own config.
         Boolean want = config.isUpscalingEnabled() ? Boolean.FALSE : null;
         if (!ditherPushed || !Objects.equals(want, ditherWanted)) {
            if (DhWrapper.trySetDitherFade(want)) {
               ditherWanted = want;
               ditherPushed = true;
            }
         }
      }
   }

   public static void apply(DhSettings settings) {
      if (DH_LOADED && settings != null) {
         pending = settings;
         if (DhWrapper.tryApply(settings)) {
            pending = null;
         } else {
            ensurePoller();
         }
      }
   }

   private static synchronized void ensurePoller() {
      if (!pollerRegistered) {
         pollerRegistered = true;
         ResolutionScaler.LOGGER.info("ResolutionScaler: DH ещё не инициализирован — настройки будут применены при готовности API");
         ClientBoot.runAtEndOfTick(() -> {
            DhSettings p = pending;
            if (p != null) {
               if (DhWrapper.tryApply(p)) {
                  pending = null;
               }
            }
         });
      }
   }
}
