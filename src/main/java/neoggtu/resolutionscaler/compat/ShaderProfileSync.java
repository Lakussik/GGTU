package neoggtu.resolutionscaler.compat;

import neoggtu.resolutionscaler.ResolutionScaler;
import neoggtu.resolutionscaler.ResolutionScalerConfig;
import neoggtu.resolutionscaler.hardware.HardwareDetector;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

public final class ShaderProfileSync {
   private static final String[] SUPPORTED_PACK_KEYWORDS = new String[]{"complementary", "bsl", "photon", "solas", "insanity", "bliss"};

   /**
    * Whether the loaded pack is one this mod has actually been checked against.
    * Anything else still renders, but its motion vectors and its own temporal
    * passes are unknown, which is exactly what the temporal upsampler depends
    * on -- hence the warning rather than a silent downgrade.
    */
   public static boolean isCurrentPackSupported() {
      String packFileName = IrisCompat.getCurrentShaderPackName();
      if (packFileName == null) {
         return true;
      }

      String lowerName = packFileName.toLowerCase(Locale.ROOT);

      for (String keyword : SUPPORTED_PACK_KEYWORDS) {
         if (lowerName.contains(keyword)) {
            return true;
         }
      }

      return false;
   }
   /**
    * Any shader option whose NAME looks like an anti-aliasing switch. Matched
    * against the option names the pack itself declares in its screen layouts,
    * rather than against a fixed list, because every pack spells these
    * differently (TAA, TAA_ENABLED, FXAA, ANTIALIASING, AA_ENABLED...).
    *
    * <p>TAAU is included on purpose: a pack doing its own temporal upsampling is
    * doing this mod's job a second time, on an image this mod already resolved.
    *
    * <p>ANCHORED AT BOTH ENDS, and that matters. A substring match (the first
    * version of this) also swallowed Complementary's TAA_SMOOTHING,
    * TAA_MOVEMENT_IMPROVEMENT_FILTER and FXAA_STRENGTH -- sliders, not switches.
    * Writing "false" into a slider is not a no-op from the pack's point of view.
    *
    * <p>The cost of anchoring is real and is accepted deliberately: a pack whose
    * master switch IS an enum (Complementary's TAA_MODE) is handled through
    * {@link #enumOffValue}, but one whose enum has non-numeric value names is
    * not touched at all, because the name of its "off" value is arbitrary and
    * guessing it would mean writing a value the pack never defined. Those packs
    * need the switch flipped by hand, and the log says which options were and
    * were not handled.
    *
    * <p>=========== _JITTER IS IN THIS LIST, AND IT COST A ROUND ===========
    *
    * <p>It was excluded on purpose once, reasoned as "a sub-setting of a feature
    * rather than the feature". THAT REASONING IS FALSE for Complementary, and
    * the pack's own source says so: {@code lib/common.glsl} declares
    * {@code #define TAA_JITTER 1 //[0 1 2 3]} and {@code lib/antialiasing/jitter.glsl}
    * guards the offset with {@code #if TAA_JITTER > 0} -- not with TAA, and not
    * with TAA_MODE. So turning the pack's anti-aliasing off left it STILL
    * displacing {@code gl_Position.xy} in every gbuffer program, with an
    * eight-point Chocapic table indexed by {@code framemod8}.
    *
    * <p>Why that is worse than an extra filter: this mod tells the accumulator
    * the sub-pixel offset the world was rendered at, and every weight, every
    * reprojection and MEASU's compensation are built on it. A second offset
    * nobody here knows about means the resolve is placed at the wrong sub-pixel
    * position every single frame -- the new information the jitter exists to
    * bring in lands somewhere else, and the result reads exactly like
    * accumulation with no jitter at all. Found in game 2026-08-28 as "the mod
    * does not turn the jitter off in Complementary" and confirmed in the pack.
    *
    * <p>The match stays ANCHORED to an anti-aliasing family, which is what keeps
    * it honest: Bliss declares {@code DOF_JITTER_FOCUS}, a depth-of-field focus
    * distance in the hundreds, and a bare "contains JITTER" rule would have
    * written 0 into it. Checked across the installed packs -- Complementary is
    * the only one with an AA-family jitter option; BSL, Solas, Photon and Kappa
    * have none, and Bliss guards its jitter with plain {@code #define TAA},
    * which the boolean path already switches off.
    */
   private static final Pattern AA_OPTION = Pattern.compile(
      "(?i)^(TAA|TAAU|FXAA|SMAA|MSAA|ANTI_?ALIAS(ING)?)(_(ENABLED|DEFINE|ON|UPSCALING|MODE|JITTER))?$"
   );
   /**
    * Suffixes that are gated INDEPENDENTLY of their family's master switch, and
    * therefore have to be written even when that master switch exists.
    *
    * <p>Everywhere else the family rule holds: one switch per family, its
    * sub-settings left alone because turning the master off already covers them.
    * {@code _JITTER} is the measured exception -- see the note on AA_OPTION.
    * Complementary has BOTH a boolean TAA and TAA_JITTER, so the family rule
    * skipped the jitter entirely, which is precisely how the pack went on
    * jittering with its anti-aliasing switched off.
    */
   private static final Pattern AA_INDEPENDENT_SUFFIX = Pattern.compile("(?i)^_JITTER$");
   /**
    * Suffixes that mark a plain on/off switch. A family that has one of these is
    * handled by writing {@code false} and its {@code _MODE} sibling is left
    * alone; a family that has ONLY a {@code _MODE} is an enum master switch and
    * goes through {@link #enumOffValue}.
    *
    * <p>Complementary Reimagined is the case that forced this: its only
    * anti-aliasing switch is {@code TAA_MODE}, declared in lib/common.glsl as
    * {@code #define TAA_MODE 1 //[0 1]} and tested with {@code #if TAA_MODE >= 1},
    * so it was previously skipped entirely and the pack kept running its own TAA
    * underneath this mod's. BSL, by contrast, has both TAA (boolean) and TAA_MODE
    * (a sub-setting) -- writing to the latter there would change a player setting
    * for no reason.
    */
   private static final Pattern AA_BOOLEAN_SUFFIX = Pattern.compile("(?i)^(|_ENABLED|_DEFINE|_ON|_UPSCALING)$");
   /** {@code #define NAME value //[v1 v2 v3]} -- how packs declare an enum's allowed values. */
   private static final Pattern DEFINE_WITH_VALUES = Pattern.compile(
      "#define\\s+([A-Za-z0-9_]+)\\s+([^\\s/]+)\\s*//\\s*\\[([^\\]]*)\\]"
   );
   /**
    * THE PACK'S DEFAULTS, the three ways an option is declared: a value
    * ({@code #define SHADOW_QUALITY 2 //[...]}), a switch ({@code #define AURORA}
    * on, {@code //#define AURORA} off) and a const ({@code const float
    * shadowDistance = 192.0;}). Line-anchored, so a define in the middle of code
    * is not mistaken for an option. See {@link #scanOptionDefaults} for why.
    */
   private static final Pattern DEFAULT_VALUE = Pattern.compile(
      "(?m)^[ \\t]*#define[ \\t]+([A-Za-z0-9_]+)[ \\t]+([^\\s/]+)[ \\t]*(//.*)?$"
   );
   private static final Pattern DEFAULT_SWITCH = Pattern.compile(
      "(?m)^[ \\t]*(//)?[ \\t]*#define[ \\t]+([A-Za-z0-9_]+)[ \\t]*(//.*)?$"
   );
   private static final Pattern DEFAULT_CONST = Pattern.compile(
      "(?m)^[ \\t]*const[ \\t]+(?:int|float|bool)[ \\t]+([A-Za-z0-9_]+)[ \\t]*=[ \\t]*([^;\\s]+)[ \\t]*;[ \\t]*(//.*)?$"
   );
   /** Cap on the GLSL scanned looking for those declarations. Some packs are 50 MB. */
   private static final long ENUM_SCAN_BYTE_BUDGET = 8L * 1024L * 1024L;
   /**
    * Names to force off even when the pack does not list them in a screen
    * layout -- some packs declare the define in GLSL only. Iris ignores an
    * override for an option that does not exist, so a miss costs nothing.
    */
   private static final String[] AA_FALLBACK_NAMES = new String[]{"TAA", "TAA_ENABLED", "FXAA", "FXAA_ENABLED", "SMAA", "ANTIALIASING", "ANTI_ALIASING", "AA_ENABLED"};
   /** Marks "the player had no override for this option at all". */
   public static final String ABSENT = " absent";
   private static String lastPackChecked;
   /**
    * What to tell the player about the last announced sync, held until there is
    * a player to tell: the settings screen can be saved from the title screen,
    * and a chat line sent with nobody in a world is simply lost.
    */
   private static Component pendingNotice;

   private ShaderProfileSync() {
   }

   /**
    * Say the held message, if there is one and somebody to say it to. Called
    * every client tick; one null check when there is nothing to say.
    */
   public static void flushNotice(Minecraft mc) {
      if (pendingNotice == null || mc == null || mc.player == null) {
         return;
      }

      Component notice = pendingNotice;
      pendingNotice = null;
      VersionCompat.sendChat(mc.player, notice);
   }

   /** "ComplementaryReimagined_r5.4.zip" reads as "ComplementaryReimagined_r5.4" in chat. */
   private static String packDisplayName(String packFileName) {
      return packFileName.toLowerCase(Locale.ROOT).endsWith(".zip") ? packFileName.substring(0, packFileName.length() - 4) : packFileName;
   }

   /**
    * Turns the shaderpack's own anti-aliasing off, because it runs AFTER this
    * mod's upscale and undoes it: a pack-side TAA re-blends the frame this
    * accumulator just resolved, and a pack-side FXAA is a low-pass filter
    * applied to exactly the high-frequency detail the accumulation spent
    * frames recovering.
    *
    * <p>Cheap to call repeatedly -- it does nothing until the loaded pack
    * changes. Called from the client tick rather than from rendering, since it
    * ends in a shaderpack reload.
    *
    * <p>Only boolean options can be handled: the override is written as
    * {@code false}. A pack that exposes anti-aliasing as an ENUM (AA_TYPE =
    * TAA/FXAA/OFF) cannot be switched off this way, because the name of its
    * "off" value is arbitrary. Everything touched is logged so a pack that did
    * not respond can be spotted in the log instead of being guessed at.
    */
   public static void ensureAntiAliasingDisabled() {
      if (!IrisCompat.isIrisLoaded()) {
         return;
      }

      String packFileName = IrisCompat.getCurrentShaderPackName();
      if (packFileName == null) {
         return;
      }

      // The pack's anti-aliasing is only in this mod's way while this mod is
      // actually upscaling. With the upscaler switched off there is nothing to
      // protect and the player is left with no anti-aliasing at all, which is
      // strictly worse than what they had before installing this -- so the
      // previous values go back.
      ResolutionScalerConfig config = ResolutionScalerConfig.get();
      boolean wantDisabled = config.isDisableShaderAntiAliasing() && config.isUpscalingEnabled();
      String stateKey = packFileName + "|" + wantDisabled;
      if (stateKey.equals(lastPackChecked)) {
         return;
      }

      lastPackChecked = stateKey;
      Path shaderpacksDir = IrisCompat.getShaderpacksDirectory();
      if (shaderpacksDir == null) {
         return;
      }

      Path packRoot = shaderpacksDir.resolve(packFileName);
      Path overrideFile = shaderpacksDir.resolve(packFileName + ".txt");

      if (!wantDisabled) {
         restoreAntiAliasing(packFileName, overrideFile);
         return;
      }

      try {
         Map<String, String> offValues = aaOffValues(packRoot);
         Set<String> names = offValues.keySet();
         Properties overrides = new Properties();
         if (Files.exists(overrideFile)) {
            try (Reader reader = Files.newBufferedReader(overrideFile, StandardCharsets.UTF_8)) {
               overrides.load(reader);
            } catch (IOException e) {
               ResolutionScaler.LOGGER.warn("Не удалось прочитать текущий оверрайд пака " + overrideFile, e);
            }
         }

         // The backup is taken BEFORE the first write and never overwritten
         // afterwards, so a restore always returns the player's own settings
         // rather than a previous run's "false". ABSENT marks an option the
         // player had never set, which must be removed on restore, not set to
         // some invented default.
         Map<String, String> backup = config.getShaderAaBackup(packFileName);
         boolean firstTime = backup == null;
         if (firstTime) {
            backup = new HashMap<>();
         }

         boolean changed = false;
         boolean backupGrew = false;

         for (Map.Entry<String, String> option : offValues.entrySet()) {
            String name = option.getKey();
            String off = option.getValue();
            // PER OPTION, NOT ONCE PER PACK. Backing up only on the first run
            // was right while the option set was fixed, but this mod has since
            // learned to switch off options it used to miss -- TAA_JITTER,
            // TAA_MODE -- and for a pack that already had a backup those
            // arrived with nothing recorded for them, so a restore would have
            // left the mod's own value behind and called it the player's.
            // Recording an option the first time it is touched is the same rule
            // as before, applied at the right granularity.
            if (!backup.containsKey(name)) {
               String previous = overrides.getProperty(name);
               backup.put(name, previous == null ? ABSENT : previous);
               backupGrew = true;
            }

            if (!off.equals(overrides.getProperty(name))) {
               overrides.setProperty(name, off);
               changed = true;
            }
         }

         if (firstTime || backupGrew) {
            config.putShaderAaBackup(packFileName, backup);
            config.save();
         }

         if (!changed) {
            ResolutionScaler.LOGGER.info("ResolutionScaler: сглаживание пака {} уже отключено", packFileName);
            return;
         }

         try (Writer writer = Files.newBufferedWriter(overrideFile, StandardCharsets.UTF_8)) {
            overrides.store(writer, "ResolutionScaler: собственное сглаживание шейдерпака отключено");
         }

         ResolutionScaler.LOGGER.info("ResolutionScaler: у пака {} отключено сглаживание: {}", packFileName, offValues);
         IrisCompat.reloadShaderpack();
      } catch (IOException e) {
         ResolutionScaler.LOGGER.warn("Не удалось отключить сглаживание шейдерпака " + packFileName, e);
      }
   }

   /**
    * Every anti-aliasing option this pack declares, mapped to the value that
    * turns it off.
    *
    * <p>Options are grouped into families (TAA, FXAA, SMAA, ...) because a pack
    * usually exposes one master switch per family plus sub-settings. If the
    * family has a plain on/off switch, that is the one written, and its
    * {@code _MODE} sibling is left untouched -- BSL has both, and its TAA_MODE
    * chooses between TAA flavours rather than switching TAA off. If the family
    * has only a {@code _MODE}, that IS the master switch and the value is read
    * out of the pack's own declaration.
    */
   private static Map<String, String> aaOffValues(Path packRoot) throws IOException {
      Set<String> declared = new LinkedHashSet<>();
      String propertiesText = readShadersProperties(packRoot);
      if (propertiesText != null) {
         Properties packProperties = new Properties();
         packProperties.load(new StringReader(propertiesText));

         for (String key : packProperties.stringPropertyNames()) {
            if (key.toLowerCase(Locale.ROOT).startsWith("screen")) {
               String value = packProperties.getProperty(key);
               if (value != null) {
                  for (String token : value.trim().split("\\s+")) {
                     // Screen layouts also carry links to nested screens
                     // ([NAME]), blank slots (<empty>) and profile pickers;
                     // none of those are options.
                     if (!token.isEmpty() && !token.startsWith("[") && !token.startsWith("<") && AA_OPTION.matcher(token).matches()) {
                        declared.add(token);
                     }
                  }
               }
            }
         }
      }

      // WHICH FAMILIES REALLY HAVE A MASTER SWITCH -- ANSWERED BEFORE THE
      // GUESSES ARE ADDED, and that ordering is the fix for a rule that was
      // silently disabling itself.
      //
      // The family rule exists so that a pack with both TAA and TAA_MODE gets
      // only its boolean written, TAA_MODE being a choice of flavour there. But
      // it was being decided over the list WITH the fallback names already in
      // it, and that list always contains a bare "TAA" -- a guess, not something
      // the pack declared. So every pack looked like it had a boolean TAA
      // switch, and every _MODE was skipped as a sub-setting of it. Complementary
      // is exactly the pack this was written for: it declares TAA_MODE and no
      // boolean TAA at all, and the phantom switch meant its master AA option
      // was never touched -- the opposite of what the comment on
      // AA_BOOLEAN_SUFFIX promised. Only what the pack DECLARES may decide this.
      Set<String> familiesWithSwitch = new HashSet<>();
      for (String name : declared) {
         if (AA_BOOLEAN_SUFFIX.matcher(suffixOf(name)).matches()) {
            familiesWithSwitch.add(familyOf(name));
         }
      }

      // Names a pack may define in GLSL only, without ever putting them on a
      // settings screen. Iris ignores an override for an option that does not
      // exist, so a miss costs nothing.
      Collections.addAll(declared, AA_FALLBACK_NAMES);

      Map<String, String> enumValues = null;
      Map<String, String> offValues = new LinkedHashMap<>();
      for (String name : declared) {
         boolean isMode = !AA_BOOLEAN_SUFFIX.matcher(suffixOf(name)).matches();
         if (!isMode) {
            offValues.put(name, "false");
            continue;
         }

         // The family rule -- "the master switch covers its sub-settings" --
         // does not apply to an option the pack guards on its own. See
         // AA_INDEPENDENT_SUFFIX.
         if (familiesWithSwitch.contains(familyOf(name)) && !AA_INDEPENDENT_SUFFIX.matcher(suffixOf(name)).matches()) {
            continue;
         }

         if (enumValues == null) {
            enumValues = scanDefineValues(packRoot);
         }

         // A name this pack never declares is not a failure -- most of the
         // fallback list is absent from any given pack -- so it must not be
         // logged as one. Only a declaration this code cannot read is worth
         // reporting.
         String declaredValues = enumValues.get(name);
         if (declaredValues == null) {
            continue;
         }

         String off = enumOffValue(declaredValues);
         if (off != null) {
            offValues.put(name, off);
         } else {
            ResolutionScaler.LOGGER
               .info("ResolutionScaler: опция {} — список без числовых значений, выключить её автоматически нельзя", name);
         }
      }

      return offValues;
   }

   private static String familyOf(String name) {
      String upper = name.toUpperCase(Locale.ROOT).replace("_", "");
      if (upper.startsWith("TAAU")) {
         return "TAAU";
      }
      if (upper.startsWith("TAA")) {
         return "TAA";
      }
      if (upper.startsWith("FXAA")) {
         return "FXAA";
      }
      if (upper.startsWith("SMAA")) {
         return "SMAA";
      }
      if (upper.startsWith("MSAA")) {
         return "MSAA";
      }

      return "AA";
   }

   private static String suffixOf(String name) {
      int underscore = name.indexOf(95);
      // ANTI_ALIASING and TAA_UPSCALING are single names, not name + suffix, so
      // only a suffix the pattern knows about counts as one.
      if (underscore < 0) {
         return "";
      }

      String tail = name.substring(underscore).toUpperCase(Locale.ROOT);
      // A tail the patterns do not know about is not a suffix at all --
      // ANTI_ALIASING and TAA_UPSCALING are single names. _JITTER has to be
      // listed here as well, or it collapses to "" and reads as a BOOLEAN,
      // which would write "false" into a //[0 1 2 3] enum.
      boolean known = AA_BOOLEAN_SUFFIX.matcher(tail).matches()
         || "_MODE".equals(tail)
         || AA_INDEPENDENT_SUFFIX.matcher(tail).matches();
      return known ? tail : "";
   }

   /**
    * The smallest value of a numeric enum, which is the "off" end by convention
    * in every OptiFine-style pack: they are written as {@code //[0 1]} or
    * {@code //[0 1 2 3]} with 0 meaning none. Returns null for a list that is not
    * numeric -- guessing the name of an off value there would mean writing
    * something the pack never defined.
    */
   private static String enumOffValue(String values) {
      if (values == null) {
         return null;
      }

      String best = null;
      double bestNumber = Double.MAX_VALUE;

      for (String token : values.trim().split("\\s+")) {
         if (!token.isEmpty()) {
            double number;
            try {
               number = Double.parseDouble(token);
            } catch (NumberFormatException e) {
               return null;
            }

            if (number < bestNumber) {
               bestNumber = number;
               best = token;
            }
         }
      }

      return best;
   }

   /** Reads the pack's GLSL looking for {@code #define NAME v //[...]} declarations. */
   private static Map<String, String> scanDefineValues(Path packRoot) {
      Map<String, String> found = new HashMap<>();
      scanGlsl(packRoot, text -> collectDefines(text, found));
      return found;
   }

   /**
    * WHAT THE PACK DOES WHEN ITS OPTIONS FILE SAYS NOTHING -- 2026-10-01.
    *
    * <p>Iris keeps only the options that DIFFER from the pack's defaults in the
    * {@code <pack>.txt} file and drops the rest when it reloads. So a profile
    * made of default values -- Complementary's HIGH is exactly that -- is gone
    * from the file a second after it is written, and comparing the profile to
    * the file alone saw "not applied" on every save of the settings screen:
    * the file was rewritten and Iris reloaded every time, a pause for a
    * change that changed nothing, and no word in chat (found 2026-10-01 in the
    * 1.21.11 log, six "applied HIGH" in five minutes and no chat line). A key
    * missing from the file is therefore compared with its default from here.
    *
    * <p>A declaration with an allowed-values list wins over one without:
    * Complementary also redefines COLORED_LIGHTING 0 inside an #if, and only
    * the listed one is the option. Otherwise the first found is kept.
    */
   private static Map<String, String> scanOptionDefaults(Path packRoot) {
      Map<String, String> found = new HashMap<>();
      Set<String> listed = new HashSet<>();
      scanGlsl(packRoot, text -> {
         var value = DEFAULT_VALUE.matcher(text);
         while (value.find()) {
            putDefault(found, listed, value.group(1), value.group(2), value.group(3));
         }

         var flag = DEFAULT_SWITCH.matcher(text);
         while (flag.find()) {
            putDefault(found, listed, flag.group(2), flag.group(1) == null ? "true" : "false", flag.group(3));
         }

         var constant = DEFAULT_CONST.matcher(text);
         while (constant.find()) {
            putDefault(found, listed, constant.group(1), constant.group(2), constant.group(3));
         }
      });
      return found;
   }

   private static void putDefault(Map<String, String> found, Set<String> listed, String name, String value, String comment) {
      boolean hasList = comment != null && comment.contains("[");
      if (!found.containsKey(name) || hasList && !listed.contains(name)) {
         found.put(name, value);
         if (hasList) {
            listed.add(name);
         }
      }
   }

   /** "192" and "192.0" are the same shadow distance. */
   private static boolean sameOptionValue(String wanted, String current) {
      if (current == null) {
         return false;
      }

      if (wanted.equals(current)) {
         return true;
      }

      try {
         return Double.parseDouble(wanted) == Double.parseDouble(current);
      } catch (NumberFormatException e) {
         return false;
      }
   }

   /** Feeds every .glsl of the pack, folder or zip, to {@code sink}, up to the byte budget. */
   private static void scanGlsl(Path packRoot, java.util.function.Consumer<String> sink) {
      try {
         if (Files.isDirectory(packRoot)) {
            Path shaders = packRoot.resolve("shaders");
            if (Files.isDirectory(shaders)) {
               long[] budget = new long[]{ENUM_SCAN_BYTE_BUDGET};

               try (java.util.stream.Stream<Path> walk = Files.walk(shaders)) {
                  for (Path file : walk.filter(Files::isRegularFile).toList()) {
                     if (budget[0] <= 0L) {
                        break;
                     }

                     if (file.getFileName().toString().endsWith(".glsl")) {
                        budget[0] -= Files.size(file);
                        sink.accept(Files.readString(file, StandardCharsets.UTF_8));
                     }
                  }
               }
            }
         } else if (Files.isRegularFile(packRoot)) {
            try (ZipFile zip = new ZipFile(packRoot.toFile())) {
               long budget = ENUM_SCAN_BYTE_BUDGET;
               var entries = zip.entries();

               while (entries.hasMoreElements() && budget > 0L) {
                  ZipEntry entry = entries.nextElement();
                  if (!entry.isDirectory() && entry.getName().endsWith(".glsl")) {
                     budget -= Math.max(0L, entry.getSize());

                     try (InputStream in = zip.getInputStream(entry)) {
                        sink.accept(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                     }
                  }
               }
            }
         }
      } catch (IOException e) {
         ResolutionScaler.LOGGER.warn("Не удалось просканировать GLSL пака " + packRoot, e);
      }
   }

   private static void collectDefines(String text, Map<String, String> out) {
      var matcher = DEFINE_WITH_VALUES.matcher(text);

      while (matcher.find()) {
         out.putIfAbsent(matcher.group(1), matcher.group(3));
      }
   }

   /** Puts back exactly what the player had before this mod touched the pack. */
   private static void restoreAntiAliasing(String packFileName, Path overrideFile) {
      ResolutionScalerConfig config = ResolutionScalerConfig.get();
      Map<String, String> backup = config.getShaderAaBackup(packFileName);
      if (backup == null || backup.isEmpty()) {
         return;
      }

      try {
         Properties overrides = new Properties();
         if (Files.exists(overrideFile)) {
            try (Reader reader = Files.newBufferedReader(overrideFile, StandardCharsets.UTF_8)) {
               overrides.load(reader);
            }
         }

         for (Map.Entry<String, String> entry : backup.entrySet()) {
            if (ABSENT.equals(entry.getValue())) {
               overrides.remove(entry.getKey());
            } else {
               overrides.setProperty(entry.getKey(), entry.getValue());
            }
         }

         try (Writer writer = Files.newBufferedWriter(overrideFile, StandardCharsets.UTF_8)) {
            overrides.store(writer, "ResolutionScaler: сглаживание шейдерпака возвращено");
         }

         config.removeShaderAaBackup(packFileName);
         config.save();
         ResolutionScaler.LOGGER.info("ResolutionScaler: паку {} возвращено собственное сглаживание: {}", packFileName, backup.keySet());
         IrisCompat.reloadShaderpack();
      } catch (IOException e) {
         ResolutionScaler.LOGGER.warn("Не удалось вернуть сглаживание шейдерпака " + packFileName, e);
      }
   }

   /**
    * Put the loaded pack on the quality profile of THIS VIDEO CARD.
    *
    * <p>=====================================================================
    * THE CARD PICKS THE PROFILE, NOT THE PRESET -- 2026-09-28
    * =====================================================================
    *
    * <p>It used to follow the upscaling preset (Quality HIGH, Balanced MEDIUM,
    * Performance LOW). Asked for on 2026-09-28: the preset is how far the
    * picture is scaled, the pack's profile is how much the card can shade, and
    * tying them made a strong card on the Performance preset run the pack on LOW
    * for no reason. The profile now comes from {@link HardwareDetector} -- the
    * same GPU categories that pick the render scale on first launch -- and
    * changing the preset no longer touches the pack.

    *
    * <p>=====================================================================
    * TWO GATES AND A SENTENCE -- 2026-09-25
    * =====================================================================
    *
    * <p>OFF WHEN THE PLAYER SAYS SO: {@link ResolutionScalerConfig#isShaderPresetSync()}.
    * Checked here rather than at the callers, because there are three of them
    * (the settings screen, the upscaler hotkeys, first-launch detection) and a
    * switch that one of them forgets is a switch that does not work.
    *
    * <p>OFF WHILE THE UPSCALER IS: the preset is an upscaling preset, and with
    * upscaling switched off it describes nothing on screen -- so rewriting the
    * pack's settings for it was a change the player could not attribute to
    * anything they had turned on. Switching upscaling ON is therefore one of the
    * moments this runs, and it is the moment the player is told about it.
    *
    * <p>AND NO RELOAD FOR NOTHING. Every save of the settings screen used to
    * rewrite the pack's options file and reload Iris -- a second-long pause --
    * even when the only thing changed was the sharpness slider and the profile
    * was already in place. The file is now written only if a value differs.
    *
    * @param announce the player just did something that caused this sync --
    *                 switched upscaling or this sync on -- so they
    *                 are told in chat what happened to their shaderpack, and
    *                 where the switch is if they would rather tune it by hand.
    */
   public static void syncToGpu(boolean announce) {
      ResolutionScalerConfig syncConfig = ResolutionScalerConfig.get();
      if (!syncConfig.isShaderPresetSync() || !syncConfig.isUpscalingEnabled()) {
         return;
      }

      if (IrisCompat.isIrisLoaded()) {
         String packFileName = IrisCompat.getCurrentShaderPackName();
         if (packFileName != null) {
            String lowerName = packFileName.toLowerCase(Locale.ROOT);
            boolean supported = false;

            for (String keyword : SUPPORTED_PACK_KEYWORDS) {
               if (lowerName.contains(keyword)) {
                  supported = true;
                  break;
               }
            }

            if (supported) {
               Path shaderpacksDir = IrisCompat.getShaderpacksDirectory();
               if (shaderpacksDir != null) {
                  Path packRoot = shaderpacksDir.resolve(packFileName);
                  Path overrideFile = shaderpacksDir.resolve(packFileName + ".txt");

                  String targetProfile = HardwareDetector.shaderProfileForGpu();
                  String gpu = HardwareDetector.gpuLabel();
                  if (targetProfile == null) {
                     return;
                  }

                  try {
                     String propertiesText = readShadersProperties(packRoot);
                     if (propertiesText == null) {
                        ResolutionScaler.LOGGER.warn("ResolutionScaler: не удалось найти shaders.properties в паке {}", packFileName);
                        return;
                     }

                     Properties packProperties = new Properties();
                     packProperties.load(new StringReader(propertiesText));
                     Map<String, String> resolved = new HashMap<>();
                     if (!resolveProfile(targetProfile, packProperties, resolved, new HashSet<>())) {
                        ResolutionScaler.LOGGER
                           .info(
                              "ResolutionScaler: у пака {} нет профиля {} — подбор под видеокарту {} пропущен",
                              new Object[]{packFileName, targetProfile, gpu}
                           );
                        return;
                     }

                     Properties overrides = new Properties();
                     if (Files.exists(overrideFile)) {
                        try (Reader reader = Files.newBufferedReader(overrideFile, StandardCharsets.UTF_8)) {
                           overrides.load(reader);
                        } catch (IOException e) {
                           ResolutionScaler.LOGGER.warn("Не удалось прочитать текущий оверрайд пака " + overrideFile, e);
                        }
                     }

                     // A PROFILE CAN CONTAIN ANTI-ALIASING, AND THIS IS WHERE IT
                     // USED TO SWITCH IT BACK ON.
                     //
                     // BSL declares `profile.HIGH = ... TAA`, so applying HIGH
                     // for the quality preset wrote TAA=true straight over the
                     // TAA=false this mod had put there -- and since the
                     // anti-aliasing pass only re-checks when the loaded PACK
                     // changes, nothing ever put it back. The result was BSL
                     // silently running its own TAA on top of this mod's
                     // accumulator: two temporal filters in series, reported as
                     // "BSL is much blurrier than Solas". Measured on the
                     // player's own shaderpacks folder on 2026-08-17: BSL's
                     // options file held FXAA=false and no TAA line at all,
                     // while Solas (whose profiles do not mention AA) held
                     // TAA=false as intended.
                     //
                     // Dropping those keys from the resolved profile leaves this
                     // mod's own overrides standing. The state key is cleared as
                     // well, so the next client tick re-verifies the file rather
                     // than trusting that this worked.
                     ResolutionScalerConfig config = ResolutionScalerConfig.get();
                     if (config.isDisableShaderAntiAliasing() && config.isUpscalingEnabled()) {
                        resolved.keySet().removeIf(name -> AA_OPTION.matcher(name).matches());
                     }

                     lastPackChecked = null;
                     // A key the file does not mention is at the pack's default
                     // -- Iris drops defaults from the file. See scanOptionDefaults.
                     // Scanned only if some key is missing, once per sync.
                     Map<String, String> defaults = null;
                     String differsOn = null;
                     for (Map.Entry<String, String> option : resolved.entrySet()) {
                        String current = overrides.getProperty(option.getKey());
                        if (current == null) {
                           if (defaults == null) {
                              defaults = scanOptionDefaults(packRoot);
                           }

                           current = defaults.get(option.getKey());
                           if (current == null) {
                              // Not an option of this pack at all: Photon's
                              // profiles name a GTAO it never declares. Iris
                              // ignores it and drops it from the file, so
                              // counting it would be "differs" forever. Still
                              // written below, as it always was.
                              continue;
                           }
                        }

                        if (!sameOptionValue(option.getValue(), current)) {
                           differsOn = option.getKey() + "=" + current + "->" + option.getValue();
                           break;
                        }
                     }

                     boolean differs = differsOn != null;
                     // SAID WHENEVER THE PACK IS ACTUALLY CHANGED, 2026-10-01 -- not
                     // only when the player has just switched the upscaler or this
                     // sync on. A save that puts the pack back on the card's
                     // profile after the player changed it in Iris rewrites their
                     // settings too, and that is exactly the change that needs the
                     // sentence naming the switch. With the defaults compared
                     // properly above, "differs" no longer fires on every save.
                     if (announce || differs) {
                        pendingNotice = Component.translatable(
                              "message.resolutionscaler.shaderPresetSynced",
                              packDisplayName(packFileName),
                              gpu == null ? "?" : gpu,
                              targetProfile
                           )
                           .withStyle(ChatFormatting.YELLOW);
                     }

                     if (!differs) {
                        ResolutionScaler.LOGGER
                           .info("ResolutionScaler: профиль {} шейдерпака {} под видеокарту {} уже применён", new Object[]{targetProfile, packFileName, gpu});
                        return;
                     }

                     overrides.putAll(resolved);

                     try (Writer writer = Files.newBufferedWriter(overrideFile, StandardCharsets.UTF_8)) {
                        overrides.store(writer, "ResolutionScaler: профиль " + targetProfile + " под видеокарту " + gpu);
                     }

                     ResolutionScaler.LOGGER
                        .info(
                           "ResolutionScaler: применён профиль {} шейдерпака {} под видеокарту {} (первое отличие: {})",
                           new Object[]{targetProfile, packFileName, gpu, differsOn}
                        );
                     IrisCompat.reloadShaderpack();
                  } catch (IOException e) {
                     ResolutionScaler.LOGGER.warn("Не удалось подобрать профиль шейдерпака под видеокарту: " + packFileName, e);
                  }
               }
            }
         }
      }
   }

   private static boolean resolveProfile(String name, Properties packProperties, Map<String, String> out, Set<String> visited) {
      String key = findProfileKey(packProperties, name);
      if (key != null && visited.add(key)) {
         String value = packProperties.getProperty(key);
         if (value != null && !value.isBlank()) {
            for (String token : value.trim().split("\\s+")) {
               if (!token.isEmpty() && !token.startsWith("!program.")) {
                  if (token.startsWith("profile.")) {
                     resolveProfile(token.substring("profile.".length()), packProperties, out, visited);
                  } else if (token.startsWith("!")) {
                     out.put(token.substring(1), "false");
                  } else if (token.contains("=")) {
                     int i = token.indexOf(61);
                     out.put(token.substring(0, i), token.substring(i + 1));
                  } else if (token.contains(":")) {
                     int i = token.indexOf(58);
                     out.put(token.substring(0, i), token.substring(i + 1));
                  } else {
                     out.put(token, "true");
                  }
               }
            }

            return true;
         } else {
            return true;
         }
      } else {
         return key != null;
      }
   }

   private static String findProfileKey(Properties packProperties, String name) {
      String wanted = "profile." + name;

      for (String key : packProperties.stringPropertyNames()) {
         if (key.equalsIgnoreCase(wanted)) {
            return key;
         }
      }

      return null;
   }

   private static String readShadersProperties(Path packRoot) throws IOException {
      if (Files.isDirectory(packRoot)) {
         Path file = packRoot.resolve("shaders").resolve("shaders.properties");
         return !Files.exists(file) ? null : Files.readString(file, StandardCharsets.UTF_8);
      }

      if (Files.isRegularFile(packRoot)) {
         try (ZipFile zip = new ZipFile(packRoot.toFile())) {
            ZipEntry entry = zip.getEntry("shaders/shaders.properties");
            if (entry == null) {
               return null;
            }

            try (InputStream in = zip.getInputStream(entry)) {
               return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
         }
      } else {
         return null;
      }
   }
}
