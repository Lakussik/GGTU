package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScalerConfig;
import neoggtu.resolutionscaler.compat.RendererNotice;
import neoggtu.resolutionscaler.compat.VersionCompat;
import com.mojang.blaze3d.pipeline.RenderTarget;
import org.lwjgl.opengl.GL32C;

/**
 * The end-of-frame present, replaced wholesale.
 *
 * <p>WHAT CHANGED ON 2026-08-18 AND WHY IT HAD TO. This used to blit the
 * synthetic frame, park, and then let vanilla blit the real one, so both frames
 * left for the display within a fraction of a millisecond of each other and the
 * extra one was overwritten before it was ever scanned out. Below half the
 * refresh rate the parking was arithmetically zero -- "55 + 55 = 110" in the
 * counter, 55 to the eye. The full derivation is in FramePacer.
 *
 * <p>Now the synthetic frame takes this slot and the REAL frame is held, to be
 * presented halfway through the next frame's work by FramePresenter. Ordering
 * stays correct because the synthetic frame is the midpoint of N-1 and N and
 * therefore belongs BEFORE N: the display sequence is
 *
 * <pre>   ... real N-1 (mid frame N) , synthetic N-1..N (end of frame N) , real N
 *   (mid frame N+1) , synthetic N..N+1 (end of frame N+1) ...</pre>
 *
 * with a constant half-cycle between consecutive presents, in wall clock and in
 * scene time alike.
 *
 * <p>2026-08-20 added the one wait back below. It is NOT the old parking: it
 * stretches the whole cycle, both gaps together, which only became possible once
 * there was a present in the middle to stretch around. Its effect is to put the
 * cycle on the refresh grid when the machine is fast enough for that, and to do
 * nothing at all when it is not. See FramePacer.
 *
 * <p>=====================================================================
 * WHY THIS IS A PLAIN METHOD AND THE MIXIN IS PER VERSION -- 2026-08-22
 * =====================================================================
 *
 * <p>The call this replaces is {@code RenderTarget.blitToScreen()}, and it did
 * not change between the two Minecraft versions. WHERE IT IS CALLED FROM did:
 * 1.21.11 blits from {@code Minecraft.runTick}, and 26.1.2 moved that half of
 * the frame into a new {@code Minecraft.renderFrame(boolean)}. A Redirect names
 * its enclosing method, so that one string is the whole difference -- and it is
 * a string, so nothing catches it at compile time. The port built cleanly and
 * the client died on startup with
 *
 * <pre>   Critical injection failure: Redirector resolutionScaler$present ...
 *   failed injection check, (0/1) succeeded. Scanned 0 target(s).</pre>
 *
 * <p>which is this project's standard mixin failure mode and the reason the
 * logic lives here rather than in the mixin: the version-specific file is now
 * six lines with nothing in it worth reading twice.
 */
public final class FramePresentHook {
   /**
    * Whether the render loop is inside this hook, i.e. past the point where
    * Minecraft has finished drawing and is publishing the frame.
    *
    * <p>ONLY 26.2 ASKS, and only because presenting there is an explicit
    * acquire/blit/present triple on a {@code GpuSurface} instead of a buffer swap.
    * A present made from HERE must leave the surface empty, because vanilla is
    * about to end the frame and a still-acquired surface makes the next
    * {@code renderFrame} return without drawing at all; a present made in the
    * MIDDLE of a frame must take a new image straight away, because vanilla has
    * yet to reach its own blit and skips it if the surface is empty. Same call,
    * opposite requirement, and the only thing that tells them apart is where in
    * the frame it happened. The full derivation is in the 26.2
    * {@code VersionCompat#swapBuffers}.
    */
   private static boolean inEndOfFramePresent;
   /**
    * Whether the render loop is inside {@code Minecraft#renderFrame} at all.
    *
    * <p>ALSO 26.2 ONLY, and it is the other half of the same question. The
    * re-acquire that {@link #inEndOfFramePresent} guards exists because a present
    * made in the MIDDLE of a frame consumes the image vanilla took at the top of
    * that frame, and vanilla's own blit is gated on the surface still holding one.
    * A present made BETWEEN frames -- at one of the tick points, or during the
    * shutdown sequence -- consumes nothing of vanilla's and must take nothing
    * back: the next {@code renderFrame} returns at its first instruction if it
    * finds the surface acquired, and {@code Minecraft#close} throws outright.
    *
    * <p>Both failures have been seen. "Cannot close a surface while it is
    * acquired" on quitting the game, twice: once because a render pass boundary
    * during shutdown presented and re-acquired (fixed by
    * {@code VersionCompat#canPresentMidFrame}), and once because the tick points
    * added on 2026-09-07 did the same from outside any frame. The first fix asked
    * "is the surface acquired", which answers "is Minecraft mid-frame" only by
    * accident; this flag answers it directly.
    */
   private static boolean inRenderFrame;
   /**
    * Whether the frame has already published its image, i.e. whether vanilla's
    * blit and present are behind us even though {@code renderFrame} has not
    * returned. Between those two points -- the frame's own present at offset 706
    * and its return -- sits {@code FramerateLimiter#limitDisplayFPS}, which is
    * where this mod now places its images, and an image taken there would be held
    * with nothing left in the frame to publish it.
    */
   private static boolean pastFramePresent;

   private FramePresentHook() {
   }

   /**
    * Whether a present made right now may take ANOTHER image from the window
    * surface afterwards. True in exactly one situation -- inside a frame, before
    * that frame has published anything -- because that is the only time something
    * is still going to consume it.
    *
    * <p>Every other case has cost a crash or a freeze: between frames and during
    * shutdown ({@code Minecraft#close} throws "Cannot close a surface while it is
    * acquired"), inside the end-of-frame present, and inside the framerate
    * limiter, which runs after the frame has already published.
    */
   public static boolean mayTakeAnotherImage() {
      return inRenderFrame && !inEndOfFramePresent && !pastFramePresent;
   }

   /** @see #pastFramePresent */
   public static void setPastFramePresent(boolean past) {
      pastFramePresent = past;
   }

   /** @see #inEndOfFramePresent */
   public static boolean isInEndOfFramePresent() {
      return inEndOfFramePresent;
   }

   /** @see #inRenderFrame */
   public static boolean isInRenderFrame() {
      return inRenderFrame;
   }

   /**
    * Set from the version-specific hooks that bracket the frame. Also cleared by
    * the tick points, which by construction run outside a frame: a
    * {@code renderFrame} that throws never reaches its own RETURN, and a flag
    * stuck true would turn the very next present into the freeze it exists to
    * prevent.
    */
   public static void setInRenderFrame(boolean inFrame) {
      inRenderFrame = inFrame;
   }

   /**
    * Called instead of the vanilla {@code mainTarget.blitToScreen()}.
    *
    * <p>GUARDED, AND THIS IS THE ONE PLACE THAT MOST NEEDS IT: vanilla's own
    * blit is gone here, replaced by this method, so anything that throws below
    * does not merely skip an effect -- it means the frame never reaches the
    * display. The fallback is therefore the vanilla call itself, and the mod
    * switches its effects off for the session rather than failing again every
    * frame. See {@link FailSafe}.
    */
   public static void present(RenderTarget mainTarget) {
      // CLEARED HERE RATHER THAN ONLY WHERE IT IS READ. The flag says "the mod
      // has already published this frame, so vanilla's swap is redundant", and
      // FrameSwapMixin consumes it -- but on 26.2 vanilla's publish sits behind
      // an isAcquired() test of its own, so on exactly the frames the flag is set
      // that redirect never runs and the flag would survive into the NEXT frame
      // and suppress a swap that was needed. One assignment closes that off on
      // every version; see FramePresenter#takeWindowSwapped.
      FramePresenter.clearWindowSwapped();
      inEndOfFramePresent = true;
      // FIRST, before anything below writes the window or the images' textures:
      // whatever the present thread still owes from the last cycle goes out, and
      // this thread's GPU queue is made to wait for it. Every path below --
      // generation, real-only, the fail-safe -- is behind this line.
      try {
         // Waiting for the other thread is not this frame's work; left in, it
         // would read as a slower machine and push AUTO to a higher multiplier.
         FramePacer.noteParked(AsyncPresenter.drain());
      } catch (Throwable ignored) {
         // Nothing to order against if the other thread is gone.
      }
      // Said once per session, and said HERE for the same reason FailSafe's
      // message is: this method runs every frame whether the mod's effects are on
      // or off, so it is the one place that is guaranteed to be reached while a
      // player exists to read it. Costs one static boolean read afterwards.
      RendererNotice.notifyPlayerIfNeeded();

      try {
         if (FailSafe.isTripped()) {
            VersionCompat.blitToScreen(mainTarget);
            FailSafe.notifyPlayerIfNeeded();
            return;
         }

         try {
            presentGenerated(mainTarget);
         } catch (Throwable t) {
            FailSafe.trip("показ кадра", t);
            // The frame still has to go out, and vanilla's way of doing that is
            // exactly what this method replaced.
            try {
               VersionCompat.blitToScreen(mainTarget);
            } catch (Throwable ignored) {
               // Nothing further can be done for this one frame; the next one
               // takes the tripped path above.
            }
         }
      } finally {
         inEndOfFramePresent = false;
         // The hand pose captured during this frame becomes "the previous one";
         // every frame, generated or not, so a pair is never two frames apart.
         HandMotion.endFrame();
      }
   }

   private static void presentGenerated(RenderTarget mainTarget) {
      // Said here rather than at the moment of failure: this runs once a frame
      // with a player on screen, which the failure itself may not have.
      FailSafe.notifyPlayerIfNeeded();
      ResolutionScalerConfig config = ResolutionScalerConfig.get();
      if (!config.isFrameGenerationEnabled()) {
         FrameGenerator.releaseBuffers();
         FramePacer.reset();
         FrameGenStats.recordRealOnly();
         VersionCompat.blitToScreen(mainTarget);
         return;
      }

      // Anything this cycle still owes goes out FIRST, before anything newer:
      // dropping it would lose a real frame and step the scene backwards on the
      // next synthetic one, and it has to happen before generate() below
      // overwrites the very textures those images live in.
      //
      // It is the pacer's job rather than a bare flush because an image may still
      // be owed a slot in the future -- with the low-latency split off the whole
      // wait sits after this point, so a cycle that finished early reaches here
      // with its mid presents still ahead of them. The pacer parks to each one.
      FramePacer.drainMidPresents();
      FramePacer.onFrameBoundary();

      // Generating is pointless when the renderer already fills the display on
      // its own. OFF by default -- switching a feature off underneath the player
      // who just switched it on is its own defect -- so by default the pacer
      // only reports the situation once in the log.
      boolean worthwhile = FramePacer.generationWorthwhile();
      if (config.isFrameGenAutoDisable() && !worthwhile) {
         FrameGenStats.recordRealOnly();
         VersionCompat.blitToScreen(mainTarget);
         PresentClock.stamp(PresentPacing.SLOT_CYCLE_END);
         PresentPacing.onPresented();
         return;
      }

      // How many synthetic frames this cycle owes, decided in onFrameBoundary
      // above and then fixed for the whole cycle: the generator, the arming and
      // the counter all have to agree, and asking three times would let the
      // answer change underneath them.
      // Timed as one span with the copy below: together they are what frame
      // generation costs the GPU per cycle, the number "generation eats
      // performance" has to be answered with.
      // And the same span on the GPU's clock, every cycle and whatever the
      // overlay says: AUTO needs what one synthetic image costs to judge a mode
      // lower (FramePacer#onGenerated).
      PresentClock.stamp(PresentClock.MARK_GENERATING);
      GpuTimer.begin(GpuTimer.SPAN_FRAMEGEN);
      RenderTarget synthetic;
      try {
         synthetic = FrameGenerator.generate(mainTarget, FramePacer.syntheticCount());
         // The simple mode needs every real frame held, also on a cycle that
         // produced nothing: it is the "previous frame" of the next blend.
         if (synthetic != null || FrameGenerator.isSimple()) {
            FrameGenerator.holdRealFrame(mainTarget);
         }
      } finally {
         GpuTimer.end(GpuTimer.SPAN_FRAMEGEN);
      }

      if (synthetic != null) {
         // Where the GPU is done with the frame; from here to the cycle-end
         // blit it may only be waiting for the grid (FramePacer#noteGpuBusy).
         PresentClock.stamp(PresentClock.MARK_GENERATED);
      }

      // SENT NOW, NOT AT THE SWAP -- 2026-09-30. Next the thread parks for its
      // present slot, and nothing flushes until the blit's swap. With a light
      // scene the GPU is idle by then: the driver had sent the start of the
      // generation on its own, the GPU ran it and then waited for the rest for
      // the whole park -- and the span above, MARK_GENERATED and AUTO's busy
      // time all counted that wait as generation. Solas x2 read 4-5 ms a cycle
      // for work that costs 0.35 (tools/GenCost.java: 5 ms of park reads 6.4 ms
      // with the start sent early, 0.34 without). It also makes the GPU build
      // the images during the park instead of after the swap, so the cycle-end
      // image no longer reaches the screen one generation late.
      GL32C.glFlush();

      if (synthetic == null) {
         // No synthetic frame this cycle (first frame, static camera, size
         // change): the real frame goes out immediately, exactly as vanilla.
         FrameGenStats.recordRealOnly();
         VersionCompat.blitToScreen(mainTarget);
         PresentClock.stamp(PresentPacing.SLOT_CYCLE_END);
         PresentPacing.onPresented();
         return;
      }

      // Order matters: generate() reads the real frame as FullSampler, the copy
      // (made just above, inside the timed span) must come after it, and both
      // must come before Minecraft clears the target at the top of the next frame.
      if (FrameGenerator.getHeldFrame() == null) {
         // The copy did not happen (size mismatch mid-resize). Fall back to
         // showing the real frame rather than showing a synthetic one whose
         // partner never arrives.
         FrameGenStats.recordRealOnly();
         VersionCompat.blitToScreen(mainTarget);
         PresentClock.stamp(PresentPacing.SLOT_CYCLE_END);
         PresentPacing.onPresented();
         return;
      }

      // The GUARD before the present. With the low-latency split on, most of the
      // wait has already been spent at the end of the PREVIOUS cycle (see
      // awaitNextCycle) and this only absorbs how much this frame differed from
      // the average. With it off, the whole wait happens here. Either way it
      // does nothing unless the grid mode is on AND the machine is ahead of it.
      FramePacer.awaitPresentSlot();
      // A BLIT IS NOT A PRESENT. Vanilla swaps at the very end of the loop, and
      // the wait below puts images on the display before it gets there -- each
      // one over this same back buffer. Leaving this image unswapped therefore
      // both threw it away and left vanilla publishing a buffer nothing had
      // drawn into, which on a flipping swap chain is the same stale image every
      // cycle: the "screen freezes, one thin band still moves" report. The image
      // is published here, at its own instant, and FrameSwapMixin drops the swap
      // that has become redundant. Full account in FramePresenter's header.
      FramePresenter.presentCycleEnd(synthetic);

      int synthetics = FrameGenerator.syntheticThisCycle();
      // One mid present per image still owed: at 2x the held real frame, at 3x
      // the second synthetic and then the real frame.
      FramePacer.armMidPresents(synthetics);
      handOffToPresentThread();
      FrameGenStats.recordCycle(synthetics);

      // THE REST OF THE WAIT, and the whole of the latency mechanism: after the
      // present, therefore before the next frame's input poll, therefore not in
      // the input-to-photon path any more. Last statement in the frame on
      // purpose -- anything added below it would be paying the lag this removes.
      FramePacer.awaitNextCycle();
      // The next frame starts here: until now the GPU may have been idle, and
      // how long it was is what AUTO needs to know (FramePacer#noteGpuBusy).
      FramePacer.noteCycleStart();
   }

   private static final int[] OWED_TEXTURES = new int[FramePacer.MAX_MULTIPLIER];

   /**
    * EXCLUSIVE FULLSCREEN WITHOUT FOCUS -- 2026-09-30. Losing focus iconifies such
    * a window and switches the display mode, and a swap on it blocks for seconds
    * (3.7 and 5.6 s in the two cases that day). The render thread cannot avoid
    * its own, vanilla has it too; the present thread's would only add a second
    * one and, before AsyncPresenter learnt to recover, cost the feature. So in
    * the background the render thread shows every image itself, like vanilla.
    * A windowed game keeps the present thread when it loses focus -- a player
    * watching it on a second monitor still wants the images even.
    */
   private static boolean isFullscreenInBackground() {
      return VersionCompat.isFullscreenInBackground(net.minecraft.client.Minecraft.getInstance());
   }

   /**
    * The images this cycle still owes, to AsyncPresenter if it is running. All or
    * none: a cycle split between two queues could reorder its own images.
    */
   private static void handOffToPresentThread() {
      if (!AsyncPresenter.isActive() || isFullscreenInBackground()) {
         return;
      }

      int owed = Math.min(FramePacer.pendingMidCount(), OWED_TEXTURES.length);
      int width = 0;
      int height = 0;
      for (int i = 0; i < owed; i++) {
         RenderTarget image = FrameGenerator.pendingFrame(i);
         int id = image == null ? 0 : GpuCompat.glTextureId(image);
         if (id <= 0) {
            return;
         }

         OWED_TEXTURES[i] = id;
         width = image.width;
         height = image.height;
      }

      if (AsyncPresenter.submit(OWED_TEXTURES, owed, width, height, FramePacer.multiplier(), FramePacer.slotNanos())) {
         FramePacer.handOffMids();
      }
   }
}
