package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScalerConfig;
import neoggtu.resolutionscaler.compat.VersionCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/**
 * WHAT the overlay says, with no opinion on HOW it reaches the screen.
 *
 * <p>Split out for the 26.1.2 port. Minecraft replaced the HUD's immediate-mode
 * {@code GuiGraphics} with a render-state extractor, so the interface a HUD
 * element implements and the call that puts a string on screen both changed --
 * but nothing else did. Keeping the layout, the arithmetic and the reasoning
 * here means the version-specific half is a dozen lines per version that cannot
 * drift apart in any way that matters, instead of two copies of this file quietly
 * diverging.
 */
public final class FrameGenHudContent {
   /** Share of the frame the GPU must be busy for before it counts as GPU-bound. */
   private static final double GPU_BOUND_SHARE = 0.7;
   private static long lastFrameNanos;
   private static double frameMsEma;

   private FrameGenHudContent() {
   }

   /** One line of the overlay, already positioned. */
   public interface LineSink {
      void draw(String text, int x, int y);
   }

   public static void collect(Minecraft mc, int guiWidth, LineSink sink) {
      ResolutionScalerConfig config = ResolutionScalerConfig.get();
      // F1 hides the HUD, and this is part of the HUD.
      if (VersionCompat.isHudHidden(mc)) {
         return;
      }

      // AND F3 OWNS THIS CORNER. The debug screen's right-hand column starts at
      // the same y and the same edge, so with the counter now shipping ON (see
      // ResolutionScalerConfig#frameGenHudEnabled) the default install drew our
      // line straight through Minecraft's own. F3 already reports the frame rate,
      // so there is nothing to lose by standing aside while it is open.
      if (VersionCompat.isDebugOverlayShown(mc)) {
         return;
      }

      // The two halves of the before/after split, named either side of the line.
      // Part of the HUD, so F1 takes them off for a clean screenshot.
      if (CompareView.isEnabled() && config.isUpscalingEnabled()) {
         String before = Component.translatable("text.resolutionscaler.compareBefore", new Object[]{String.valueOf(CompareView.scalePercent())}).getString();
         String after = Component.translatable("text.resolutionscaler.compareAfter").getString();
         int middle = guiWidth / 2;
         sink.draw(before, middle - mc.font.width(before) - 6, 4);
         sink.draw(after, middle + 6, 4);
      }

      // THE FRAME COUNTER IS ONE LINE, AND THAT IS THE WHOLE OF IT. It answers
      // "is generation running and what is it producing", which is a question a
      // player asks; the pacing line answers "why is it not smoother", which is
      // a question a developer asks, and it used to sit under the counter where
      // every player got it whether or not it meant anything to them. It now
      // lives with the other diagnostics, behind the timings overlay.
      int y = 4;
      if (config.isFrameGenHudEnabled()) {
         int real = FrameGenStats.getDisplayRealFps();
         int generated = FrameGenStats.getDisplayGeneratedFps();
         // THE BREAKDOWN ONLY WHEN THERE IS SOMETHING TO BREAK DOWN. The counter
         // ships on (see ResolutionScalerConfig#frameGenHudEnabled) while
         // generation ships off, so the default reading was "FPS: 120 (120 real +
         // 0 gen.)" -- three numbers to say one. Keyed off the SETTING rather than
         // off `generated > 0` so the line does not switch shape on the odd cycle
         // that produced nothing.
         String text = config.isFrameGenerationEnabled()
            ? Component.translatable("text.resolutionscaler.frameCounter", new Object[]{real + generated, real, generated}).getString()
            : Component.translatable("text.resolutionscaler.frameCounterPlain", new Object[]{real}).getString();
         sink.draw(text, guiWidth - mc.font.width(text) - 4, y);
         y += 10;
      }

      if (config.isPerformanceOverlayEnabled()) {
         y = pacing(mc, guiWidth, y, config, sink);
         timings(mc, guiWidth, y, sink);
      }
   }

   /**
    * The line that answers "generation is on, so why is it not smoother" -- the
    * one question the frame counter provably cannot answer, because three images
    * count as three whether they are spaced out or piled on top of each other.
    * The reasoning is in {@link PresentPacing}.
    *
    * <p>Below it, when it applies, the sentence that has only ever been said to
    * the log: 3x above half the refresh rate is the same picture as 2x with a
    * third fewer real frames, and 4x above a third of it is the same picture as
    * 3x. The mod does not override the choice -- it just
    * stops letting the player sit in a strictly worse mode without knowing.
    *
    * <p>PART OF THE TIMINGS OVERLAY, not of the counter: every number in it is a
    * measurement of the mod's own pacing, which is diagnostic work, and it sat
    * under the player-facing counter only because that is where it was first
    * needed. The x3 advice moved with it -- it is worth saying, but it is worth
    * saying to someone who has opened the diagnostics, not on everyone's screen
    * forever.
    */
   private static int pacing(Minecraft mc, int guiWidth, int y, ResolutionScalerConfig config, LineSink sink) {
      if (!config.isFrameGenerationEnabled()) {
         return y;
      }

      int even = PresentPacing.evenPercent();
      if (even >= 0) {
         String line = Component.translatable(
               "text.resolutionscaler.presentPacing",
               new Object[]{
                  String.valueOf(even),
                  String.valueOf(PresentPacing.clumpedPerSecond()),
                  String.format("%.1f", PresentPacing.worstMillis()),
                  String.valueOf(PresentPacing.shadowDefersPerSecond()),
                  // The slack: how much idle time the cycle has to pay for
                  // spacing with. Reads next to "even %" because the pair is one
                  // question -- when even is low, is there anything to spend on
                  // making it high. Near zero below the grid means the CPU is
                  // the bottleneck and no pacing is possible there at all.
                  String.format("%.1f", FramePacer.slackMillis()),
                  // The cushion: how far ahead of its present a real frame is
                  // started, i.e. how large a dip can be and still not show.
                  String.format("%.1f", FramePacer.cushionMillis()),
                  // Below the grid: how long per cycle the render thread waited
                  // for the GPU to catch up (see FrameThrottle). Large next to a
                  // high "even" is the throttle doing its job on a GPU-bound
                  // frame; zero means the GPU was never behind.
                  String.format("%.1f", FrameThrottle.waitedMillis())
               }
            )
            .getString();
         sink.draw(line, guiWidth - mc.font.width(line) - 4, y);
         y += 10;
      }

      if (FramePacer.isExtraImagePointless()) {
         // Both numbers come from the pacer rather than from the setting: the
         // mode actually running this cycle can be lower than the one chosen (a
         // phase that could not be allocated), and advising against a mode the
         // player is not in would be worse than saying nothing.
         String advice = Component.translatable(
               "text.resolutionscaler.extraImagePointless",
               new Object[]{String.valueOf(FramePacer.multiplier()), String.valueOf(FramePacer.enoughMultiplier())}
            )
            .getString();
         sink.draw(advice, guiWidth - mc.font.width(advice) - 4, y);
         y += 10;
      }

      return y;
   }

   /**
    * The three numbers that answer "why did the render scale change nothing".
    *
    * <p>World is the part this mod shrinks; upscale is what it charges for doing
    * so; frame is the whole thing measured on the CPU. When world + upscale is a
    * small share of frame, the frame is waiting on something else -- shadow maps
    * are rendered at their own resolution, chunk building and entity work are
    * CPU, and none of them care about the render scale. Halving a fifth of the
    * frame cannot give more than a fifth back, and that is a property of the
    * scene, not a setting to be found.
    */
   private static void timings(Minecraft mc, int guiWidth, int y, LineSink sink) {
      long now = System.nanoTime();
      if (lastFrameNanos != 0L) {
         double ms = (now - lastFrameNanos) / 1.0e6;
         if (ms > 0.0 && ms < 500.0) {
            frameMsEma = frameMsEma == 0.0 ? ms : frameMsEma + 0.1 * (ms - frameMsEma);
         }
      }

      lastFrameNanos = now;
      if (!GpuTimer.isAvailable()) {
         return;
      }

      double world = GpuTimer.millis(GpuTimer.SPAN_WORLD);
      double upscale = GpuTimer.millis(GpuTimer.SPAN_UPSCALE);
      String line = Component.translatable(
            "text.resolutionscaler.perfOverlay",
            new Object[]{String.format("%.2f", world), String.format("%.2f", upscale), String.format("%.2f", frameMsEma)}
         )
         .getString();
      sink.draw(line, guiWidth - mc.font.width(line) - 4, y);

      String verdict = Component.translatable(
            world + upscale >= frameMsEma * GPU_BOUND_SHARE
               ? "text.resolutionscaler.perfBoundGpu"
               : "text.resolutionscaler.perfBoundOther"
         )
         .getString();
      sink.draw(verdict, guiWidth - mc.font.width(verdict) - 4, y + 10);
      passBreakdown(mc, guiWidth, y + 20, sink);
      pipeline(mc, guiWidth, y + 30, sink);
      accumulatorInputs(mc, guiWidth, y + 40, sink);
   }

   /**
    * Whether the two processors are working at the same time -- see
    * {@link PipelineProbe}, which is where the reasoning lives.
    *
    * <p>Three numbers, and each one rules something out. The CPU figure is what
    * this mod costs the render thread in commands, matrices and uniform writes;
    * next to the upscale line above it says whether the chain is priced in
    * pixels or in driver calls. "GPU догнал" is the share of frames where the
    * GPU had already finished the chain before the next frame began -- high
    * means it ran dry and the CPU is the limit, low means the pipeline really is
    * overlapped. The wait is the frame pacer's own parking, the single place
    * this mod blocks the render thread on purpose, and it is zero unless frame
    * generation is locking to the refresh rate.
    *
    * <p>An em dash instead of a percentage means no fence has come back yet --
    * the first frames after the overlay is switched on, or a driver that refused
    * the sync object. It is NOT "zero per cent", which would be the opposite
    * conclusion.
    */
   private static void pipeline(Minecraft mc, int guiWidth, int y, LineSink sink) {
      double caughtUp = PipelineProbe.caughtUpPercent();
      String line = Component.translatable(
            "text.resolutionscaler.perfPipeline",
            new Object[]{
               String.format("%.2f", PipelineProbe.cpuMillis()),
               caughtUp < 0.0 ? "—" : String.format("%.0f", caughtUp),
               String.format("%.2f", FramePacer.parkedMillis())
            }
         )
         .getString();
      sink.draw(line, guiWidth - mc.font.width(line) - 4, y);
   }

   /**
    * Where the upscale millisecond actually goes, one number per render pass.
    *
    * <p>Added 2026-08-28, when the chain had grown from 0.18 ms to 0.27 ms across
    * a week of passes being added and nobody could say which one had done it.
    * The line above says what the chain costs; this one says what to optimise,
    * and those are different questions -- the first is answered by a total, the
    * second only by a breakdown.
    *
    * <p>Reading it: a pass that is switched off costs 0.00 and that is a fact,
    * not a missing measurement -- the denoiser and the temporal FXAA both skip
    * their pass entirely rather than running an identity over it. "Прочее" is
    * the whole minus the sum: clears, target swaps and driver work between
    * passes, which is the term that would have been invisible if this line
    * simply added the parts up.
    *
    * <p>The parts and the whole are measured on ALTERNATE frames -- only one GPU
    * timer query may be open at a time -- so both halves settle a little slower
    * than the line above and a scene changing fast can leave them briefly
    * inconsistent. See {@link GpuTimer#SPAN_DENOISE}.
    */
   private static void passBreakdown(Minecraft mc, int guiWidth, int y, LineSink sink) {
      String line = Component.translatable(
            "text.resolutionscaler.perfPasses",
            new Object[]{
               String.format("%.2f", GpuTimer.millis(GpuTimer.SPAN_ACCUM)),
               String.format("%.2f", GpuTimer.millis(GpuTimer.SPAN_SHARPEN)),
               String.format("%.2f", GpuTimer.millis(GpuTimer.SPAN_FXAA)),
               String.format("%.2f", GpuTimer.millis(GpuTimer.SPAN_SPATIAL)),
               String.format("%.2f", GpuTimer.millis(GpuTimer.SPAN_GEOM)),
               String.format("%.2f", GpuTimer.millis(GpuTimer.SPAN_ENTITY_VEL)),
               String.format("%.2f", GpuTimer.millis(GpuTimer.SPAN_DENOISE)),
               String.format("%.2f", GpuTimer.otherMillis())
            }
         )
         .getString();
      sink.draw(line, guiWidth - mc.font.width(line) - 4, y);
   }

   /** The overlay's name for each jitter order; see {@link TemporalJitter}. */
   public static String orderKey(int kind) {
      if (kind == TemporalJitter.ORDER_WALK) {
         return "text.resolutionscaler.jitterOrderSmooth";
      }

      return kind == TemporalJitter.ORDER_BOUNDED
         ? "text.resolutionscaler.jitterOrderBounded"
         : "text.resolutionscaler.jitterOrderNatural";
   }

   /**
    * The accumulator's own inputs, with a five-second PEAK HOLD on each.
    *
    * <p>Added 2026-08-26 to chase a smear that lasts under a second and repeats
    * every few. It is deliberately not a prettier version of the line above:
    * that line reports what the frame COST, this one reports what the pass was
    * TOLD, and the two disagree during exactly the moment worth measuring --
    * the line above averages with a 40 ms constant, the accumulator's own
    * average runs at 0.5 s, so a hitch is gone from one while the other is still
    * reacting to it. Both earlier attempts to catch this defect died on that
    * mismatch, so the fix is to hold the extremum rather than ask anyone to
    * photograph the instant.
    *
    * <p>Reading it: the bracketed number is the extremum over five seconds, the
    * bare one is this frame. Equal pairs mean nothing moved, and that is a
    * result -- it clears every CPU-side input at once and puts the cause inside
    * the shader. The camera counter is frames where the pass took the
    * reprojecting path, which on a still camera should be exactly zero.
    */
   private static void accumulatorInputs(Minecraft mc, int guiWidth, int y, LineSink sink) {
      String inputs = Component.translatable(
            "text.resolutionscaler.diagAccumInputs",
            new Object[]{
               String.format("%.0f", TemporalAccumulator.diagSustainedFps()),
               String.format("%.1f", TemporalAccumulator.diagFrameMs()),
               String.format("%.1f", TemporalAccumulator.diagPeakFrameMs()),
               String.valueOf(TemporalAccumulator.diagCameraMovedFrames())
            }
         )
         .getString();
      sink.draw(inputs, guiWidth - mc.font.width(inputs) - 4, y);

      // THE RESOLUTION SITS ON THE JITTER LINE, and that placement is the whole
      // point of it. The walk is refused below a render scale
      // (TemporalJitter#ORDER_MAX_OUTPUT_SWING), so "natural" and "smooth" now
      // have two possible causes -- the frame rate and the scale -- and the
      // verdict alone no longer says which one fired. The two numbers next to
      // each other turn that back into one reading.
      //
      // The scale printed is the CONFIG's, because the config's is what the gate
      // was handed; the pixel counts are the target's, rounding and all. They
      // can disagree in the last digit, and that is the honest pair to show.
      boolean scaled = WorldRenderHook.renderWidth() > 0;
      String resolved = Component.translatable(
            "text.resolutionscaler.diagAccumKernel",
            new Object[]{
               String.format("%.3f", TemporalAccumulator.diagResampleWidth()),
               String.format("%.3f", TemporalAccumulator.diagPeakResampleWidth()),
               String.format("%.2f", TemporalAccumulator.diagClampGamma()),
               String.format("%.2f", TemporalAccumulator.diagTroughClampGamma()),
               String.valueOf(TemporalJitter.activePercent()),
               // THREE ORDERS NOW, and the third one is the whole reason the
               // resolution is printed next to it: "bounded" is what runs where
               // the walk would crawl and the natural order would smear, and a
               // reading that collapsed it into either neighbour would hide
               // exactly the case this line exists to make checkable.
               Component.translatable(orderKey(TemporalJitter.activeOrderKind())).getString(),
               String.valueOf(scaled ? WorldRenderHook.renderWidth() : VersionCompat.mainTarget(mc).width),
               String.valueOf(scaled ? WorldRenderHook.renderHeight() : VersionCompat.mainTarget(mc).height),
               String.format("%.2f", scaled ? ResolutionScalerConfig.get().getRenderScale() : 1.0F)
            }
         )
         .getString();
      sink.draw(resolved, guiWidth - mc.font.width(resolved) - 4, y + 10);
   }
}
