package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScaler;
import neoggtu.resolutionscaler.ResolutionScalerConfig;

/**
 * Whether the CPU and the GPU are actually working at the same time.
 *
 * <p>=====================================================================
 * WHY A SECOND INSTRUMENT, NEXT TO {@link GpuTimer}
 * =====================================================================
 *
 * <p>{@link GpuTimer} answers "how long did this pass take on the GPU". It
 * cannot answer "was anyone waiting for it", and those are different questions
 * with different fixes. A chain that costs 0.22 ms of GPU time is cheap if the
 * CPU spent that time queueing the next frame, and expensive if the CPU sat
 * still until it finished. Nothing measured so far could tell the two apart --
 * every number this project has collected is GPU-side.
 *
 * <p>=====================================================================
 * THE TWO NUMBERS
 * =====================================================================
 *
 * <ul>
 *   <li><b>CPU ms of this mod's own code.</b> Wall time on the render thread
 *       inside {@code beforeLevelRender} and {@code afterLevelRender}: building
 *       the matrices, filling the uniform buffers, opening the render passes.
 *       This is the mod's share of the CPU frame -- what has to shrink if the
 *       machine turns out to be command-bound rather than pixel-bound. It does
 *       NOT include any GPU execution, because none of those calls waits for
 *       one (see the audit below).
 *   <li><b>"GPU caught up", as a share of frames.</b> A fence is dropped into
 *       the command stream at the end of the upscale chain, and polled ONCE, at
 *       the start of the next frame, with a zero timeout -- never waited on. If
 *       it has already signalled, the GPU finished everything this mod issued
 *       before the CPU even began the following frame, which means the GPU ran
 *       out of work and idled: the frame is CPU/driver-bound and cutting passes
 *       and uniform writes is what buys frames. If it has not signalled, the GPU
 *       is still behind, the pipeline is genuinely overlapped, and the work to
 *       do is on the GPU side -- fewer pixels, less bandwidth, cheaper shaders.
 * </ul>
 *
 * <p>READ IT WITH VSYNC IN MIND. With vsync on, the CPU is blocked in the buffer
 * swap for whatever is left of the refresh interval, so the GPU gets time to
 * catch up for free and the share climbs towards 100% on any machine that is
 * comfortably fast. The number means "the CPU is the limit" only when the frame
 * rate is NOT sitting on the refresh rate. Measure with vsync off, or above the
 * refresh rate, exactly like every other measurement in this project.
 *
 * <p>=====================================================================
 * THE AUDIT THIS INSTRUMENT CAME OUT OF (2026-08-29)
 * =====================================================================
 *
 * <p>The question was "which of our calls block until the GPU is done". The
 * answer, from reading blaze3d's bytecode rather than guessing, is: NONE of
 * them.
 *
 * <ul>
 *   <li>No {@code glFinish}, {@code glFlush}, {@code glReadPixels},
 *       {@code glGetTexImage} or {@code glClientWaitSync} anywhere in the mod.
 *   <li>{@link GpuTimer} reads its query objects four frames late and only after
 *       {@code GL_QUERY_RESULT_AVAILABLE} says yes, so it never stalls.
 *   <li>{@code GlCommandEncoder.mapBuffer(buffer, false, true)} -- the call every
 *       uniform buffer in this mod goes through -- maps with
 *       {@code GL_MAP_WRITE_BIT | GL_MAP_UNSYNCHRONIZED_BIT} (34). The driver is
 *       explicitly told NOT to wait for the GPU, so those maps cannot stall
 *       either. That has a second consequence worth remembering: nothing
 *       protects a uniform buffer from being rewritten while the GPU is still
 *       reading last frame's copy of it.
 * </ul>
 *
 * <p>So "remove the blocking calls" has nothing left to remove, and the honest
 * next question is the one this class measures: where the frame's time actually
 * sits once nobody is blocking.
 */
public final class PipelineProbe {
   private static final double EMA_ALPHA = 0.1;
   /** Longer than any plausible frame: a hitch must not poison the average. */
   private static final long MAX_PLAUSIBLE_CPU_NANOS = 100000000L;

   /**
    * Latched once per frame rather than read per call, for the same reason
    * {@link GpuTimer} latches it: a config flip mid-frame would otherwise leave
    * a fence created with nothing to close it.
    */
   private static boolean enabled;
   private static boolean broken;
   /** The fence issued at the end of LAST frame's chain, waiting to be polled. */
   private static Fence pending;
   private static long cpuNanos;
   private static double cpuMsEma;
   /** Negative until the first fence has been polled -- "not known yet". */
   private static double caughtUpEma = -1.0;

   private PipelineProbe() {
   }

   /**
    * Call once per frame, before any {@link #mark}. Publishes what the previous
    * frame cost and polls the fence it left behind.
    */
   public static void beginFrame() {
      enabled = ResolutionScalerConfig.get().isPerformanceOverlayEnabled();
      if (!enabled) {
         // Switching the overlay off mid-session must not leave a sync object
         // alive in the driver for the rest of the run.
         closePending();
         cpuNanos = 0L;
         return;
      }

      if (cpuNanos > 0L && cpuNanos < MAX_PLAUSIBLE_CPU_NANOS) {
         double ms = cpuNanos / 1.0e6;
         cpuMsEma = cpuMsEma == 0.0 ? ms : cpuMsEma + EMA_ALPHA * (ms - cpuMsEma);
      }

      cpuNanos = 0L;
      if (pending != null && !broken) {
         try {
            // ZERO TIMEOUT: this asks, it never waits. A blocking wait here
            // would turn the instrument into the very stall it exists to look
            // for -- the same trap the GPU timer's ring avoids.
            double caughtUp = pending.signalled() ? 100.0 : 0.0;
            caughtUpEma = caughtUpEma < 0.0 ? caughtUp : caughtUpEma + EMA_ALPHA * (caughtUp - caughtUpEma);
         } catch (RuntimeException e) {
            fail(e);
         } finally {
            closePending();
         }
      }
   }

   /**
    * Start of a span of this mod's own render-thread work. Returns 0 when the
    * probe is off, which makes {@link #addCpu} a no-op without a second flag.
    */
   public static long mark() {
      return enabled && !broken ? System.nanoTime() : 0L;
   }

   /** End of a span opened by {@link #mark}. Spans add up across the frame. */
   public static void addCpu(long startNanos) {
      if (startNanos != 0L) {
         cpuNanos += System.nanoTime() - startNanos;
      }
   }

   /**
    * Drop the fence. Called once per frame, immediately after the last pass of
    * the upscale chain has been issued -- the point whose completion is the
    * thing worth asking about.
    */
   public static void fenceHere() {
      if (enabled && !broken && pending == null) {
         try {
            pending = GpuCompat.fence();
         } catch (RuntimeException e) {
            fail(e);
         }
      }
   }

   /** Smoothed CPU milliseconds this mod spends on the render thread per frame. */
   public static double cpuMillis() {
      return cpuMsEma;
   }

   /**
    * Share of frames, 0..100, in which the GPU had already finished this mod's
    * chain before the next frame started. Negative until the first fence has
    * been polled.
    */
   public static double caughtUpPercent() {
      return caughtUpEma;
   }

   public static boolean isAvailable() {
      return enabled && !broken;
   }

   /** Forget everything -- used when the upscaler is switched off entirely. */
   public static void reset() {
      closePending();
      cpuNanos = 0L;
      cpuMsEma = 0.0;
      caughtUpEma = -1.0;
   }

   private static void closePending() {
      if (pending != null) {
         try {
            pending.close();
         } catch (RuntimeException e) {
            fail(e);
         }

         pending = null;
      }
   }

   private static void fail(RuntimeException e) {
      broken = true;
      ResolutionScaler.LOGGER.info("ResolutionScaler: замер конвейера CPU/GPU недоступен ({})", e.toString());
   }
}
