package neoggtu.resolutionscaler.compat;

import neoggtu.resolutionscaler.ResolutionScaler;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

final class DhWrapper {
   private static final String ENUM_MAX_HORIZONTAL = "com.seibel.distanthorizons.api.enums.config.EDhApiMaxHorizontalResolution";
   private static final String ENUM_VERTICAL_QUALITY = "com.seibel.distanthorizons.api.enums.config.EDhApiVerticalQuality";
   private static final String ENUM_HORIZONTAL_QUALITY = "com.seibel.distanthorizons.api.enums.config.EDhApiHorizontalQuality";
   /**
    * The INTERNAL config class, and the only thing in this file that is not the
    * public API. {@code ditherDhFade} is not exposed by
    * {@code IDhApiGraphicsConfig} -- checked with javap against DH 3.3.0, which
    * lists twenty-odd entries and not that one -- so there is no supported way
    * to reach it. See {@link #trySetDitherFade} for why it is worth reaching
    * anyway, and for what happens when this class is not there.
    */
   private static final String CONFIG_QUALITY = "com.seibel.distanthorizons.core.config.Config$Client$Advanced$Graphics$Quality";
   private static boolean initialized;
   private static boolean available;
   private static Field configsField;
   private static Method graphicsMethod;
   private static Class<?> graphicsConfigClass;
   private static Method canOverrideMethod;
   private static Method setValueMethod;
   private static boolean ditherInitialized;
   private static Object ditherEntry;
   private static Method ditherSetApiValue;

   private DhWrapper() {
   }

   private static synchronized void init() {
      if (!initialized) {
         initialized = true;

         try {
            Class<?> delayed = Class.forName("com.seibel.distanthorizons.api.DhApi$Delayed");
            configsField = delayed.getField("configs");
            Class<?> configClass = Class.forName("com.seibel.distanthorizons.api.interfaces.config.IDhApiConfig");
            graphicsMethod = configClass.getMethod("graphics");
            graphicsConfigClass = Class.forName("com.seibel.distanthorizons.api.interfaces.config.client.IDhApiGraphicsConfig");
            Class<?> configValueClass = Class.forName("com.seibel.distanthorizons.api.interfaces.config.IDhApiConfigValue");
            canOverrideMethod = configValueClass.getMethod("getCanBeOverrodeByApi");
            setValueMethod = configValueClass.getMethod("setValue", Object.class);
            available = true;
         } catch (Throwable t) {
            ResolutionScaler.LOGGER.warn("Distant Horizons обнаружен, но его публичный API недоступен/изменился — авто-тюнинг DH отключён", t);
            available = false;
         }
      }
   }

   static boolean tryApply(DhSettings s) {
      init();
      if (!available) {
         return true;
      }

      try {
         Object configs = configsField.get(null);
         if (configs == null) {
            return false;
         }

         Object graphics = graphicsMethod.invoke(configs);
         if (graphics == null) {
            return false;
         }

         setValue(graphics, "chunkRenderDistance", s.chunkRenderDistance());
         setValue(
            graphics,
            "maxHorizontalResolution",
            resolveEnum("com.seibel.distanthorizons.api.enums.config.EDhApiMaxHorizontalResolution", s.maxHorizontalResolution())
         );
         setValue(graphics, "verticalQuality", resolveEnum("com.seibel.distanthorizons.api.enums.config.EDhApiVerticalQuality", s.verticalQuality()));
         setValue(graphics, "horizontalQuality", resolveEnum("com.seibel.distanthorizons.api.enums.config.EDhApiHorizontalQuality", s.horizontalQuality()));
         setValue(graphics, "overdrawPreventionRadius", s.overdrawPreventionRadius());
         setValue(graphics, "caveCullingEnabled", s.caveCulling());
         ResolutionScaler.LOGGER
            .info(
               "ResolutionScaler: применены настройки Distant Horizons (renderDistance={}, maxHorizRes={}, vert={}, horiz={}, overdraw={}, caveCulling={})",
               new Object[]{
                  s.chunkRenderDistance(),
                  s.maxHorizontalResolution(),
                  s.verticalQuality(),
                  s.horizontalQuality(),
                  s.overdrawPreventionRadius(),
                  s.caveCulling()
               }
            );
         return true;
      } catch (Throwable t) {
         ResolutionScaler.LOGGER.warn("Не удалось применить настройки Distant Horizons", t);
         return true;
      }
   }

   /**
    * DISTANT HORIZONS DITHERS ITS OWN LODs, AND THAT DITHER IS THE ONE THING A
    * TEMPORAL UPSCALER CANNOT DIGEST. Read out of DH 3.3.0's own shader,
    * {@code assets/distanthorizons/shaders/terrain/blaze/frag.fsh}:
    *
    * <pre>
    * float worldNoise = bayerMatrix4x4(gl_FragCoord.xy) + 0.001;
    * float fadeStep = smoothstep(uClipDistance, uClipDistance * 1.5, viewDist);
    * if (fadeStep &lt;= worldNoise) { discard; }
    * </pre>
    *
    * <p>In the band where LODs hand over to vanilla chunks, DH throws away
    * fragments on a 4x4 Bayer pattern keyed on {@code gl_FragCoord} -- its own
    * comment says the fragment coordinate is used "since it is stable". STABLE
    * IS EXACTLY THE PROBLEM. The pattern is nailed to the SCREEN, so it does not
    * move with the world, it does not move with our jitter, and no amount of
    * temporal accumulation averages it out: a still camera sees the same sixteen
    * pixels on and off forever.
    *
    * <p>WHAT IT COSTS US, and it is two things rather than one:
    *
    * <ul>
    *   <li>the accumulator's clip box is built from the neighbourhood, and a
    *       stipple at full contrast makes that box as wide as the stipple. A
    *       converged history then always fits inside it and is never trusted, so
    *       the LOD band never resolves -- it is the one region of the screen that
    *       genuinely is "just a lower resolution".</li>
    *   <li>MCAS suppresses sharpening where it detects NOISE (see
    *       {@code noiseLow}/{@code noiseHigh} in mcas.fsh), and a Bayer stipple is
    *       the purest noise signal on the screen. So the sharpener switches itself
    *       off over exactly the region that needed it most.</li>
    * </ul>
    *
    * <p>One cause, both halves of the 2026-09-20 report: "лоды довольно мыльные".
    *
    * <p>WHY THIS IS AN API OVERRIDE AND NOT A WRITE. {@code setApiValue} is the
    * same door the public API uses for every other value here: it layers over the
    * player's setting without touching their config FILE, it is reverted by
    * passing {@code null}, and {@code getAllowApiOverride} lets DH refuse. So the
    * player's own Distant Horizons settings are never edited -- switch the mod's
    * option off, or the upscaler off, and DH is back to its own value on the next
    * tick.
    *
    * <p>WHY REFLECTION INTO AN INTERNAL CLASS IS ACCEPTABLE HERE. There is no
    * alternative: the setting is absent from {@code IDhApiGraphicsConfig}, and
    * the nearest public lever -- {@code overdrawPreventionRadius} -- cannot do
    * it. Setting that to zero leaves the shader evaluating
    * {@code smoothstep(0, 0, viewDist)}, which GLSL leaves UNDEFINED for
    * {@code edge0 >= edge1}; DH guards its other branch with
    * {@code uClipDistance > 0.0} and does not guard this one. A driver-dependent
    * answer is not a fix.
    *
    * <p>Every failure path here is silent and harmless: an older DH without the
    * field, a renamed class, a refused override. The LODs then look exactly as
    * they did before.
    *
    * @param ditherFade what DH should use, or {@code null} to hand the setting
    *                   back to the player
    * @return true when the question is settled (applied, refused or absent) and
    *         the caller should stop retrying
    */
   static boolean trySetDitherFade(Boolean ditherFade) {
      if (!ditherInitialized) {
         ditherInitialized = true;

         try {
            Class<?> quality = Class.forName(CONFIG_QUALITY);
            Object entry = quality.getField("ditherDhFade").get(null);
            if (entry == null) {
               return true;
            }

            boolean allowed = (Boolean)entry.getClass().getMethod("getAllowApiOverride").invoke(entry);
            if (!allowed) {
               ResolutionScaler.LOGGER.info("ResolutionScaler: DH запрещает API менять ditherDhFade — дизеринг лодов остаётся");
               return true;
            }

            ditherSetApiValue = entry.getClass().getMethod("setApiValue", Object.class);
            ditherEntry = entry;
         } catch (ClassNotFoundException | NoSuchFieldException t) {
            // A DH old enough not to have the setting, or new enough to have
            // moved it. Either way there is nothing to switch off.
            ResolutionScaler.LOGGER.info("ResolutionScaler: в этой версии Distant Horizons нет ditherDhFade — пропускаем");
            return true;
         } catch (Throwable t) {
            ResolutionScaler.LOGGER.warn("ResolutionScaler: не удалось добраться до ditherDhFade в Distant Horizons", t);
            return true;
         }
      }

      if (ditherEntry == null) {
         return true;
      }

      try {
         ditherSetApiValue.invoke(ditherEntry, ditherFade);
         ResolutionScaler.LOGGER
            .info(
               "ResolutionScaler: дизеринг лодов DH {}",
               ditherFade == null ? "возвращён игроку" : (ditherFade ? "включён" : "ВЫКЛЮЧЕН (сетка 4x4 по gl_FragCoord не усредняется накопителем)")
            );
         return true;
      } catch (Throwable t) {
         ResolutionScaler.LOGGER.warn("ResolutionScaler: не удалось переключить ditherDhFade", t);
         ditherEntry = null;
         return true;
      }
   }

   private static void setValue(Object graphics, String getterName, Object value) throws Exception {
      Object configValue = graphicsConfigClass.getMethod(getterName).invoke(graphics);
      if (configValue != null) {
         boolean canOverride = (Boolean)canOverrideMethod.invoke(configValue);
         if (!canOverride) {
            ResolutionScaler.LOGGER.info("ResolutionScaler: настройка DH '{}' заблокирована для API — пропускаем", getterName);
         } else {
            setValueMethod.invoke(configValue, value);
         }
      }
   }

   @SuppressWarnings({"unchecked", "rawtypes"})
   private static Object resolveEnum(String className, String constant) throws Exception {
      Class<? extends Enum> cls = (Class<? extends Enum>) Class.forName(className);
      return Enum.valueOf(cls, constant);
   }
}
