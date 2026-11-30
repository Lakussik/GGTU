package neoggtu.resolutionscaler.render;


/**
 * Every pass this mod runs: WHICH passes exist, what each one samples, and what
 * its uniform block is called. Nothing about HOW a pipeline is declared is here --
 * that is {@link PipelineCompat}, one copy per Minecraft version.
 *
 * <p>=====================================================================
 * THE ONE SHAPE, AND WHY THE FILE IS A LIST NOW
 * =====================================================================
 *
 * <p>This file used to spell out all seven builder calls twelve times. That was
 * fine while the calls were stable and became a problem in 26.2, which changed
 * four of the seven (samplers and uniforms moved into a {@code BindGroupLayout},
 * the vertex format split in two, {@code VertexFormat.Mode} was replaced) -- 36 of
 * the port's 200 errors were in this file alone.
 *
 * <p>Writing the declarations out also hid the fact that all twelve are the SAME
 * shape: vanilla's {@code core/screenquad} vertex shader, our fragment shader of
 * the same name as the pipeline, N samplers, at most one std140 uniform block, no
 * depth, one full-screen triangle. Only ENTITY_VEL differs, and only in its vertex
 * shader. So the list states the three things that actually vary and the version
 * files state the rest.
 *
 * <p>THE SAMPLER ORDER IS THE CONTRACT, and it is the shader's order -- each name
 * here must match the {@code uniform sampler2D} declarations in the matching
 * .fsh, because that is what {@code Pass.bindTexture} looks up by name.
 * Renaming a sampler in a shader without renaming it here is a black screen in
 * game and nothing at build time; {@code tools/Glsl.java} will not catch it either.
 *
 * <p>=====================================================================
 * SO IS THE OUTPUT FORMAT, SINCE 26.2 -- 2026-09-07
 * =====================================================================
 *
 * <p>The third thing stated per pass is WHAT IT DRAWS INTO, and it was added
 * because 26.2 started checking. {@code Pass#setPipeline} now compares the
 * pipeline's declared colour-target format against the actual format of the
 * attachment and throws:
 *
 * <pre>   IllegalStateException: Render pass color attachment 0 format
 *   doesn't match pipeline format.</pre>
 *
 * <p>Nothing here declared one, so all twelve defaulted to
 * {@code ColorTargetState.DEFAULT}, which is RGBA8 -- correct for eight of them
 * and wrong for the four that write a single-channel mask. That is the crash the
 * player hit the instant frame generation was switched on, in HAND_MASK, the first
 * R8 pass a frame reaches.
 *
 * <p>Only 26.2 enforces it, but the format is stated for EVERY pass and on every
 * version, because it is a property of the pass and not of the Minecraft: the two
 * older copies of {@link PipelineCompat} take the same argument and ignore it. A
 * pass whose target format changes without this line changing is now a crash on
 * 26.2 rather than a silent misread everywhere.
 */
public final class ResolutionScalerPipelines {
   public static final Pipeline FXAA = PipelineCompat.fullScreen(
      "fxaa", TexFmt.RGBA8, new String[]{"InSampler"}, "FxaaInfo"
   );
   public static final Pipeline MEASU = PipelineCompat.fullScreen(
      "measu", TexFmt.RGBA8, new String[]{"InSampler", "DepthSampler"}, "UpscaleInfo"
   );
   public static final Pipeline ACCUMULATE = PipelineCompat.fullScreen(
      "accumulate",
      TexFmt.RGBA8,
      new String[]{"HistorySampler", "DepthSampler", "LowResSampler", "GeomPrevSampler", "GeomCurrSampler", "EntityVelSampler"},
      "AccumInfo"
   );
   /**
    * The same shader writing a ten-bit history. A second pipeline rather than a
    * format switch because 26.2 and later declare the attachment format IN the
    * pipeline and check it at setPipeline; on 1.21.11 and 26.1.2 the two are the
    * same thing twice. Chosen per frame by TemporalAccumulator.
    */
   public static final Pipeline ACCUMULATE_10 = PipelineCompat.fullScreen(
      "accumulate",
      TexFmt.RGB10A2,
      new String[]{"HistorySampler", "DepthSampler", "LowResSampler", "GeomPrevSampler", "GeomCurrSampler", "EntityVelSampler"},
      "AccumInfo"
   );
   public static final Pipeline GEOM = PipelineCompat.fullScreen(
      "geom", TexFmt.RGBA8, new String[]{"DepthSampler", "ColorSampler"}, "GeomInfo"
   );
   /**
    * The one pass here that does NOT draw a full-screen triangle -- it draws six
    * vertices per moving entity, from a uniform array indexed by
    * {@code gl_VertexID}, which is also why it needs no vertex buffer despite
    * drawing geometry. See entityvel.vsh.
    */
   public static final Pipeline ENTITY_VEL = PipelineCompat.ownVertexShader(
      "entityvel", TexFmt.RGBA8, new String[0], "EntityInfo"
   );
   public static final Pipeline DENOISE = PipelineCompat.fullScreen(
      "denoise", TexFmt.RGBA8, new String[]{"ColorSampler", "DepthSampler"}, "DenoiseInfo"
   );
   /** R8: one channel is the whole answer -- "is this pixel the player's hand". */
   public static final Pipeline HAND_MASK = PipelineCompat.fullScreen(
      "handmask", TexFmt.RED8, new String[]{"DepthSampler", "LowDepthSampler"}, "HandMaskInfo"
   );
   /**
    * RGBA8 since 2026-09-26: R "drawn over the world" as before, G the same
    * without the hand, for the smooth hand (see HandMotion). No two-channel
    * format is on every version's list, so the smallest that has a G.
    */
   public static final Pipeline UI_MASK = PipelineCompat.fullScreen(
      "uimask", TexFmt.RGBA8, new String[]{"FullSampler", "WorldCurrSampler", "HandMaskSampler", "HandFrameSampler"}, "UiMaskInfo"
   );
   /** The only pass with no uniform block at all: a 3x3 dilation needs no numbers. */
   public static final Pipeline UI_DILATE = PipelineCompat.fullScreen(
      "uidilate", TexFmt.RGBA8, new String[]{"UiMaskSampler"}, null
   );
   /** R8: a half-resolution "do not interpolate here" mask. */
   public static final Pipeline FRAMEGEN_REJECT = PipelineCompat.fullScreen(
      "framegenreject",
      TexFmt.RED8,
      new String[]{"WorldPrevSampler", "WorldCurrSampler", "DepthSampler", "HandCurrSampler", "HandPrevSampler", "EntityVelSampler", "PrevDepthSampler"},
      "FrameGenInfo"
   );
   public static final Pipeline FRAMEGEN = PipelineCompat.fullScreen(
      "framegen",
      TexFmt.RGBA8,
      new String[]{
         "WorldPrevSampler",
         "WorldCurrSampler",
         "FullSampler",
         "DepthSampler",
         "UiMaskSampler",
         "UiNearbySampler",
         "HandCurrSampler",
         "HandPrevSampler",
         "RejectSampler",
         "EntityVelSampler",
         "PrevDepthSampler"
      },
      "FrameGenInfo"
   );
   /** R8: what the simple generation keeps in place -- HUD, hand, menus. See simplemask.fsh. */
   public static final Pipeline SIMPLE_MASK = PipelineCompat.fullScreen(
      "simplemask", TexFmt.RED8, new String[]{"FullSampler", "LevelSampler", "WorldDepthSampler", "HandSampler"}, "SimpleMaskInfo"
   );
   /**
    * Simple frame generation: both real frames turned to the image's camera
    * orientation and blended by its phase. See frameblend.fsh.
    */
   public static final Pipeline FRAME_BLEND = PipelineCompat.fullScreen(
      "frameblend", TexFmt.RGBA8, new String[]{"PrevSampler", "CurrSampler", "PrevMaskSampler", "CurrMaskSampler"}, "BlendInfo"
   );
   /**
    * RGBA8 -- and this one is about a target the mod does not own: the sharpener
    * writes into Minecraft's own main render target, which {@code MainTarget}
    * creates as RGBA8_UNORM on every version (read out of its constructor).
    */
   public static final Pipeline MCAS = PipelineCompat.fullScreen(
      "mcas", TexFmt.RGBA8, new String[]{"InSampler", "CompareSampler"}, "McasInfo"
   );

   private ResolutionScalerPipelines() {
   }
}
