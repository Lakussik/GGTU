package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScaler;
import neoggtu.resolutionscaler.compat.IrisCompat;
import neoggtu.resolutionscaler.compat.VersionCompat;
import com.mojang.blaze3d.pipeline.RenderTarget;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryStack;

/**
 * Puts the held real frame on the display in the MIDDLE of the next frame's
 * work, which is the whole point of the 2026-08-18 rewrite -- see the header of
 * {@link FramePacer} for why an end-of-frame present can never be spaced out.
 *
 * <p>=====================================================================
 * WHERE "THE MIDDLE OF THE FRAME" IS, AND WHY IT IS A RENDER PASS BOUNDARY
 * =====================================================================
 *
 * <p>Nothing in Minecraft calls a mod partway through a frame; the render loop
 * is one straight line of code, and the two obvious hook points -- before and
 * after the level render -- sit at roughly 10% and 85% of the work. Presenting
 * at 85% would leave gaps of 0.85 and 0.15 of a frame, which is judder with
 * extra steps.
 *
 * <p>SINCE 5.0.0 THERE CAN BE TWO IMAGES WAITING, not one: at 3x the cycle owes
 * the second synthetic frame a slot in, and the real frame two slots in. They
 * are a strict queue -- scene time only moves forwards -- so this class always
 * shows {@link FramePacer#midIndex()} and never picks.
 *
 * <p>But every draw in the game goes through a blaze3d RENDER PASS, and each one
 * ends in {@code GlCommandEncoder#finishRenderPass}. That gives a hook after
 * every pass in the frame -- dozens of them with a shaderpack loaded (shadow,
 * gbuffer, each deferred and composite stage), and enough without one -- spread
 * across the entire frame instead of bunched at its end. So the rule is simply
 * "present at the first pass boundary at or after the halfway mark".
 *
 * <p>=====================================================================
 * THE PRESENT IS NOT STATE NEUTRAL -- 2026-08-20
 * =====================================================================
 *
 * <p>The first cut of this class assumed a pass boundary was a safe instant by
 * construction, on the grounds that the next {@code createRenderPass} rebuilds
 * everything the present disturbs. That is true of VANILLA and it is exactly
 * why the bug below only appeared with a shaderpack.
 *
 * <p>What {@code GlCommandEncoder#presentTexture} actually does before its blit,
 * read out of the 1.21.11 bytecode:
 *
 * <pre>
 *   _disableScissorTest()
 *   _viewport(0, 0, presentedWidth, presentedHeight)
 *   _depthMask(true)
 *   _colorMask(true, true, true, true)
 * </pre>
 *
 * and it restores none of it. Vanilla does not care, because
 * {@code createRenderPass} unconditionally calls {@code _viewport} with its
 * target's size and sets {@code lastPipeline = null}, which forces
 * {@code applyPipelineState} (an early-out on an unchanged pipeline otherwise)
 * to re-issue both masks.
 *
 * <p>IRIS TURNS THAT OFF DURING THE SHADOW PASS. Its {@code MixinGlCommandEncoder}
 * redirects both of those calls:
 *
 * <pre>
 *   changeViewport:    if (ShadowRenderingState.areShadowsCurrentlyBeingRendered()) return;
 *   changeFramebuffer: same guard
 * </pre>
 *
 * because the shadow map has its own resolution and its own framebuffer, and
 * blaze3d would otherwise stamp the window's size over it on every pass. So
 * inside the shadow pass the viewport is set EXACTLY ONCE, by
 * {@code ShadowRenderer#setupShadowViewport}, and nothing re-establishes it.
 *
 * <p>A present landing there therefore replaced a (say) 2048x2048 shadow
 * viewport with the 2560x1440 window one for the remainder of the shadow render:
 * most of the shadow geometry then fell outside the shadow map and the frame's
 * dynamic shadows came out missing or wrong. Because the halfway mark falls at a
 * different pass every frame, it hit SOME frames -- which is precisely the
 * "shadows flicker and drop out with shaderpacks" report.
 *
 * <p>Two independent guards now, deliberately not one:
 *
 * <ol>
 *   <li>The present skips pass boundaries inside the shadow pass entirely and
 *       waits for the next one. The frame is still shown, a little off centre.
 *   <li>Whatever boundary it does use, the four pieces of state above plus both
 *       framebuffer bindings are snapshotted and put back. This is what covers
 *       the passes Iris drives itself (deferred/composite), which likewise set a
 *       viewport once and then draw repeatedly, and it is cheap: a handful of
 *       glGet calls once per frame.
 * </ol>
 *
 * <p>WHY NOT {@code Window#updateDisplay}: that also calls
 * {@code DynamicUniforms#reset} and {@code LevelRenderer#endFrame} and polls
 * window events. All three are end-of-frame bookkeeping, and running them in
 * the middle of a frame would discard uniforms the frame is still using and let
 * a window resize land mid-render. The extra present needs the buffer swap and
 * nothing else, so it calls glfwSwapBuffers directly.
 *
 * <p>=====================================================================
 * A BLIT IS NOT A PRESENT -- THE FROZEN SCREEN, 2026-09-04
 * =====================================================================
 *
 * <p>Read out of the bytecode of both versions, because the whole defect lives
 * in the gap between two vanilla calls:
 *
 * <pre>
 *   Minecraft#runTick / #renderFrame:
 *     mainTarget.blitToScreen()   -- draws into the BACK buffer, no swap
 *     ...
 *     Window#updateDisplay -> RenderSystem#flipFrame -> glfwSwapBuffers
 * </pre>
 *
 * <p>So the end-of-cycle synthetic frame used to be blitted by
 * {@link FramePresentHook} and left sitting in the back buffer, unpublished,
 * until vanilla swapped at the very end of the loop. Between those two points
 * sits {@link FramePacer#awaitNextCycle}, and since 2026-08-30 that park PUTS
 * IMAGES ON THE DISPLAY ITSELF ({@code parkThroughMids}) -- each one a blit over
 * that same back buffer plus a swap of its own. Two things then went wrong at
 * once, both of them invisible in any counter:
 *
 * <ol>
 *   <li>the synthetic frame was overwritten before it was ever swapped, so the
 *       image generation had just built was thrown away;
 *   <li>vanilla's swap at the end of the loop then published a buffer that
 *       NOTHING had drawn into this cycle. With a flipping swap chain the pair
 *       of buffers simply alternates, so that one is the same stale image every
 *       single cycle -- it is never drawn into again.
 * </ol>
 *
 * <p>THAT IS THE "SCREEN FREEZES BUT A THIN BAND STILL MOVES" REPORT. The
 * display spends nearly the whole refresh scanning out the stale buffer and only
 * the microseconds between the mid present's swap and vanilla's swap scanning
 * out the fresh one, which is exactly one narrow band of scanlines, at a fixed
 * height because the pacer is grid-locked. It needs a mid present to fall
 * between the blit and vanilla's swap, i.e. {@code earlyUntil} past a mid
 * deadline, i.e. a frame much shorter than a slot -- HIGH FRAME RATE, an empty
 * scene, exactly where the player saw it. Turning back towards a heavy scene
 * makes the park end before the deadline and everything is well again.
 *
 * <p>=====================================================================
 * THE SWAP IS NOT A COST, IT IS A PIN -- TRIED AND MEASURED, 2026-09-05
 * =====================================================================
 *
 * <p>The per-position breakdown in {@link PresentPacing} showed the THIRD swap of
 * a 3x cycle blocking 6 ms at 22 real fps while the first two blocked 0.1 ms, so
 * the image it carried landed 6 ms late and took those 6 ms out of the gap
 * behind it (gaps 8.7 / 14.9 / 20.8 in a cycle asking for 14.8 everywhere). The
 * obvious reading was that a present costs time and the park should start it
 * that much early. A build did exactly that, with the head start taken from a
 * per-position average of the block and capped at half a slot.
 *
 * <p>IT BOUGHT NOTHING, AND THE LOG SAID SO IN ONE COLUMN. The head start was
 * 7.8 ms; the block grew from 6.1 ms to 15.3 ms; the image did not move. Across
 * the two builds it was ASKED for at 0.50 and at 0.67 of the cycle and RETURNED
 * at 0.80 and 0.83 of it -- the driver releases that swap at an instant of its
 * own, and asking earlier only makes it wait longer.
 *
 * <p>So the third image of a below-grid cycle is PINNED at roughly 0.8 of the
 * cycle and cannot be moved from here. What is still free is where the OTHER
 * images go, and the cycle-end present is the one with slack in front of it:
 * see {@link FramePacer#awaitPresentSlot}.
 *
 * <p>THE FIX IS TO OWN THE SWAP. The cycle's end-of-loop image is published here
 * ({@link #presentCycleEnd}) at its own instant, swap included, like every other
 * image; vanilla's now-redundant swap is skipped by {@code FrameSwapMixin},
 * which asks {@link #takeWindowSwapped}. The alternative -- re-blitting the last
 * image so vanilla has something fresh to publish -- was rejected: that swap
 * lands one frame-time before the next cycle's present and would sometimes steal
 * its refresh, which is the very unevenness this class exists to remove.
 */
public final class FramePresenter {
   /**
    * Belt and braces: the present itself is a framebuffer blit, not a render
    * pass, so it cannot re-enter the hook -- but a future change to blaze3d's
    * present path could, and re-entering would swap twice in the same instant.
    */
   private static boolean presenting;
   private static boolean loggedFailure;
   private static boolean loggedShadowSkip;
   private static boolean loggedCycleEndFailure;
   /**
    * Set when this frame's end-of-loop image has already been swapped out here,
    * which makes vanilla's own end-of-frame swap redundant. Consumed once per
    * frame by {@code FrameSwapMixin}; see the header for what publishing an
    * undrawn back buffer looks like on screen.
    */
   private static boolean windowSwapped;
   /**
    * How long the driver held the render thread inside the buffer swaps since
    * this was last read -- the SLACK, and the whole basis of the below-grid
    * pacing in {@link FramePacer#awaitNextCycle}.
    *
    * <p>When the GPU is the bottleneck the render thread issues a frame's
    * commands in a fraction of the frame and then stands still inside the
    * driver, waiting for the queue to drain. That wait is dead time the mod
    * could have been spacing images out in, and until it was measured there was
    * no way to tell it apart from a CPU that genuinely had nothing left to give.
    * Two nanoTime reads around a call the mod already makes.
    */
   private static long swapBlockedNanos;
   /**
    * When the last MID image reached the display, from whichever path put it
    * there. {@link FramePacer#awaitPresentSlot} measures the cycle's last gap
    * from here, and it has to be every path rather than only the parked one: a
    * mid served by a render pass boundary or by the flush left the anchor stale,
    * the hold then saw an instant long past and skipped, and that cycle's last
    * gap collapsed. In the first run of the hold that was 4 ms against a 15.7 ms
    * slot in roughly two cycles out of five -- the gap's own min/max said so,
    * 3.4 to 15.7 with the maximum landing exactly on the slot.
    */
   private static long lastMidPresentNanos;
   /** Set around a present the pass map asked for, so the log can tell planned images from the rest. */
   private static boolean presentingByPlan;

   private static final int[] savedViewport = new int[4];
   private static final int[] savedScissorBox = new int[4];
   private static final boolean[] savedColorMask = new boolean[4];
   private static boolean savedScissorEnabled;
   private static boolean savedDepthMask;
   private static int savedDrawFbo;
   private static int savedReadFbo;

   private FramePresenter() {
   }

   /**
    * Called at the end of every render pass in the frame. Everything about this
    * is arranged to be nearly free in the overwhelmingly common case where there
    * is nothing to present: one static boolean read, and the clock is only read
    * once a frame actually has a held frame waiting.
    */
   public static void onRenderPassFinished() {
      if (presenting || !GpuCompat.onRenderThread()) {
         return;
      }

      // THE MAP, THEN THE THROTTLE, THEN THE DECISION -- 2026-09-26. Below the
      // grid every boundary is timed on the GPU and each image goes out at the
      // ordinal the last measured cycle puts nearest its share (see
      // PassTimeline); that plan does not depend on timing on this side at
      // all, so it is asked first and answers alone. The throttle still holds
      // the render thread close to the GPU, for latency. Without a plan -- the
      // first cycles, no timestamps, the switch off -- the rules below apply as
      // they did.
      boolean shadows = PassTimeline.isRecording() && IrisCompat.areShadowsBeingRendered();
      int planned = PassTimeline.onPassBoundary(!shadows);
      int timeline = FrameThrottle.onPassBoundary();
      if (planned != PassTimeline.NO_PLAN) {
         // More than one image can be owed at one boundary when the frame has
         // too few of them; they still go out in order.
         while (planned == PassTimeline.PRESENT && FramePacer.isMidPending()) {
            presentingByPlan = true;
            try {
               if (!presentGuarded()) {
                  break;
               }
            } finally {
               presentingByPlan = false;
            }

            planned = PassTimeline.decideAgain();
         }

         return;
      }

      if (timeline == FrameThrottle.OFF_TIMELINE && FrameThrottle.isActive()) {
         // Throttling, but this boundary came too soon after the last marked
         // one to be marked itself. The decision waits for the next one, a
         // fraction of a millisecond away.
         return;
      }

      presentIfDue(timeline);
   }

   /**
    * The mid present, if one is owed right now -- judged on the throttled
    * timeline when there is one, by the CPU clock otherwise.
    */
   private static void presentIfDue(int timeline) {
      if (!FramePacer.isMidPending() || presenting) {
         return;
      }

      boolean due = timeline == FrameThrottle.OFF_TIMELINE ? FramePacer.isMidDue() : FramePacer.isMidDueOnTimeline(timeline);
      if (!due) {
         return;
      }

      presentGuarded();
   }

   /**
    * The mid present at a render pass boundary, behind the two guards every
    * boundary path needs.
    *
    * @return whether the image went out; false if a guard held it back
    */
   private static boolean presentGuarded() {
      // IS MINECRAFT ACTUALLY IN THE MIDDLE OF A FRAME. This hook fires at the end
      // of EVERY render pass, and not all of them belong to one: a resource
      // reload, and above all the shutdown sequence, draw too. On 26.2 that
      // distinction is load-bearing rather than tidy -- presenting there takes an
      // image out of the window surface that no frame will ever hand back, and it
      // killed the client on quit with "Cannot close a surface while it is
      // acquired" (2026-09-07). The older versions always say yes. See
      // VersionCompat#canPresentMidFrame.
      if (!VersionCompat.canPresentMidFrame()) {
         return false;
      }

      // Ordered last on purpose: it is the only check here that can reach into
      // another mod, and by this point it runs at most a few times per frame.
      //
      // =====================================================================
      // WHY THE SHADOW SKIP IS NOW BOUNDED -- THE 3x JUDDER, 2026-09-03
      // =====================================================================
      //
      // Waiting for the shadow pass to end is free at 2x and ruinous at 3x, and
      // the difference is pure arithmetic. At 2x the one mid present is due half
      // a cycle in, i.e. in the MIDDLE of the frame's work, long after the pack
      // has finished its shadow map. At 3x the first of two is due a slot in --
      // barely after the work begins -- which is exactly where a shaderpack
      // renders shadows. So on every single cycle that image was held back until
      // the shadow pass ended and then went out late, while the second one, due
      // deeper into the frame, went out on time. One late image and one punctual
      // one per cycle is not a slower cadence, it is an UNEVEN one, and uneven is
      // what the eye reads as judder. That is why 3x felt worse than 2x while the
      // counter showed a perfect 165 = 55 x 3.
      //
      // The skip is kept where it is free and dropped where it costs the cadence:
      // an image that is not yet meaningfully late waits for the shadow pass as
      // before, one that is already half a slot overdue goes out inside it. What
      // makes that safe is the SECOND guard, which was always the real one -- the
      // viewport, scissor box and enable, both write masks and both framebuffer
      // bindings are read back from GL and restored around the present. The skip
      // was added alongside it in 2026-08-20 and neither was ever tested without
      // the other; the reason it was needed is that Iris redirects blaze3d's own
      // viewport call during the shadow pass, and restoreState does not go
      // through blaze3d's redirected path -- it writes GlStateManager directly.
      //
      // IF SHADOWS FLICKER OR DROP OUT WITH A PACK, THIS BOUND IS THE CAUSE and
      // reverting it is one condition. The overlay's "shadows/s" counter is how
      // to tell whether it is doing anything at all: it should fall to near zero
      // on 3x while the "even %" rises.
      if (IrisCompat.areShadowsBeingRendered() && !FramePacer.isMidBadlyLate()) {
         // Counted, not just skipped: this was the leading suspect for 3x
         // judder, and a suspect nobody measured is a suspect nobody can clear.
         PresentPacing.noteShadowDefer();
         if (!loggedShadowSkip) {
            loggedShadowSkip = true;
            ResolutionScaler.LOGGER
               .info("ResolutionScaler: показ настоящего кадра сдвинут за проход теней шейдерпака — внутри него Iris не восстанавливает вьюпорт, и показ ломал бы карту теней");
         }

         return false;
      }

      present();
      return true;
   }

   /**
    * A safe instant BETWEEN frames -- inside {@code Minecraft#runTick}, before the
    * frame is rendered at all. Called only from version-specific injections that
    * know they are at such a point; see the 26.2 {@code TickPresentMixin} for the
    * measurements that made this necessary and for why presenting here is legal.
    *
    * <p>Two guards fewer than {@link #onRenderPassFinished}, and both absences are
    * deliberate. There is no shadow-pass test because no shaderpack stage is in
    * progress between frames. And there is no "is the window surface holding an
    * image" test because that question means "is Minecraft mid-frame", which here
    * is answered no by construction: the present takes its own image and gives it
    * straight back, leaving the surface exactly as {@code renderFrame} expects it.
    *
    * <p>No EARLY rule either: that exists to make the best of a boundary pattern
    * with holes in it, and this is the mechanism that fills the holes. An image is
    * shown here when it is due, and not before.
    */
   public static void onTickPoint(boolean knownOutsideFrame) {
      if (presenting || !FramePacer.isMidPending()) {
         return;
      }

      if (knownOutsideFrame) {
         // SAID, NOT ASSUMED, and only where it is true by construction: these
         // sites sit in runTick BEFORE renderFrame is called. The present path
         // needs the answer before it decides whether to take another image from
         // the window surface, and saying it here as well as at the frame's own
         // RETURN makes the flag self-healing -- a renderFrame that threw never
         // cleared it, and a stale "yes" would freeze the client.
         FramePresentHook.setInRenderFrame(false);
      } else if (FramePresentHook.isInRenderFrame()) {
         // The task queue is also drained from INSIDE a frame. Presenting there
         // is the mid-frame case, which the render pass boundaries already
         // handle correctly -- and clearing the flag here would tell that path
         // it was between frames, cost it its re-acquire, and lose the frame.
         return;
      }

      // Not while the pass map has a plan: this point judges by the CPU clock,
      // and an image sent here lands right behind the cycle-end image on the
      // GPU -- the plan knows where it belongs and puts it there.
      if (!GpuCompat.onRenderThread() || PassTimeline.isPlanning() || !FramePacer.isMidDue()) {
         return;
      }

      PresentPacing.noteTickPoint();
      present();
   }

   /**
    * Show every held image that never reached its slot, IN ORDER, before
    * anything newer goes out. Happens when the frame had no pass boundary after
    * the slot -- then the images are adjacent for that one cycle, exactly as the
    * old pacer always was, which is a lost opportunity and not a glitch. What
    * must NOT happen is skipping them: dropping the held real frame would step
    * the scene backwards on the next synthetic one, and dropping a synthetic one
    * out of order would show a later phase before an earlier one.
    */
   public static void flushPending() {
      // COUNTED HERE AND NOWHERE ELSE. "Unplaced" means an image that reached the
      // top of the next cycle still owed, so it goes out adjacent to another one
      // and the display sees one image where it was charged for two. Counting it
      // where the below-grid park gives up instead -- which is what this did until
      // 2026-09-07 -- reported every image as unplaced even when the framerate
      // limiter went on to place it perfectly, which is the opposite of the truth.
      if (FramePacer.isMidPending()) {
         PresentPacing.noteUnplaced(FramePacer.pendingMidCount());
      }

      while (FramePacer.isMidPending() && !presenting) {
         present();
      }
   }

   /**
    * Put out exactly the next image owed, called by {@link FramePacer} from
    * inside its wait at that image's own instant -- see that class's header for
    * why the wait is the right place for the ones no render pass can reach.
    *
    * <p>No shadow-pass guard here, unlike {@link #onRenderPassFinished}: this
    * runs between frames, with no render pass open and no shaderpack stage in
    * progress. The state save/restore stays anyway, because the present clobbers
    * viewport and both write masks either way and the next frame is entitled to
    * find the driver as it left it.
    */
   public static void presentOne() {
      if (FramePacer.isMidPending() && !presenting) {
         present();
      }
   }

   /**
    * Publish the image that ENDS the cycle -- the synthetic frame the render loop
    * has just built -- at the instant the pacer released it, swap included.
    *
    * <p>Called instead of a bare {@code blitToScreen()}, and the difference is
    * the whole of the 2026-09-04 fix: a blit only fills the back buffer, and
    * anything that swaps before vanilla does both discards this image and leaves
    * vanilla publishing a buffer nobody drew into. The header has the full
    * account, including why the display then freezes with one live band.
    *
    * <p>No state save/restore, unlike the two paths above: this runs at exactly
    * the point vanilla's own blit used to, with no render pass open and nothing
    * after it but the end-of-frame bookkeeping.
    *
    * @return whether the image reached the display, i.e. whether vanilla's swap
    *         is now redundant. False means nothing was published and vanilla
    *         must swap as it always did.
    */
   public static boolean presentCycleEnd(RenderTarget frame) {
      if (frame == null) {
         return false;
      }

      try {
         VersionCompat.blitToScreen(frame);
         // Behind the blit, in front of the swap: the GPU writes its clock here
         // the moment this image is complete. See PresentClock. The same instant
         // opens the next cycle on the pass map; see PassTimeline.
         PresentClock.stamp(PresentPacing.SLOT_CYCLE_END);
         PassTimeline.onCycleEnd();
         if (!swapWindow(PresentPacing.SLOT_CYCLE_END)) {
            return false;
         }

         // The images still owed this cycle go to the present thread, which waits
         // for THIS swap to reach the screen before placing them. See
         // AsyncPresenter.
         AsyncPresenter.ensureStarted();
         AsyncPresenter.onCycleEndSwapped();
         windowSwapped = true;
         PresentPacing.onPresented(PresentPacing.SLOT_CYCLE_END);
         return true;
      } catch (Throwable t) {
         // Same rule as the mid present: a failed present must not take the
         // frame down. Leaving the flag clear hands the swap back to vanilla,
         // which is the pre-5.0.0 path and still shows the blitted image.
         if (!loggedCycleEndFailure) {
            loggedCycleEndFailure = true;
            ResolutionScaler.LOGGER.warn("ResolutionScaler: не удалось показать кадр в конце цикла — показ вернётся к обычному порядку Minecraft", t);
         }

         return false;
      }
   }

   /**
    * Whether the mod has already put this frame's image on the display, in which
    * case vanilla's end-of-frame swap has nothing left to publish and must be
    * skipped. Reading it consumes it, so exactly one vanilla swap is skipped per
    * present made here.
    */
   public static boolean takeWindowSwapped() {
      boolean swapped = windowSwapped;
      windowSwapped = false;
      return swapped;
   }

   /**
    * Drop the flag at the START of the end-of-frame present, so a frame can never
    * inherit the previous one's answer.
    *
    * <p>It matters on 26.2 alone, and there it is load-bearing: vanilla's publish
    * is guarded by {@code windowSurface.isAcquired()}, which is false on exactly
    * the frames where this class has already published -- so the redirect that
    * consumes the flag does not run on those frames, and a stale {@code true}
    * would suppress the NEXT frame's swap, leave its surface acquired, and make
    * every {@code renderFrame} after it return without drawing. A frozen client
    * from one boolean.
    */
   public static void clearWindowSwapped() {
      windowSwapped = false;
   }

   /**
    * Slack accumulated since the last call, in nanoseconds, and cleared by it.
    * Read once per cycle by {@link FramePacer#onFrameBoundary}.
    *
    * <p>ONLY THE MOD'S OWN SWAPS ARE IN HERE. The real-only fallback paths in
    * {@link FramePresentHook} still let vanilla swap, so their block is invisible
    * -- which is correct rather than a gap: those frames have no held image to
    * place, so there is nothing for the slack to buy.
    */
   public static long takeSwapBlockedNanos() {
      long blocked = swapBlockedNanos;
      swapBlockedNanos = 0L;
      return blocked;
   }

   /** When the last mid image reached the display; 0 before the first one. */
   public static long lastMidPresentNanos() {
      return lastMidPresentNanos;
   }



   /**
    * @param slotId where in the cycle this image sits, for the pacing
    *               breakdown: 0 ends the cycle, 1 and 2 are the mid presents.
    */
   private static boolean swapWindow(int slotId) {
      Minecraft mc = Minecraft.getInstance();
      if (mc == null || mc.getWindow() == null) {
         return false;
      }

      long start = System.nanoTime();
      VersionCompat.swapBuffers(mc);
      long blocked = System.nanoTime() - start;
      swapBlockedNanos += blocked;
      // The same nanoseconds, kept a second time BY POSITION. The sum above is
      // the pacer's budget and cannot tell which present paid it, and that is
      // exactly the question the park's schedule turns on -- see PresentPacing.
      PresentPacing.noteSwapBlock(slotId, blocked);
      return true;
   }

   private static void present() {
      presenting = true;

      try {
         // Read once and reused for the pacing breakdown: clearMidPending in the
         // finally block below moves it, so asking again afterwards would file
         // the image under the position of the NEXT one.
         int slotId = FramePacer.midIndex() + 1;
         RenderTarget held = FrameGenerator.pendingFrame(FramePacer.midIndex());
         if (held == null) {
            return;
         }

         saveState();

         try {
            VersionCompat.blitToScreen(held);
            PresentClock.stamp(slotId);
            swapWindow(slotId);

            // Immediately after the swap and before the state restore: the
            // instant being measured is when the image was handed over, not
            // when the bookkeeping around it finished.
            lastMidPresentNanos = System.nanoTime();
            PresentPacing.onPresented(slotId);
            if (PassTimeline.isRecording()) {
               PassTimeline.notePresented(presentingByPlan);
            }
         } finally {
            restoreState();
         }
      } catch (Throwable t) {
         // A failed extra present must never take the frame down with it: the
         // real frame is still in the pipeline and the loop can carry on
         // without the smoothing.
         if (!loggedFailure) {
            loggedFailure = true;
            ResolutionScaler.LOGGER.warn("ResolutionScaler: не удалось показать удержанный кадр в середине кадра — генерация продолжит работать без разноса по времени", t);
         }
      } finally {
         // ALWAYS advances, including on the null and the failure paths: leaving
         // the queue where it is would spin flushPending forever on an image that
         // cannot be shown.
         FramePacer.clearMidPending();
         presenting = false;
      }
   }

   /**
    * Read the real GL state rather than blaze3d's caches: a shaderpack sets some
    * of this behind GlStateManager's back, and the point here is to leave the
    * driver exactly as it was found.
    */
   private static void saveState() {
      // WHAT ELSE THIS VERSION'S PRESENT DISTURBS. Empty on the three Fabric
      // lines, where the list below is complete; on MinecraftForge 1.20.1 a blit
      // is a shader draw that also switches blending and the depth test off and
      // replaces the one global projection matrix. See GpuCompat#saveVersionState.
      GpuCompat.saveVersionState();

      try (MemoryStack stack = MemoryStack.stackPush()) {
         IntBuffer ints = stack.mallocInt(4);
         GL11.glGetIntegerv(GL11.GL_VIEWPORT, ints);
         savedViewport[0] = ints.get(0);
         savedViewport[1] = ints.get(1);
         savedViewport[2] = ints.get(2);
         savedViewport[3] = ints.get(3);

         GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, ints);
         savedScissorBox[0] = ints.get(0);
         savedScissorBox[1] = ints.get(1);
         savedScissorBox[2] = ints.get(2);
         savedScissorBox[3] = ints.get(3);

         ByteBuffer bytes = stack.malloc(4);
         GL11.glGetBooleanv(GL11.GL_COLOR_WRITEMASK, bytes);
         savedColorMask[0] = bytes.get(0) != 0;
         savedColorMask[1] = bytes.get(1) != 0;
         savedColorMask[2] = bytes.get(2) != 0;
         savedColorMask[3] = bytes.get(3) != 0;
      }

      savedScissorEnabled = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
      savedDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
      savedDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
      savedReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
   }

   /**
    * Written back through GlStateManager, not raw GL: its scissor/depth/colour
    * setters are caching, so restoring behind them would leave blaze3d believing
    * the state the present left rather than the state the frame is in, and the
    * next redundant-looking call would be skipped.
    */
   private static void restoreState() {
      GpuCompat.bindFramebuffer(GL30.GL_READ_FRAMEBUFFER, savedReadFbo);
      GpuCompat.bindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, savedDrawFbo);
      GpuCompat.viewport(savedViewport[0], savedViewport[1], savedViewport[2], savedViewport[3]);
      GpuCompat.scissorBox(savedScissorBox[0], savedScissorBox[1], savedScissorBox[2], savedScissorBox[3]);
      GpuCompat.scissorTest(savedScissorEnabled);

      GpuCompat.depthMask(savedDepthMask);
      GpuCompat.colorMask(savedColorMask[0], savedColorMask[1], savedColorMask[2], savedColorMask[3]);

      // LAST, and empty on every version but MinecraftForge 1.20.1: see saveState.
      GpuCompat.restoreVersionState();
   }
}
