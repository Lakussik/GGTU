package neoggtu.resolutionscaler.hardware;

import neoggtu.resolutionscaler.ResolutionScaler;
import neoggtu.resolutionscaler.ResolutionScalerConfig;
import neoggtu.resolutionscaler.compat.DhCompat;
import neoggtu.resolutionscaler.compat.DhSettings;
import neoggtu.resolutionscaler.compat.ShaderProfileSync;
import neoggtu.resolutionscaler.compat.VersionCompat;
import neoggtu.resolutionscaler.render.FxaaTuning;
import neoggtu.resolutionscaler.render.GpuCompat;
import neoggtu.resolutionscaler.render.McasTuning;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

public final class HardwareDetector {
   private static final String[] INTEGRATED_KEYWORDS = new String[]{
      "uhd graphics",
      "hd graphics",
      "iris pro",
      "iris plus",
      "radeon(tm) graphics",
      "radeon graphics",
      "vega 3",
      "vega 6",
      "vega 7",
      "vega 8",
      "vega 10",
      "vega 11",
      "radeon 610m",
      "radeon 660m",
      "radeon 680m",
      "radeon 780m",
      "arc graphics",
      "xe graphics",
      "llvmpipe",
      "softpipe",
      "swiftshader",
      "microsoft basic render driver",
      "apple m"
   };
   private static final String[] VERY_WEAK_KEYWORDS = new String[]{
      "gt 1030",
      "gtx 1050",
      "gtx 960",
      "gtx 950",
      "gtx 750",
      "geforce 210",
      "mx570",
      "mx450",
      "mx350",
      "mx330",
      "mx250",
      "mx230",
      "mx150",
      "mx130",
      "mx110",
      "radeon 520",
      "radeon 530",
      "radeon 540",
      "rx 550",
      "r7 240",
      "r7 250",
      "arc a310"
   };
   private static final String[] WEAK_KEYWORDS = new String[]{
      "gtx 1050 ti",
      "gtx 1650 super",
      "gtx 1650",
      "gtx 1660 ti",
      "gtx 1660",
      "gtx 1060",
      "gtx 970",
      "rtx 3050",
      "rtx 5050",
      "rx 6500 xt",
      "rx 6400",
      "rx 5600 xt",
      "rx 5500 xt",
      "rx 580",
      "rx 570",
      "rx 560",
      "rx 470",
      "rx 460",
      "r9 380",
      "arc a380",
      "arc a350"
   };
   private static final String[] MID_KEYWORDS = new String[]{
      "rtx 5060",
      "rtx 4060 ti",
      "rtx 4060",
      "rtx 3060 ti",
      "rtx 3060",
      "rtx 2070 super",
      "rtx 2070",
      "rtx 2060 super",
      "rtx 2060",
      "gtx 1080 ti",
      "gtx 1080",
      "gtx 1070 ti",
      "gtx 1070",
      "gtx 980 ti",
      "gtx 980",
      "rx 7600 xt",
      "rx 7600",
      "rx 6700",
      "rx 6650 xt",
      "rx 6600 xt",
      "rx 6600",
      "rx 5700 xt",
      "rx 5700",
      "rx 590",
      "rx 480",
      "rx 9060",
      "r9 390",
      "arc a580",
      "arc a750",
      "iris xe",
      "apple m1 pro",
      "apple m2 pro",
      "apple m3 pro",
      "apple m4 pro"
   };
   private static final String[] POWERFUL_KEYWORDS = new String[]{
      "rtx 5070",
      "rtx 4070",
      "rtx 3080 ti",
      "rtx 3080",
      "rtx 3070 ti",
      "rtx 3070",
      "rtx 2080 ti",
      "rtx 2080",
      "rx 9070",
      "rx 7900 gre",
      "rx 7800 xt",
      "rx 7700 xt",
      "rx 6900 xt",
      "rx 6800 xt",
      "rx 6800",
      "rx 6700 xt",
      "arc b580",
      "arc a770",
      "apple m1 max",
      "apple m2 max",
      "apple m3 max",
      "apple m4 max"
   };
   private static final String[] TOP_KEYWORDS = new String[]{
      "rtx 5090",
      "rtx 5080",
      "rtx 4090",
      "rtx 4080",
      "rtx 3090 ti",
      "rtx 3090",
      "titan",
      "rtx pro 6000",
      "rx 9070 xt",
      "rx 7900 xtx",
      "rx 7900 xt",
      "rx 6950 xt",
      "radeon vii",
      "apple m1 ultra",
      "apple m2 ultra",
      "apple m3 ultra"
   };
   private static final List<HardwareDetector.KeywordEntry> SORTED_KEYWORDS = buildSortedKeywords();

   private HardwareDetector() {
   }

   /**
    * First-launch auto-detect, and the ONE call that must never throw.
    *
    * <p>It runs from Fabric's CLIENT_STARTED callback, so an exception here is not
    * "detection failed" -- it propagates out of the lifecycle event and takes the
    * client down before a single frame is drawn, which is also before
    * {@link neoggtu.resolutionscaler.render.FailSafe} exists to catch anything.
    * And the body is precisely the risky kind: config file I/O, plus reflection
    * into two OTHER mods' APIs (Iris via ShaderProfileSync, Distant Horizons via
    * DhCompat) whose versions we do not control.
    *
    * <p>The fallback is simply to leave the config as it shipped: upscaling off,
    * BALANCED preset. The player can set it by hand, and the log says why.
    */
   public static void runOnFirstLaunch() {
      if (ResolutionScalerConfig.wasFreshlyCreated()) {
         try {
            applyNow();
         } catch (Throwable t) {
            ResolutionScaler.LOGGER
               .warn(
                  "ResolutionScaler: авто-детект железа не удался — конфиг остаётся с настройками по умолчанию (апскейл выключен). Игра работает как обычно",
                  t
               );
         }
      }
   }

   public static void applyNow() {
      boolean deviceReady = GpuCompat.deviceReady();
      if (!deviceReady) {
         ResolutionScaler.LOGGER.warn("ResolutionScaler: GPU-устройство ещё не готово — авто-детект железа пропущен");
      } else {
         String rawRenderer = GpuCompat.rendererName();
         String label = cleanLabel(rawRenderer);
         HardwareDetector.GpuTier tier = classify(rawRenderer);
         // AN UNRECOGNISED CARD GETS SETTINGS, NOT A DECISION. The tier still
         // sizes the preset so the numbers in the settings screen are sensible
         // if the player switches the mod on, but switching it on is theirs to
         // do: enabling an upscaler and reconfiguring a shaderpack and Distant
         // Horizons on a card we could not identify is a guess made at the one
         // moment the player cannot attribute the result to us.
         boolean unknown = isUnknown(rawRenderer);
         ResolutionScalerConfig config = ResolutionScalerConfig.get();
         config.setUpscalingEnabled(!unknown);
         config.setUpscaleMode(tier.upscaleMode());
         config.setPreset(ResolutionScalerConfig.Preset.CUSTOM);
         config.setCustomRenderScale(tier.renderScale);
         config.setCustomSharpness(tier.sharpness);
         config.setCustomGpuLabel(label);
         config.setCustomShaderProfile(tier.shaderProfile);
         config.setCustomMcasTuning(tier.mcasTuning);
         config.setCustomFxaaTuning(tier.fxaaTuning);
         config.save();
         // Other people's settings are only rewritten for a card we actually
         // recognise -- see the note above.
         // The "integrate with other mods" switch is gone with the release
         // cleanup; recognising the card is the condition that was ever doing
         // the work here, and it is the one kept.
         if (!unknown) {
            // Announced: detection just switched the upscaler on and moved the
            // pack's own settings, and that is exactly the change a player
            // would otherwise find later without knowing where it came from.
            ShaderProfileSync.syncToGpu(true);
            DhCompat.apply(tier.dhSettings);
         }

         if (unknown) {
            ResolutionScaler.LOGGER
               .info(
                  "ResolutionScaler: видеокарта \"{}\" не в списке известных — настройки подобраны по средней категории, но апскейл НЕ включён и чужие настройки не тронуты. Включить можно в настройках мода",
                  label
               );
         } else {
            ResolutionScaler.LOGGER
               .info(
                  "ResolutionScaler: авто-детект железа (GPU=\"{}\", категория={}) -> апскейл={}, renderScale={}, sharpness={}",
                  new Object[]{label, tier, tier.upscaleMode(), tier.renderScale, tier.sharpness}
               );
         }
      }
   }

   /**
    * The tier for a card no keyword matched.
    *
    * <p>=====================================================================
    * AN UNKNOWN CARD IS AN OLD CARD FAR MORE OFTEN THAN A NEW ONE
    * =====================================================================
    *
    * <p>This used to be POWERFUL, the second strongest of six tiers, and that is
    * backwards. The keyword list covers roughly 2016 onwards, so the cards that
    * fall through it are the ones released BEFORE it -- GTX 660/760, Radeon HD
    * 7850, R9 270 -- plus Quadro/FirePro, the Nouveau and Mesa renderer strings,
    * and anything mobile that spells itself differently. A brand new card lands
    * here too, but that case is a mild loss (one preset step down, visible in
    * the settings) while the other is the mod deciding, on a 2013 card, that it
    * should turn itself on at a 0.72 render scale with a MEDIUM shader profile
    * and Distant Horizons at 96 chunks. The first launch is exactly when a
    * player has no idea which of the mod's settings did that to them.
    *
    * <p>MID is the honest answer to "I do not recognise this": it is the middle
    * of the range, so it is wrong by at most a couple of steps in either
    * direction, and {@link #applyNow} additionally leaves the mod SWITCHED OFF
    * in this case rather than enabling itself on a guess.
    */
   /**
    * The shaderpack quality profile this video card gets, read from the card
    * itself every time rather than from a value saved at first launch -- a
    * config carried over from another machine, or one made before detection
    * existed, would otherwise keep a profile for hardware that is not there.
    * An unknown card lands on MID, like everywhere else here.
    *
    * @return null while the GPU device is not up yet
    */
   public static String shaderProfileForGpu() {
      if (!GpuCompat.deviceReady()) {
         return null;
      }

      return classify(GpuCompat.rendererName()).shaderProfile;
   }

   /** The card's name as the chat line shows it, or null before the device is up. */
   public static String gpuLabel() {
      return GpuCompat.deviceReady() ? cleanLabel(GpuCompat.rendererName()) : null;
   }

   private static final HardwareDetector.GpuTier UNKNOWN_TIER = HardwareDetector.GpuTier.MID;

   private static HardwareDetector.GpuTier classify(String renderer) {
      if (renderer != null && !renderer.isBlank()) {
         String lower = renderer.toLowerCase(Locale.ROOT);

         for (HardwareDetector.KeywordEntry entry : SORTED_KEYWORDS) {
            if (lower.contains(entry.keyword())) {
               return entry.tier();
            }
         }

         return UNKNOWN_TIER;
      } else {
         return UNKNOWN_TIER;
      }
   }

   /** Whether the renderer string matched nothing in the keyword list. */
   private static boolean isUnknown(String renderer) {
      if (renderer == null || renderer.isBlank()) {
         return true;
      }

      String lower = renderer.toLowerCase(Locale.ROOT);

      for (HardwareDetector.KeywordEntry entry : SORTED_KEYWORDS) {
         if (lower.contains(entry.keyword())) {
            return false;
         }
      }

      return true;
   }

   private static String cleanLabel(String renderer) {
      if (renderer != null && !renderer.isBlank()) {
         int slash = renderer.indexOf(47);
         return (slash >= 0 ? renderer.substring(0, slash) : renderer).trim();
      } else {
         return null;
      }
   }

   private static List<HardwareDetector.KeywordEntry> buildSortedKeywords() {
      List<HardwareDetector.KeywordEntry> entries = new ArrayList<>();
      addAll(entries, INTEGRATED_KEYWORDS, HardwareDetector.GpuTier.INTEGRATED);
      addAll(entries, VERY_WEAK_KEYWORDS, HardwareDetector.GpuTier.VERY_WEAK);
      addAll(entries, WEAK_KEYWORDS, HardwareDetector.GpuTier.WEAK);
      addAll(entries, MID_KEYWORDS, HardwareDetector.GpuTier.MID);
      addAll(entries, POWERFUL_KEYWORDS, HardwareDetector.GpuTier.POWERFUL);
      addAll(entries, TOP_KEYWORDS, HardwareDetector.GpuTier.TOP);
      entries.sort(Comparator.<HardwareDetector.KeywordEntry>comparingInt(e -> e.keyword().length()).reversed());
      return List.copyOf(entries);
   }

   private static void addAll(List<HardwareDetector.KeywordEntry> out, String[] keywords, HardwareDetector.GpuTier tier) {
      for (String keyword : keywords) {
         out.add(new HardwareDetector.KeywordEntry(keyword, tier));
      }
   }

   public enum GpuTier {
      INTEGRATED(
         0.42F,
         1.0F,
         "LOW",
         new McasTuning(0.05F, 0.25F, 0.95F, 0.006F, 0.04F, 0.92F),
         new FxaaTuning(0.083F, 0.55F),
         new DhSettings(24, "HALF_CHUNK", "LOW", "LOW", 1.0F, true)
      ),
      VERY_WEAK(
         0.48F,
         0.97F,
         "LOW",
         new McasTuning(0.06F, 0.28F, 0.93F, 0.007F, 0.045F, 0.9F),
         new FxaaTuning(0.083F, 0.5F),
         new DhSettings(32, "HALF_CHUNK", "LOW", "LOW", 1.0F, true)
      ),
      WEAK(
         0.56F,
         0.92F,
         "LOW",
         new McasTuning(0.07F, 0.3F, 0.92F, 0.008F, 0.05F, 0.88F),
         new FxaaTuning(0.1F, 0.45F),
         new DhSettings(48, "FOUR_BLOCKS", "LOW", "MEDIUM", 0.8F, true)
      ),
      // RENDER SCALE 0.64 -> 0.72 ON 2026-09-23, on the report that a mid card
      // looked too soft on the auto-detected preset. What the player actually
      // got was less than the field says: the TEMPORAL path takes
      // TEMPORAL_SCALE_BONUS (0.05) off, so 0.64 rendered at 0.59 on 1440p --
      // fine detail ~0.31 on the Preset ladder, below even BALANCED. 0.72
      // renders at 0.67 (0.73 below 1440p), the lower edge of the 0.70..0.75
      // flat spot, and is the same number POWERFUL has: a 3060/4060 carries
      // it, and the two tiers still differ in shader profile and DH.
      MID(0.72F, 0.82F, "MEDIUM", McasTuning.DEFAULT, FxaaTuning.DEFAULT, new DhSettings(64, "FOUR_BLOCKS", "MEDIUM", "MEDIUM", 0.6F, true)),
      POWERFUL(
         0.72F,
         0.7F,
         "MEDIUM",
         new McasTuning(0.1F, 0.4F, 0.85F, 0.012F, 0.07F, 0.8F),
         new FxaaTuning(0.15F, 0.3F),
         new DhSettings(96, "TWO_BLOCKS", "MEDIUM", "MEDIUM", 0.5F, true)
      ),
      TOP(
         0.8F,
         0.6F,
         "HIGH",
         new McasTuning(0.12F, 0.45F, 0.75F, 0.015F, 0.08F, 0.7F),
         new FxaaTuning(0.166F, 0.25F),
         new DhSettings(128, "TWO_BLOCKS", "MEDIUM", "MEDIUM", 0.5F, true)
      );

      private final float renderScale;
      private final float sharpness;
      private final String shaderProfile;
      private final McasTuning mcasTuning;
      private final FxaaTuning fxaaTuning;
      private final DhSettings dhSettings;

      GpuTier(float renderScale, float sharpness, String shaderProfile, McasTuning mcasTuning, FxaaTuning fxaaTuning, DhSettings dhSettings) {
         this.renderScale = renderScale;
         this.sharpness = sharpness;
         this.shaderProfile = shaderProfile;
         this.mcasTuning = mcasTuning;
         this.fxaaTuning = fxaaTuning;
         this.dhSettings = dhSettings;
      }

      /**
       * CLASSIC BELOW MID, TEMPORAL FROM MID UP -- 2026-09-23.
       *
       * <p>The temporal path is the better picture and the heavier one:
       * accumulate.fsh is the largest shader in the mod, plus the geometry
       * history, the entity field and two full-resolution RGBA8 histories. On a
       * weak card that cost comes straight out of the frames the upscaler was
       * switched on to buy, and a card that runs at a low scale also runs at a
       * low frame rate, where temporal history is at its most smeared. The
       * classic path has no history to smear, costs one spatial pass, and gets
       * no TEMPORAL_SCALE_BONUS discount -- so the same field renders 0.05
       * sharper there for free.
       */
      public ResolutionScalerConfig.UpscaleMode upscaleMode() {
         return this.ordinal() < MID.ordinal() ? ResolutionScalerConfig.UpscaleMode.CLASSIC : ResolutionScalerConfig.UpscaleMode.TEMPORAL;
      }
   }

   private record KeywordEntry(String keyword, HardwareDetector.GpuTier tier) {
   }
}
