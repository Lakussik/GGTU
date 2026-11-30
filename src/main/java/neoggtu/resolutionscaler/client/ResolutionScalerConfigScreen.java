package neoggtu.resolutionscaler.client;

import neoggtu.resolutionscaler.ResolutionScalerConfig;
import neoggtu.resolutionscaler.compat.ShaderProfileSync;
import me.shedaniel.clothconfig2.api.AbstractConfigListEntry;
import me.shedaniel.clothconfig2.api.ConfigBuilder;
import me.shedaniel.clothconfig2.api.ConfigCategory;
import me.shedaniel.clothconfig2.api.ConfigEntryBuilder;
import me.shedaniel.clothconfig2.impl.builders.SubCategoryBuilder;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;

public final class ResolutionScalerConfigScreen {
   private ResolutionScalerConfigScreen() {
   }

   /**
    * The screen reads top to bottom as one decision at a time: switch the mod on,
    * then how it upscales, then the optional look, then frame generation with its
    * own settings under it, then the counter -- and everything that is a knob
    * rather than a choice folded away at the bottom.
    *
    * <p>=====================================================================
    * THE MEASURING INSTRUMENTS ARE GONE -- 2026-08-30
    * =====================================================================
    *
    * <p>Between 2026-08-24 and this cleanup, EVERY knob in the mod was on this
    * screen. That was right while the algorithm was being measured: a knob in
    * the config JSON means "quit, edit a file, relaunch, try to remember what
    * the last frame looked like", which is exactly how tuning turns into
    * guessing, and guessing in this project has cost days.
    *
    * <p>It is wrong for a release. Five sections here -- the diagnostic modes,
    * the resample kernel, the history trust, the classic path's internals and
    * the sharpener's thresholds -- were instruments for questions that are now
    * ANSWERED, and every one of their values ships at the number a measurement
    * put there. Leaving them would mean shipping a screen where most of what a
    * player can reach makes the picture worse, with no way to tell which.
    *
    * <p>The values themselves did not change: they are still fields on the
    * config, still validated, still what the shader receives. What is gone is
    * the UI, the diagnostic modes, and the shader branches behind them.
    *
    * <p>WHAT STAYS AND WHY: everything a player has a reason to move (scale,
    * sharpness, denoise, texture sharpness, the temporal path's trades) and the
    * frame-generation settings.
    *
    * <p>=====================================================================
    * AND THE SECOND PASS -- 2026-09-20, THE RELEASE
    * =====================================================================
    *
    * <p>Five more are gone, on the same rule applied twice as hard: a setting
    * earns its place by being a question the PLAYER can answer, not one the
    * author needed answered.
    *
    * <ul>
    *   <li>the diagnostic modes -- gone from the config and from the shaders,
    *       not merely hidden: their questions are answered, and the branches
    *       were costing every pixel of every frame;
    *   <li>the performance overlay -- still there, still working, JSON-only now.
    *       It is an instrument, and one line in a config file is the right price
    *       for an instrument;
    *   <li>the DH dither fix, the foreign-renderer jitter and "integrate with
    *       other mods" -- all three shipped ON, every report for weeks was taken
    *       with them ON, and each one exists to undo a defect the player cannot
    *       see the cause of. A switch for those is a way to break the picture by
    *       accident.
    * </ul>
    */
   public static Screen create(Screen parent) {
      ResolutionScalerConfig config = ResolutionScalerConfig.get();
      // What the player walks away from, so the save can tell "switched the
      // upscaler on" and "switched the sync on" -- the two things that change
      // the shaderpack -- from a save that only moved a slider.
      boolean upscalingBefore = config.isUpscalingEnabled();
      boolean syncBefore = config.isShaderPresetSync();
      ConfigBuilder builder = ConfigBuilder.create()
         .setParentScreen(parent)
         .setTitle(Component.translatable("text.resolutionscaler.title"))
         .setSavingRunnable(() -> {
            config.save();
            // Gated inside syncPreset by the shader-sync switch and by the
            // upscaler itself; see there. Said in chat only when this save is
            // what put the pack on a new profile.
            // The preset is not one of them any more: the video card picks the
            // pack's profile (2026-09-28, ShaderProfileSync#syncToGpu).
            boolean announce = config.isUpscalingEnabled() && (!upscalingBefore || !syncBefore);
            ShaderProfileSync.syncToGpu(announce);
         });
      ConfigCategory general = builder.getOrCreateCategory(Component.translatable("text.resolutionscaler.category.general"));
      ConfigEntryBuilder entry = builder.entryBuilder();

      general.addEntry(
         entry.startBooleanToggle(label("option.resolutionscaler.upscalingEnabled"), config.isUpscalingEnabled())
            .setDefaultValue(false)
            .setSaveConsumer(config::setUpscalingEnabled)
            .build()
      );
      addDescription(general, entry, "tooltip.resolutionscaler.upscalingEnabled");

      // Filled through the builder's own add() rather than the List overload --
      // that overload's parameter is a RAW AbstractConfigListEntry, which no
      // List.of() call can be inferred to.
      SubCategoryBuilder upscale = entry.startSubCategory(label("category.resolutionscaler.upscaleSettings"));
      upscale.add(
         entry.startEnumSelector(label("option.resolutionscaler.upscaleMode"), ResolutionScalerConfig.UpscaleMode.class, config.getUpscaleMode())
            .setDefaultValue(ResolutionScalerConfig.UpscaleMode.TEMPORAL)
            .setEnumNameProvider(value -> Component.translatable("option.resolutionscaler.upscaleMode." + value.name().toLowerCase()))
            .setSaveConsumer(config::setUpscaleMode)
            .build()
      );
      upscale.add(description(entry, "tooltip.resolutionscaler.upscaleMode"));
      upscale.add(
         entry.startEnumSelector(label("option.resolutionscaler.preset"), ResolutionScalerConfig.Preset.class, config.getPreset())
            .setDefaultValue(ResolutionScalerConfig.Preset.BALANCED)
            .setEnumNameProvider(value -> Component.translatable("option.resolutionscaler.preset." + value.name().toLowerCase()))
            .setSaveConsumer(config::setPreset)
            .build()
      );
      upscale.add(description(entry, "tooltip.resolutionscaler.preset"));
      general.addEntry(upscale.setExpanded(false).build());

      general.addEntry(
         entry.startEnumSelector(label("option.resolutionscaler.colorGrading"), ResolutionScalerConfig.ColorGradingPreset.class, config.getColorGrading())
            .setDefaultValue(ResolutionScalerConfig.ColorGradingPreset.OFF)
            .setEnumNameProvider(value -> Component.translatable("option.resolutionscaler.colorGrading." + value.name().toLowerCase()))
            .setSaveConsumer(config::setColorGrading)
            .build()
      );
      addDescription(general, entry, "tooltip.resolutionscaler.colorGrading");

      general.addEntry(
         entry.startEnumSelector(label("option.resolutionscaler.frameGenMode"), ResolutionScalerConfig.FrameGenMode.class, config.getFrameGenMode())
            .setDefaultValue(ResolutionScalerConfig.FrameGenMode.OFF)
            // COLOURED, and only this setting is. Frame generation is the one
            // option here whose state a player checks at a glance rather than
            // reads -- "is it on right now" -- and the enum selector otherwise
            // shows three words that look alike. Red for off, green for either
            // multiplier; the multiplier itself is still the label, so the
            // colour adds a second channel rather than replacing the first.
            .setEnumNameProvider(
               value -> Component.translatable("option.resolutionscaler.frameGenMode." + value.name().toLowerCase())
                  .withStyle(value == ResolutionScalerConfig.FrameGenMode.OFF ? ChatFormatting.RED : ChatFormatting.GREEN)
            )
            .setSaveConsumer(config::setFrameGenMode)
            .build()
      );
      addDescription(general, entry, "tooltip.resolutionscaler.frameGenMode");

      SubCategoryBuilder frameGen = entry.startSubCategory(label("category.resolutionscaler.frameGenAdvanced"));
      // First in the section: the one choice here that changes WHAT is generated,
      // not how it is paced (2026-09-28).
      frameGen.add(
         entry.startEnumSelector(label("option.resolutionscaler.frameGenQuality"), ResolutionScalerConfig.FrameGenQuality.class, config.getFrameGenQuality())
            .setDefaultValue(ResolutionScalerConfig.FrameGenQuality.QUALITY)
            .setEnumNameProvider(value -> Component.translatable("option.resolutionscaler.frameGenQuality." + value.name().toLowerCase()))
            .setSaveConsumer(config::setFrameGenQuality)
            .build()
      );
      frameGen.add(description(entry, "tooltip.resolutionscaler.frameGenQuality"));
      frameGen.add(
         entry.startBooleanToggle(label("option.resolutionscaler.frameGenLockToRefresh"), config.isFrameGenLockToRefresh())
            .setDefaultValue(true)
            .setSaveConsumer(config::setFrameGenLockToRefresh)
            .build()
      );
      frameGen.add(description(entry, "tooltip.resolutionscaler.frameGenLockToRefresh"));
      frameGen.add(
         entry.startBooleanToggle(label("option.resolutionscaler.frameGenLowLatency"), config.isFrameGenLowLatency())
            .setDefaultValue(true)
            .setSaveConsumer(config::setFrameGenLowLatency)
            .build()
      );
      frameGen.add(description(entry, "tooltip.resolutionscaler.frameGenLowLatency"));
      frameGen.add(
         entry.startBooleanToggle(label("option.resolutionscaler.frameGenAutoDisable"), config.isFrameGenAutoDisable())
            .setDefaultValue(false)
            .setSaveConsumer(config::setFrameGenAutoDisable)
            .build()
      );
      frameGen.add(description(entry, "tooltip.resolutionscaler.frameGenAutoDisable"));
      general.addEntry(frameGen.setExpanded(false).build());

      general.addEntry(
         entry.startBooleanToggle(label("option.resolutionscaler.frameGenHudEnabled"), config.isFrameGenHudEnabled())
            // MUST TRACK THE FIELD'S DEFAULT: this is what the reset arrow in the
            // row restores, and a mismatch makes "reset" set the opposite of the
            // shipped default.
            .setDefaultValue(true)
            .setSaveConsumer(config::setFrameGenHudEnabled)
            .build()
      );
      addDescription(general, entry, "tooltip.resolutionscaler.frameGenHudEnabled");
      // BACK ON THE SCREEN 2026-09-23 -- see the field's note. Next to the frame
      // counter because the two answer the same player question from two sides.
      general.addEntry(
         entry.startBooleanToggle(label("option.resolutionscaler.performanceOverlayEnabled"), config.isPerformanceOverlayEnabled())
            .setDefaultValue(false)
            .setSaveConsumer(config::setPerformanceOverlayEnabled)
            .build()
      );
      addDescription(general, entry, "tooltip.resolutionscaler.performanceOverlayEnabled");

      SubCategoryBuilder advanced = entry.startSubCategory(label("category.resolutionscaler.advanced"));
      // THE TWO CUSTOM-PRESET KNOBS COME FIRST, and the render scale is the very
      // first thing in here: it is the one number a player actually wants to set
      // by hand once they have picked "Your config", and it used to sit in a
      // separate collapsed section above where nobody found it.
      advanced.add(
         entry.startIntSlider(label("option.resolutionscaler.customRenderScale"), config.getCustomRenderScalePercent(), 30, 100)
            .setDefaultValue(70)
            .setTextGetter(value -> Component.literal(value + "%"))
            .setSaveConsumer(config::setCustomRenderScalePercent)
            .build()
      );
      advanced.add(description(entry, "tooltip.resolutionscaler.customRenderScale"));
      advanced.add(
         entry.startIntSlider(label("option.resolutionscaler.customSharpness"), config.getCustomSharpnessPercent(), 0, 150)
            // 74, not 78: the field ships at Preset.CUSTOM.sharpness() = 0.743,
            // and getCustomSharpnessPercent() rounds that to 74. The reset arrow
            // used to hand back a preset the mod never shipped with.
            .setDefaultValue(74)
            .setTextGetter(value -> Component.literal(value + "%"))
            .setSaveConsumer(config::setCustomSharpnessPercent)
            .build()
      );
      advanced.add(description(entry, "tooltip.resolutionscaler.customSharpness"));
      advanced.add(
         entry.startIntSlider(label("option.resolutionscaler.sharpnessPercent"), config.getSharpnessPercent(), 0, 200)
            .setDefaultValue(100)
            .setTextGetter(value -> Component.literal(value + "%"))
            .setSaveConsumer(config::setSharpnessPercent)
            .build()
      );
      advanced.add(description(entry, "tooltip.resolutionscaler.sharpnessPercent"));
      advanced.add(
         // 100, not the 50 that stood here: the field's own default is 100, and a
         // reset arrow that lands somewhere a fresh config never would is a quiet
         // way to lose a measurement.
         entry.startIntSlider(label("option.resolutionscaler.denoisePercent"), config.getDenoisePercent(), 0, 100)
            .setDefaultValue(100)
            .setTextGetter(value -> Component.literal(value + "%"))
            .setSaveConsumer(config::setDenoisePercent)
            .build()
      );
      advanced.add(description(entry, "tooltip.resolutionscaler.denoisePercent"));
      advanced.add(
         entry.startIntSlider(label("option.resolutionscaler.shaderNoisePercent"), config.getShaderNoisePercent(), 0, 100)
            .setDefaultValue(0)
            .setTextGetter(value -> Component.literal(value + "%"))
            .setSaveConsumer(config::setShaderNoisePercent)
            .build()
      );
      advanced.add(description(entry, "tooltip.resolutionscaler.shaderNoisePercent"));
      advanced.add(
         entry.startIntSlider(label("option.resolutionscaler.skyNoisePercent"), config.getSkyNoisePercent(), 0, 100)
            .setDefaultValue(60)
            .setTextGetter(value -> Component.literal(value + "%"))
            .setSaveConsumer(config::setSkyNoisePercent)
            .build()
      );
      advanced.add(description(entry, "tooltip.resolutionscaler.skyNoisePercent"));
      advanced.add(
         entry.startIntSlider(label("option.resolutionscaler.skyDetailGuardPercent"), config.getSkyDetailGuardPercent(), 0, 100)
            .setDefaultValue(60)
            .setTextGetter(value -> Component.literal(value + "%"))
            .setSaveConsumer(config::setSkyDetailGuardPercent)
            .build()
      );
      advanced.add(description(entry, "tooltip.resolutionscaler.skyDetailGuardPercent"));
      advanced.add(
         entry.startIntSlider(label("option.resolutionscaler.textureSharpnessPercent"), config.getTextureSharpnessPercent(), 0, 150)
            .setDefaultValue(75)
            .setTextGetter(value -> Component.literal(value + "%"))
            .setSaveConsumer(config::setTextureSharpnessPercent)
            .build()
      );
      advanced.add(description(entry, "tooltip.resolutionscaler.textureSharpnessPercent"));
      advanced.add(
         entry.startIntSlider(label("option.resolutionscaler.motionSharpnessPercent"), config.getMotionSharpnessPercent(), 0, 100)
            .setDefaultValue(100)
            .setTextGetter(value -> Component.literal(value + "%"))
            .setSaveConsumer(config::setMotionSharpnessPercent)
            .build()
      );
      advanced.add(description(entry, "tooltip.resolutionscaler.motionSharpnessPercent"));
      advanced.add(
         entry.startBooleanToggle(label("option.resolutionscaler.disableShaderAntiAliasing"), config.isDisableShaderAntiAliasing())
            .setDefaultValue(true)
            .setSaveConsumer(config::setDisableShaderAntiAliasing)
            .build()
      );
      advanced.add(description(entry, "tooltip.resolutionscaler.disableShaderAntiAliasing"));
      // Next to the other switch that reaches into the shaderpack's own settings.
      // See the field's note for why this one is a player's question.
      advanced.add(
         entry.startBooleanToggle(label("option.resolutionscaler.shaderPresetSync"), config.isShaderPresetSync())
            .setDefaultValue(true)
            .setSaveConsumer(config::setShaderPresetSync)
            .build()
      );
      advanced.add(description(entry, "tooltip.resolutionscaler.shaderPresetSync"));
      advanced.add(
         entry.startBooleanToggle(label("option.resolutionscaler.frameGenAvoidHeavyPass"), config.isFrameGenAvoidHeavyPass())
            .setDefaultValue(true)
            .setSaveConsumer(config::setFrameGenAvoidHeavyPass)
            .build()
      );
      advanced.add(description(entry, "tooltip.resolutionscaler.frameGenAvoidHeavyPass"));
      general.addEntry(advanced.setExpanded(false).build());

      return builder.build();
   }

   /**
    * An option's name, bold white so it stands clear of the grey description
    * under it.
    *
    * <p>THE COLOUR HAS TO LIVE ON A CHILD, NOT ON THIS COMPONENT. Cloth renders
    * the name through AbstractConfigEntry#getDisplayedFieldName, which copies the
    * component and calls {@code withStyle(ChatFormatting.GRAY)} on it whenever the
    * entry is neither edited nor in error -- and applyFormat OVERWRITES the
    * colour, so a white set here is simply replaced and every label rendered grey.
    * Verified in the bytecode of the Cloth build this mod compiles against, not
    * assumed.
    *
    * <p>Hanging the text off an empty parent puts Cloth's grey on the parent,
    * where nothing draws it, while the child's explicit white wins for the text.
    * The italic Cloth adds to an edited entry still inherits down, so that
    * indicator keeps working.
    */
   private static MutableComponent label(String key) {
      return Component.empty()
         .append(Component.translatable(key).setStyle(Style.EMPTY.withBold(true).withColor(ChatFormatting.WHITE)));
   }

   private static void addDescription(ConfigCategory category, ConfigEntryBuilder entry, String tooltipKey) {
      category.addEntry(description(entry, tooltipKey));
   }

   private static AbstractConfigListEntry<?> description(ConfigEntryBuilder entry, String tooltipKey) {
      return entry.startTextDescription(Component.translatable(tooltipKey).setStyle(Style.EMPTY.withItalic(true))).setColor(-6250336).build();
   }
}
