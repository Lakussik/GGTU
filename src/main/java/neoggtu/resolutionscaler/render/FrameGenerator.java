package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScaler;
import neoggtu.resolutionscaler.ResolutionScalerConfig;
import neoggtu.resolutionscaler.compat.IrisCompat;
import neoggtu.resolutionscaler.compat.VersionCompat;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;

public final class FrameGenerator {
   /**
    * std140 size of FrameGenInfo: vec4 + mat4 + mat4 + vec4 + vec4 + vec4 = 192.
    * The last vec4 (Flags) was appended 2026-09-18 for the depth convention; it
    * must match both framegen.fsh and framegenreject.fsh, and nothing validates
    * that but this comment.
    */
   /**
    * 192, plus the smooth hand's mat4 and vec4 (2026-09-26), plus the camera of
    * the synthetic instant, one mat4 (2026-09-27), plus visibility: two mat4 and
    * a vec4 (2026-09-27). Checked against framegen.fsh's block by hand.
    */
   // 608 since 2026-09-30: MidFromCurr and MidFromPrev appended (see generate).
   private static final int INFO_BYTES = 608;
   private static final float HUD_EPSILON = 0.004F;
   private static final float IRIS_HAND_DEPTH_MAX = 0.7F;
   private static Tex worldA;
   private static TexView worldAView;
   private static Tex worldB;
   private static TexView worldBView;
   private static Tex handMaskA;
   private static TexView handMaskAView;
   private static Tex handMaskB;
   private static TexView handMaskBView;
   private static boolean maskToA = true;
   private static TexView currMaskView;
   private static TexView prevMaskView;
   private static UboRing maskInfoBuffer;
   private static Tex uiMask;
   private static TexView uiMaskView;
   private static UboRing uiMaskInfoBuffer;
   private static Tex uiNearby;
   private static TexView uiNearbyView;
   private static Tex rejectMask;
   private static TexView rejectMaskView;
   private static int halfWidth = -1;
   /** The smooth hand's pose delta for this cycle, and whether there is one. See HandMotion. */
   private static final org.joml.Matrix4f handDelta = new org.joml.Matrix4f();
   private static boolean handValid;
   private static int halfHeight = -1;
   private static TextureTarget synthTarget;
   /**
    * Synthetic frames past the FIRST one, and everything that belongs only to
    * them: index 0 here is phase 2 of the cycle (x3's second image), index 1 is
    * phase 3 (x4's third). Allocated the first time a mode that needs them
    * actually runs rather than alongside the rest: each is another
    * full-resolution RGBA8 target (~15 MB at 1440p) on a feature that is off by
    * default, and an x2 cycle never touches any of them.
    *
    * <p>The REJECT mask is per phase too, not shared. The phases gather a third
    * (a quarter at x4) of the motion apart, which is far more than that pass's
    * +/-3 px blur can absorb, so one shared field would reject the wrong pixels
    * in whichever phase it was not measured for. Same for the info buffer, which
    * carries the phase: rewriting one buffer between two passes of the same frame
    * would be a write to memory the first pass may still be reading, and the
    * buffers here are mapped UNSYNCHRONIZED.
    */
   private static final int MAX_PHASES = 3;
   private static final TextureTarget[] extraTargets = new TextureTarget[MAX_PHASES - 1];
   private static final Tex[] extraRejectMasks = new Tex[MAX_PHASES - 1];
   private static final TexView[] extraRejectViews = new TexView[MAX_PHASES - 1];
   private static final UboRing[] extraInfoBuffers = new UboRing[MAX_PHASES - 1];
   /** Synthetic frames built this cycle: 1 for 2x, 2 for 3x, 3 for 4x. */
   private static int syntheticThisCycle;
   /**
    * The finished real frame, kept alive so it can be presented in the MIDDLE of
    * the next frame instead of immediately after the synthetic one -- see
    * FramePacer for why an adjacent pair is worth nothing.
    *
    * <p>It has to be a copy. Minecraft clears its main render target at the top
    * of every runTick (verified in the 1.21.11 bytecode, right before
    * gameRenderer.render), so by the time the middle of the next frame arrives
    * the original is long gone. One full-resolution RGBA8 texture, ~15 MB at
    * 1440p, on a feature that is off by default.
    */
   private static TextureTarget heldTarget;
   private static boolean heldValid;
   private static int width = -1;
   private static int height = -1;
   private static boolean handMaskValid;
   /**
    * Whether the OTHER hand-mask slot holds the mask of the frame before this
    * one.
    *
    * <p>A separate flag, and that is a bug fix. {@link #handMaskValid} means "a
    * mask was taken for the frame being generated" and is therefore cleared by
    * {@link #captureWorld}, which runs EARLIER IN THE SAME FRAME than
    * {@link #captureHandMask}. So the previous-frame test inside captureHandMask
    * read a flag that was always false and handed out the CURRENT mask as the
    * previous one: the ping-pong existed, the two views were allocated, and every
    * consumer of "where the hand was last frame" was silently reading "where the
    * hand is now". This flag is set alongside it and cleared only where the
    * history really breaks.
    */
   private static boolean prevMaskFresh;
   private static boolean writeToA = true;
   private static TexView currWorldView;
   private static TexView prevWorldView;
   private static boolean hasPrevWorld;
   private static boolean capturedThisFrame;
   private static final Matrix4f invViewProjCurr = new Matrix4f();
   private static final Matrix4f viewProjPrev = new Matrix4f();
   /**
    * The two cameras separately, for {@link #viewProjAt}: the synthetic frame is
    * treated as shot by a camera BETWEEN them, not as a linear blend of two
    * images -- see "THE CAMERA OF THE SYNTHETIC INSTANT" in framegen.fsh.
    */
   private static final Matrix4f projPrevKept = new Matrix4f();
   private static final Matrix4f viewPrevKept = new Matrix4f();
   private static final Matrix4f projCurrKept = new Matrix4f();
   private static final Matrix4f viewCurrKept = new Matrix4f();
   private static final Matrix4f viewProjMid = new Matrix4f();
   private static final org.joml.Quaternionf rotPrev = new org.joml.Quaternionf();
   private static final org.joml.Quaternionf rotCurr = new org.joml.Quaternionf();
   private static float deltaX;
   private static float deltaY;
   private static float deltaZ;
   private static float jitterX;
   private static float jitterY;
   private static boolean hasMotion;
   private static TexView depthView;
   /**
    * This frame's entity motion field (EntityVelocity), or null when nothing
    * moved on its own or nobody built one. Owned by EntityVelocity, which only
    * rebuilds or releases it at the NEXT level render -- after this frame's
    * {@link #generate} has run.
    */
   private static TexView entityVelView;
   /**
    * A COPY of the depth this frame was rendered with, for the path where the
    * upscaler is off.
    *
    * <p>=====================================================================
    * WHY A COPY CAN BE THE RIGHT ANSWER HERE AND NOWHERE ELSE
    * =====================================================================
    *
    * <p>{@link #depthView} is a LIVE view, not a picture: it is read at present
    * time, long after the capture, and whatever the texture holds then is what
    * the shaders see. On the upscale path that is exactly right -- the view
    * points at the mod's own world target, which nothing touches again until the
    * next frame begins.
    *
    * <p>With the upscaler off it points at MINECRAFT'S main depth attachment,
    * and vanilla wipes that twice before the present: once right after the level
    * render (before the hand is drawn) and once more before the GUI. So the
    * frame generator was unprojecting a buffer of 1.0 -- every pixel at the far
    * plane, every motion vector rotation-only and parallax-free. Correct while
    * turning, wrong while walking, and catastrophic for the hand, whose true
    * screen motion is zero because it is nailed to the camera.
    *
    * <p>It also fixes the hand mask with a shaderpack: Iris draws the hand INSIDE
    * the level render, so it is in this copy, and handmask.fsh's second source
    * finds it here after the main buffer has lost it.
    *
    * <p>Lazily allocated, because the upscale path never asks for it and it is a
    * full-resolution DEPTH32 texture (~15 MB at 1440p). One depth copy per real
    * frame is its whole running cost. Chosen 2026-09-23 over a whole world
    * target (costlier) and an early hand mask (free, but leaves the vectors
    * parallax-free); all three removed the artifact in game.
    */
   /**
    * The main target at the tail of the level render: world AND hand, before
    * the GUI -- what uimask.fsh's HUD channel compares the finished frame with.
    * See "WHAT WAS DRAWN OVER THE WORLD AND THE HAND" there: without it the HUD
    * could not be told from the hand where the two overlap, and the hotbar
    * floated off with the hand behind it. Only the smooth hand reads it, so it is
    * allocated only while that is on; one full-resolution copy per real frame.
    */
   private static Tex handFrame;
   private static TexView handFrameView;
   private static boolean handFrameValid;
   /** See {@link #keepDepth}: two depth copies, alternating, and which holds the previous frame. */
   private static final Tex[] depthPair = new Tex[2];
   private static final TexView[] depthPairView = new TexView[2];
   private static int depthPairWidth = -1;
   private static int depthPairHeight = -1;
   private static int depthSlot;
   private static boolean depthPairHasPrev;
   private static TexView prevDepthView;
   private static boolean prevDepthValid;
   private static float prevJitterX;
   private static float prevJitterY;
   private static final Matrix4f invViewProjPrev = new Matrix4f();
   private static final Matrix4f viewProjCurr = new Matrix4f();
   /** Per phase: frame N's (and N-1's) unprojection followed by the synthetic camera -- see generate. */
   private static final Matrix4f midFromCurr = new Matrix4f();
   private static final Matrix4f midFromPrev = new Matrix4f();
   private static Tex depthSnapshot;
   private static TexView depthSnapshotView;
   private static int depthSnapshotWidth = -1;
   private static int depthSnapshotHeight = -1;
   private static UboRing infoBuffer;
   private static boolean loggedActive;

   private FrameGenerator() {
   }

   /**
    * @param depthTarget   the target whose depth this frame was rendered with
    *                      (the low-res world target when upscaling, the main
    *                      target otherwise); copied every frame -- see keepDepth.
    * @param snapshotDepth take a private copy of {@code mainTarget}'s depth and
    *                      read the generation passes from that instead of from
    *                      {@code depth}. Asked for on the path where the depth
    *                      handed in belongs to Minecraft and does not survive the
    *                      frame (upscaler off) -- see {@link #depthSnapshot}.
    * @param entityVel     this frame's entity motion field, or null -- see
    *                      {@link #entityVelView}.
    */
   public static void captureWorld(
      RenderTarget mainTarget,
      RenderTarget depthTarget,
      TexView depth,
      Matrix4f invVPCurr,
      Matrix4f vpPrev,
      Matrix4f projPrev,
      Matrix4f viewPrev,
      Matrix4f projCurr,
      Matrix4f viewCurr,
      float dX,
      float dY,
      float dZ,
      float jX,
      float jY,
      boolean hasPrevCamera,
      boolean snapshotDepth,
      @Nullable TexView entityVel
   ) {
      Tex source = GpuCompat.colorTexture(mainTarget);
      if (source != null && depth != null) {
         boolean sizeChanged = ensure(mainTarget.width, mainTarget.height);
         if (sizeChanged) {
            hasPrevWorld = false;
         }

         // Read BEFORE the clear below: at this instant handMaskValid still says
         // whether the PREVIOUS frame took a mask, which is exactly the question
         // captureHandMask is about to ask.
         prevMaskFresh = handMaskValid && !sizeChanged;

         Tex destination = writeToA ? worldA : worldB;
         GpuCompat.copyTexture(GpuCompat.encoder(), source, destination, width, height);
         currWorldView = writeToA ? worldAView : worldBView;
         prevWorldView = writeToA ? worldBView : worldAView;
         writeToA = !writeToA;
         invViewProjCurr.set(invVPCurr);
         viewProjPrev.set(vpPrev);
         projPrevKept.set(projPrev);
         viewPrevKept.set(viewPrev);
         projCurrKept.set(projCurr);
         viewCurrKept.set(viewCurr);
         deltaX = dX;
         deltaY = dY;
         deltaZ = dZ;
         // The jitter the depth kept last frame was rendered with -- read before
         // this frame's overwrites it.
         prevJitterX = jitterX;
         prevJitterY = jitterY;
         jitterX = jX;
         jitterY = jY;
         hasMotion = hasPrevCamera;
         invViewProjPrev.set(vpPrev).invert();
         viewProjCurr.set(invVPCurr).invert();
         TexView kept = keepDepth(depthTarget, sizeChanged);
         if (kept != null) {
            // The kept copy IS a snapshot, on both paths: the one below is only
            // the fallback for a target whose depth could not be copied.
            depthView = kept;
            releaseDepthSnapshot();
         } else {
            prevDepthValid = false;
            depthView = snapshotDepth ? snapshotDepth(mainTarget, depth) : depth;
            if (!snapshotDepth) {
               // Switched to the upscale path, which owns its depth: the copy is
               // ~15 MB at 1440p that nothing reads any more.
               releaseDepthSnapshot();
            }
         }

         entityVelView = entityVel;
         capturedThisFrame = true;
         handMaskValid = false;
         handFrameValid = false;
      }
   }

   /**
    * THE PREVIOUS FRAME'S DEPTH -- 2026-09-27, for solveVisibility in both
    * frame-generation shaders: which of two surfaces the synthetic camera sees
    * at a silhouette can only be decided with the depth of BOTH frames, and until
    * now only the current one existed at present time. Two copies, alternating:
    * this frame's depth goes into one and the other still holds the last frame's.
    * On the upscale path that is the low-res world depth (a few MB); with the
    * upscaler off it replaces the one-copy snapshot at the same cost.
    *
    * @return the view of this frame's copy, or null when the target has no depth
    *         to copy -- the caller then falls back to the old behaviour.
    */
   @Nullable
   private static TexView keepDepth(RenderTarget target, boolean sizeChanged) {
      Tex source = GpuCompat.depthTexture(target);
      if (source == null) {
         return null;
      }

      int w = target.width;
      int h = target.height;
      if (depthPair[0] == null || depthPairWidth != w || depthPairHeight != h) {
         releaseDepthPair();
         for (int i = 0; i < 2; i++) {
            int slot = i;
            depthPair[i] = GpuCompat.createCopyTexture(() -> "resolutionscaler_framegen_depth_" + slot, TexFmt.DEPTH32, w, h);
            depthPairView[i] = GpuCompat.view(depthPair[i]);
         }

         depthPairWidth = w;
         depthPairHeight = h;
         depthPairHasPrev = false;
      }

      int slot = depthSlot;
      GpuCompat.copyDepthTexture(GpuCompat.encoder(), source, depthPair[slot], w, h);
      prevDepthValid = depthPairHasPrev && !sizeChanged;
      prevDepthView = depthPairView[1 - slot];
      depthSlot = 1 - slot;
      depthPairHasPrev = true;
      return depthPairView[slot];
   }

   private static void releaseDepthPair() {
      for (int i = 0; i < 2; i++) {
         if (depthPair[i] != null) {
            depthPairView[i].close();
            depthPair[i].close();
            depthPair[i] = null;
            depthPairView[i] = null;
         }
      }

      depthPairWidth = -1;
      depthPairHeight = -1;
      depthPairHasPrev = false;
      prevDepthValid = false;
      prevDepthView = null;
   }

   /**
    * Copy {@code mainTarget}'s depth aside and hand back a view of the copy, or
    * hand back {@code live} unchanged if the copy cannot be made.
    *
    * <p>THE FALLBACK IS THE OLD BEHAVIOUR, not a failure: a missing attachment
    * or a target caught mid-resize means this frame generates the way it did
    * before the snapshot mode existed, which is imperfect rather than broken.
    */
   private static TexView snapshotDepth(RenderTarget mainTarget, TexView live) {
      Tex source = GpuCompat.depthTexture(mainTarget);
      if (source == null || !ensureDepthSnapshot(width, height)) {
         return live;
      }

      GpuCompat.copyDepthTexture(GpuCompat.encoder(), source, depthSnapshot, width, height);
      return depthSnapshotView;
   }

   private static boolean ensureDepthSnapshot(int w, int h) {
      if (depthSnapshot != null && depthSnapshotWidth == w && depthSnapshotHeight == h) {
         return true;
      }

      releaseDepthSnapshot();
      depthSnapshot = GpuCompat.createCopyTexture(() -> "resolutionscaler_framegen_depth", TexFmt.DEPTH32, w, h);
      depthSnapshotView = GpuCompat.view(depthSnapshot);
      depthSnapshotWidth = w;
      depthSnapshotHeight = h;
      return true;
   }

   private static void releaseDepthSnapshot() {
      if (depthSnapshot != null) {
         depthSnapshotView.close();
         depthSnapshot.close();
         depthSnapshot = null;
         depthSnapshotView = null;
      }

      depthSnapshotWidth = -1;
      depthSnapshotHeight = -1;
   }

   public static void captureHandMask(RenderTarget mainTarget) {
      if (handMaskAView != null && mainTarget.width == width && mainTarget.height == height) {
         TexView mainDepthView = GpuCompat.depthView(mainTarget);
         if (mainDepthView != null && depthView != null) {
            ensureMaskBuffer();
            Encoder encoder = GpuCompat.encoder();
            Sampler nearest = GpuCompat.sampler(Filter.NEAREST);
            float handDepthMax = IrisCompat.isShaderPackInUse() ? IRIS_HAND_DEPTH_MAX : 0.0F;
            MappedBuffer mapped = GpuCompat.map(encoder, maskInfoBuffer.next());

            try {
               GpuCompat.std140(mapped.data())
                  .putVec4(handDepthMax, VersionCompat.isReversedDepth() ? 1.0F : 0.0F, 0.0F, 0.0F);
            } catch (Throwable var12) {
               if (mapped != null) {
                  try {
                     mapped.close();
                  } catch (Throwable var10) {
                     var12.addSuppressed(var10);
                  }
               }

               throw var12;
            }

            if (mapped != null) {
               mapped.close();
            }

            TexView target = maskToA ? handMaskAView : handMaskBView;
            Pass pass = GpuCompat.pass(encoder, () -> "ResolutionScaler handmask", target);

            try {
               pass.setPipeline(ResolutionScalerPipelines.HAND_MASK);
               pass.bindTexture("DepthSampler", mainDepthView, nearest);
               pass.bindTexture("LowDepthSampler", depthView, nearest);
               pass.setUniform("HandMaskInfo", maskInfoBuffer.current());
               GpuCompat.draw(pass, 3);
            } catch (Throwable var11) {
               if (pass != null) {
                  try {
                     pass.close();
                  } catch (Throwable var9) {
                     var11.addSuppressed(var9);
                  }
               }

               throw var11;
            }

            if (pass != null) {
               pass.close();
            }

            prevMaskView = prevMaskFresh ? (maskToA ? handMaskBView : handMaskAView) : target;
            currMaskView = target;
            maskToA = !maskToA;
            handMaskValid = true;
            captureHandFrame(encoder, mainTarget);
         }
      }
   }

   /** The world-and-hand picture for uimask.fsh's HUD channel; see {@link #handFrame}. */
   private static void captureHandFrame(Encoder encoder, RenderTarget mainTarget) {
      handFrameValid = false;
      if (!ResolutionScalerConfig.get().isFrameGenSmoothHand()) {
         releaseHandFrame();
         return;
      }

      Tex source = GpuCompat.colorTexture(mainTarget);
      if (source == null) {
         return;
      }

      if (handFrame == null) {
         handFrame = GpuCompat.createCopyTexture(() -> "resolutionscaler_framegen_handframe", TexFmt.RGBA8, width, height);
         handFrameView = GpuCompat.view(handFrame);
      }

      GpuCompat.copyTexture(encoder, source, handFrame, width, height);
      handFrameValid = true;
   }

   private static void releaseHandFrame() {
      if (handFrame != null) {
         handFrameView.close();
         handFrame.close();
         handFrame = null;
         handFrameView = null;
      }

      handFrameValid = false;
   }

   /**
    * Build this cycle's synthetic frames and return the FIRST one, which is the
    * one the end-of-loop present shows. Anything after it waits in
    * {@link #pendingFrame}.
    *
    * @param syntheticCount 1 for 2x (one midpoint frame), 2 for 3x (phases 1/3
    *                       and 2/3), 3 for 4x (1/4, 2/4, 3/4). Decided by
    *                       FramePacer, once per cycle.
    */
   @Nullable
   public static RenderTarget generate(RenderTarget realMain, int syntheticCount) {
      if (isSimple()) {
         return generateSimple(realMain, syntheticCount);
      }

      syntheticThisCycle = 0;
      if (!capturedThisFrame) {
         return null;
      }

      capturedThisFrame = false;
      boolean canInterpolate = hasPrevWorld && hasMotion && handMaskValid && realMain.width == width && realMain.height == height;
      hasPrevWorld = true;
      if (!canInterpolate) {
         return null;
      }

      // ============ A STILL CAMERA IS NOT A STILL WORLD ============
      //
      // There used to be an `isCameraStatic()` gate here that returned null --
      // no synthetic frame at all -- whenever the view matrix and the camera
      // position were unchanged. The reasoning was that with zero camera motion
      // every motion vector derived from the camera is zero, so the synthetic
      // frame would be a copy of the real one and the whole chain would be work
      // for nothing.
      //
      // That is true of the TERRAIN and false of everything else on screen. Mobs,
      // players, dropped items, minecarts and arrows all keep moving while the
      // player stands still, and they have real motion vectors of their own
      // (EntityVelocity) -- so they can be interpolated, and under the gate they
      // were the one case that never was. Standing still watching a mob walk
      // past was precisely when generation switched itself off.
      //
      // CORRECTED 2026-09-23: this said "since A1" for weeks and it was false.
      // The field was built for the accumulator only and never bound here, so
      // a mob got the background's camera vector, failed the disagreement test
      // and fell back to the real frame. It reaches both passes now, on every
      // upscale path -- see chooseEntityGathers in framegen.fsh.
      //
      // What is NOT interpolated is animation with no vectors at all -- water,
      // fire, particles, torch flicker, animated textures. Those are not
      // cross-faded into a double image either: the two gather samples disagree
      // there, and framegenreject.fsh takes that pixel from the real frame, which
      // is the same protection that has always covered them while moving.
      //
      // COST, stated plainly: in a scene where nothing at all moves, this now
      // builds an image indistinguishable from the real one and presents it --
      // the chain's ~0.3 ms plus one present per cycle, for no visible change.
      // That is the price of the counter not reading zero and of mobs being
      // interpolated, and it was the player's explicit call on 2026-09-06.
      //
      // Rollback is not "restore the gate": the pacer is fine with a null here
      // (the real frame simply goes out at once, see FramePresentHook), so the
      // gate can be re-added as a single `if` if the cost ever matters more than
      // the smoothness.

      TexView fullView = GpuCompat.colorView(realMain);
      if (fullView == null || synthTarget == null) {
         return null;
      }

      // Each phase past the first needs its own target, reject mask and info
      // buffer. A phase that could not be allocated costs smoothness; a
      // half-allocated one would cost the client, so the count drops to whatever
      // is actually there and the cycle runs as that lower mode.
      int phases = Math.max(1, Math.min(MAX_PHASES, syntheticCount));

      for (int i = 1; i < phases; i++) {
         if (!ensureExtraPhase(i)) {
            phases = i;
            break;
         }
      }

      ensureBuffer();
      Encoder encoder = GpuCompat.encoder();
      Sampler linear = GpuCompat.sampler(Filter.LINEAR);
      Sampler nearest = GpuCompat.sampler(Filter.NEAREST);
      TexView entityVel = entityVelView != null ? entityVelView : currWorldView;

      // ---- Once per cycle: what is drawn on top of the world, and its margin.
      // Neither depends on the phase -- the hand is where it is in the real
      // frame regardless of which instant we are synthesising.
      try (MappedBuffer mapped = GpuCompat.map(encoder, uiMaskInfoBuffer.next())) {
         GpuCompat.std140(mapped.data()).putVec4(HUD_EPSILON, 0.0F, 0.0F, 0.0F);
      }

      try (Pass pass = GpuCompat.pass(encoder, () -> "ResolutionScaler uimask", uiMaskView)) {
         pass.setPipeline(ResolutionScalerPipelines.UI_MASK);
         pass.bindTexture("FullSampler", fullView, nearest);
         pass.bindTexture("WorldCurrSampler", currWorldView, nearest);
         pass.bindTexture("HandMaskSampler", currMaskView, nearest);
         // Something has to be bound; with the smooth hand off nobody reads G.
         pass.bindTexture("HandFrameSampler", handFrameValid ? handFrameView : currWorldView, nearest);
         pass.setUniform("UiMaskInfo", uiMaskInfoBuffer.current());
         GpuCompat.draw(pass, 3);
      }

      try (Pass pass = GpuCompat.pass(encoder, () -> "ResolutionScaler uidilate", uiNearbyView)) {
         pass.setPipeline(ResolutionScalerPipelines.UI_DILATE);
         pass.bindTexture("UiMaskSampler", uiMaskView, nearest);
         GpuCompat.draw(pass, 3);
      }

      // ---- Once per cycle: how the hand moved between the two real frames.
      //
      // NOT UNDER AN OPEN SCREEN -- 2026-09-27. A menu dims or blurs the whole
      // world over the hand, and the smooth hand builds everything around the
      // hand from world snapshots that never saw that backdrop: the report was
      // hand edges staying bright in a darkened inventory. With a screen open
      // the hand is not being played with anyway, so the old path -- hand and
      // everything drawn over the world pinned to the real frame -- is exact.
      // uimask.fsh covers the overlays that exist without a screen.
      handValid = !VersionCompat.isScreenOpen(net.minecraft.client.Minecraft.getInstance())
         && HandMotion.delta(handDelta, (float)width / height);
      if (!handValid) {
         handDelta.identity();
      }

      // ---- Once per synthetic frame: the rejection field and the composite.
      for (int i = 0; i < phases; i++) {
         // Phase i of M: 1/2 for 2x; 1/3 then 2/3 for 3x; 1/4, 2/4, 3/4 for 4x.
         // 0 would be the previous real frame and 1 the current one, so the
         // synthetic frames divide the interval evenly and never coincide with
         // either end.
         //
         // ============ DOES x4's EXTREME PHASE MAKE A WORSE IMAGE? ============
         //
         // It is the obvious worry -- at phase 1/4 the gather into the CURRENT
         // frame reaches 3/4 of the motion vector, further than anything x2 ever
         // does -- and it was MEASURED rather than argued, with tools/Interp.java
         // (mode "фазы"), which compares each synthetic frame against a true
         // mid-instant render. RMSE in 8-bit levels for the shipping estimator
         // ("крест2"), scene "ходьба+поворот", and the share of the frame that
         // falls back to the real one instead of being interpolated:
         //
         //   22 real fps (103 px of motion between real frames)
         //     x3  phase 0.33   46.9   fallback 40.5 %
         //     x3  phase 0.67   37.1   fallback 22.8 %
         //     x4  phase 0.25   47.2   fallback 43.4 %
         //     x4  phase 0.50   43.7   fallback 32.2 %
         //     x4  phase 0.75   31.4   fallback 16.6 %
         //
         //   40 real fps (57 px), the frame rate x4 is actually for
         //     x4  phase 0.25   25.5   fallback 14.9 %
         //     x4  phase 0.50   18.5   fallback  7.0 %
         //     x4  phase 0.75   10.6   fallback  1.6 %
         //
         // THE ANSWER IS NO: x4's worst image (47.2) is x3's worst image (46.9)
         // to within the noise of one scene. The far gather is longer, but the
         // weight on that side is smaller by exactly as much -- wPrev/wCurr are
         // (1-phase)/phase -- so the two effects cancel and the error is set by
         // the motion between REAL frames, which x4 does not change. What x4 does
         // add is one more image built that way per cycle.
         //
         // The fallback column is the honest cost and it is worth reading: at 22
         // fps nearly half of x4's first image is a repeat of the real frame
         // rather than a new one. That is the rejection pass doing its job (a
         // wrong pixel is worse than a repeated one), and it is another way of
         // saying what isExtraImagePointless says about the frame rate.
         //
         // Worth recording for the roadmap: in every row above the iterative
         // motion search ("итер1") scores 2-3x better than the estimator that
         // ships -- 17.9 against 47.2 at the worst point. It is the single
         // biggest quality lever this chain has, and x4 makes it matter more.
         float phase = (i + 1.0F) / (phases + 1.0F);
         UboRing info = i == 0 ? infoBuffer : extraInfoBuffers[i - 1];
         TexView reject = i == 0 ? rejectMaskView : extraRejectViews[i - 1];
         TextureTarget out = i == 0 ? synthTarget : extraTargets[i - 1];

         try (MappedBuffer mapped = GpuCompat.map(encoder, info.next())) {
            GpuCompat.std140(mapped.data())
               .putVec4(width, height, halfWidth, halfHeight)
               .putMat4f(invViewProjCurr)
               .putMat4f(viewProjPrev)
               // .w: 1 = there is a previous camera, 2 = and solve through the
               // camera of the synthetic instant (frameGenCameraSolve).
               .putVec4(deltaX, deltaY, deltaZ, ResolutionScalerConfig.get().isFrameGenCameraSolve() ? 2.0F : 1.0F)
               // .w is the hand cutoff, and it is 0 without a shaderpack for the
               // same reason it is in the accumulator: vanilla draws the hand
               // after the level render, into the main target, so it never
               // reaches the low-res depth these passes read.
               .putVec4(jitterX, jitterY, phase, IrisCompat.isShaderPackInUse() ? IRIS_HAND_DEPTH_MAX : 0.0F)
               // Flags: the depth convention, and it is TWO independent facts.
               // .x is the direction -- both frame-gen shaders compare depths
               // (the dilation picks the nearest, the hand sits below a cutoff)
               // and 26.2 renders those the other way round. .y is the RANGE of
               // clip space, which only the unprojection cares about, and which
               // 26.2 changed in the same release by turning on glClipControl.
               // Reading .y wrong put the whole world five centimetres behind
               // the camera there -- see VersionCompat#isZeroToOneDepth.
               // .zw: whether the entity field is bound, and its encoding range.
               .putVec4(
                  VersionCompat.isReversedDepth() ? 1.0F : 0.0F,
                  VersionCompat.isZeroToOneDepth() ? 1.0F : 0.0F,
                  entityVelView != null ? 1.0F : 0.0F,
                  EntityVelocity.MV_RANGE
               )
               // The smooth hand: the same for every phase, the phase itself
               // is Jitter.z. Identity and x = 0 when there is no pose pair.
               .putMat4f(handDelta)
               .putVec4(handValid ? 1.0F : 0.0F, HandMotion.TAN_HALF_FOV, (float)width / height, HandMotion.HAND_DISTANCE)
               // The camera this phase is "shot" from. Camera-relative to ITS
               // OWN position like the other two; the shader adds (1-f)*DeltaCam.
               .putMat4f(viewProjAt(phase))
               // Visibility (solveVisibility): frame N-1's unprojection, frame N's
               // projection, and whether the kept depth is N-1's.
               .putMat4f(invViewProjPrev)
               .putMat4f(viewProjCurr)
               .putVec4(prevJitterX, prevJitterY, prevDepthValid ? 1.0F : 0.0F, 0.0F)
               // THE NEWTON STEP'S DERIVATIVE, ANALYTIC -- 2026-09-30. At a fixed
               // depth the whole unproject-then-project chain of both solves is one
               // homography: the synthetic camera, the shift of the eye to the
               // synthetic instant, and the frame's own unprojection. The shaders used
               // to take its derivative by projecting two more points per step;
               // with the matrix here it is a few multiplies. tools/GenCost.java at
               // 1440p: 0.292 -> 0.249 ms per image (composite 0.230 -> 0.196), and
               // the frames it builds match the old pair to 0.0002 levels on average
               // (a handful of silhouette pixels flip); tools/Interp.java: every
               // scene within 0.08 RMSE of the one-texel difference.
               .putMat4f(midFromCurr.set(viewProjMid).translate((1.0F - phase) * deltaX, (1.0F - phase) * deltaY, (1.0F - phase) * deltaZ).mul(invViewProjCurr))
               .putMat4f(midFromPrev.set(viewProjMid).translate(-phase * deltaX, -phase * deltaY, -phase * deltaZ).mul(invViewProjPrev));
         }

         try (Pass pass = GpuCompat.pass(encoder, () -> "ResolutionScaler framegen reject", reject)) {
            pass.setPipeline(ResolutionScalerPipelines.FRAMEGEN_REJECT);
            pass.bindTexture("WorldPrevSampler", prevWorldView, linear);
            pass.bindTexture("WorldCurrSampler", currWorldView, linear);
            pass.bindTexture("DepthSampler", depthView, nearest);
            pass.bindTexture("PrevDepthSampler", prevDepthValid ? prevDepthView : depthView, nearest);
            // LINEAR, and deliberately: these are read at the GATHER positions,
            // where a hard 0/1 answer would put a one-pixel step between "both
            // sides" and "one side" right around the hand. One texel of bilinear
            // ramp is all that step needs. Same binding in the composite, which
            // has to make the identical decision.
            pass.bindTexture("HandCurrSampler", currMaskView, linear);
            pass.bindTexture("HandPrevSampler", prevMaskView, linear);
            // Something must be bound even when there is no field; the shader
            // does not read it then (Flags.z), the same trick as the accumulator.
            pass.bindTexture("EntityVelSampler", entityVel, nearest);
            pass.setUniform("FrameGenInfo", info.current());
            GpuCompat.draw(pass, 3);
         }

         try (Pass pass = GpuCompat.pass(encoder, () -> "ResolutionScaler framegen", GpuCompat.colorView(out))) {
            pass.setPipeline(ResolutionScalerPipelines.FRAMEGEN);
            pass.bindTexture("WorldPrevSampler", prevWorldView, linear);
            pass.bindTexture("WorldCurrSampler", currWorldView, linear);
            pass.bindTexture("FullSampler", fullView, nearest);
            pass.bindTexture("DepthSampler", depthView, nearest);
            pass.bindTexture("PrevDepthSampler", prevDepthValid ? prevDepthView : depthView, nearest);
            pass.bindTexture("UiMaskSampler", uiMaskView, nearest);
            // LINEAR, and that is load-bearing: the margin is a ramp now, not a
            // flag, and a NEAREST fetch would quantise the crossfade back into
            // half-resolution steps -- the outline this ramp exists to remove.
            pass.bindTexture("UiNearbySampler", uiNearbyView, linear);
            pass.bindTexture("HandCurrSampler", currMaskView, linear);
            pass.bindTexture("HandPrevSampler", prevMaskView, linear);
            pass.bindTexture("RejectSampler", reject, linear);
            pass.bindTexture("EntityVelSampler", entityVel, nearest);
            pass.setUniform("FrameGenInfo", info.current());
            GpuCompat.draw(pass, 3);
         }
      }

      syntheticThisCycle = phases;
      if (!loggedActive) {
         loggedActive = true;
         ResolutionScaler.LOGGER
            .info(
               "ResolutionScaler: генерация кадров активна — синтетические кадры {}x{} строятся и показываются перед настоящим",
               width,
               height
            );
      }

      return synthTarget;
   }

   /** One uniform block per image for the simple mode: two mat4 and a vec4. */
   private static final UboRing[] blendInfoBuffers = new UboRing[MAX_PHASES];
   private static final int BLEND_INFO_BYTES = 64 + 64 + 16;
   private static UboRing simpleMaskInfoBuffer;
   private static boolean loggedSimple;
   /** The frame as it stood at the end of the level render -- see simplemask.fsh. */
   private static Tex levelSnap;
   private static TexView levelSnapView;
   /** What was pinned (HUD, hand), this frame and last, alternating. */
   private static Tex simpleMaskA;
   private static TexView simpleMaskAView;
   private static Tex simpleMaskB;
   private static TexView simpleMaskBView;
   /** Step 1 of simplemask.fsh: the Iris hand, read from depth at the end of the level render. */
   private static Tex simpleHand;
   private static TexView simpleHandView;
   private static UboRing simpleHandInfoBuffer;
   private static boolean simpleMaskToA = true;
   private static boolean simplePrevMaskValid;
   private static boolean simpleCaptured;
   private static boolean simpleHasCamera;
   private static boolean simpleHasPrevCamera;
   private static final Matrix4f simpleProjPrev = new Matrix4f();
   private static final Matrix4f simpleViewPrev = new Matrix4f();
   private static final Matrix4f simpleProjCurr = new Matrix4f();
   private static final Matrix4f simpleViewCurr = new Matrix4f();
   private static final org.joml.Quaternionf turnPrev = new org.joml.Quaternionf();
   private static final org.joml.Quaternionf turnCurr = new org.joml.Quaternionf();
   private static final org.joml.Quaternionf turnAt = new org.joml.Quaternionf();
   private static final Matrix4f turnInvProjAt = new Matrix4f();
   private static final Matrix4f turnCurrFromT = new Matrix4f();
   private static final Matrix4f turnPrevFromT = new Matrix4f();

   /** The simple mode is selected -- see ResolutionScalerConfig#frameGenQuality. */
   public static boolean isSimple() {
      return ResolutionScalerConfig.get().getFrameGenQuality() == ResolutionScalerConfig.FrameGenQuality.SIMPLE;
   }

   /**
    * SIMPLE MODE, end of the level render: everything it needs from the frame.
    * One colour copy (the frame before the hand and GUI of vanilla) and the
    * camera -- nothing else is captured, which is what keeps the mode cheap.
    *
    * @param main       the main target holding the finished world (upscaled when
    *                   the upscaler is on)
    * @param worldDepth the depth the world was drawn with, for the Iris hand
    * @param handMax    Iris hand depth cutoff, 0 without a shaderpack
    */
   public static void captureSimple(RenderTarget main, @Nullable TexView worldDepth, Matrix4f proj, Matrix4f view, float handMax) {
      Tex source = GpuCompat.colorTexture(main);
      if (source == null) {
         return;
      }

      if (ensure(main.width, main.height)) {
         simpleHasCamera = false;
         simplePrevMaskValid = false;
      }

      if (!ensureSimple()) {
         return;
      }

      Encoder encoder = GpuCompat.encoder();
      GpuCompat.copyTexture(encoder, source, levelSnap, width, height);
      // STEP 1 now, not at present: without the upscaler Minecraft clears this
      // depth before the frame is shown. See simplemask.fsh.
      if (simpleHandInfoBuffer == null) {
         simpleHandInfoBuffer = new UboRing(() -> "resolutionscaler_simple_hand_info", 16);
      }

      try (MappedBuffer mapped = GpuCompat.map(encoder, simpleHandInfoBuffer.next())) {
         GpuCompat.std140(mapped.data())
            .putVec4(HUD_EPSILON, worldDepth != null ? handMax : 0.0F, VersionCompat.isReversedDepth() ? 1.0F : 0.0F, 1.0F);
      }

      Sampler nearest = GpuCompat.sampler(Filter.NEAREST);
      try (Pass pass = GpuCompat.pass(encoder, () -> "ResolutionScaler simplehand", simpleHandView)) {
         pass.setPipeline(ResolutionScalerPipelines.SIMPLE_MASK);
         pass.bindTexture("FullSampler", levelSnapView, nearest);
         pass.bindTexture("LevelSampler", levelSnapView, nearest);
         pass.bindTexture("WorldDepthSampler", worldDepth != null ? worldDepth : levelSnapView, nearest);
         pass.bindTexture("HandSampler", levelSnapView, nearest);
         pass.setUniform("SimpleMaskInfo", simpleHandInfoBuffer.current());
         GpuCompat.draw(pass, 3);
      }

      simpleProjPrev.set(simpleProjCurr);
      simpleViewPrev.set(simpleViewCurr);
      simpleHasPrevCamera = simpleHasCamera;
      simpleProjCurr.set(proj);
      simpleViewCurr.set(view);
      simpleHasCamera = true;
      simpleCaptured = true;
   }

   private static boolean ensureSimple() {
      if (levelSnap != null) {
         return true;
      }

      try {
         levelSnap = GpuCompat.createCopyTexture(() -> "resolutionscaler_simple_level", TexFmt.RGBA8, width, height);
         levelSnapView = GpuCompat.view(levelSnap);
         simpleMaskA = GpuCompat.createTexture(() -> "resolutionscaler_simple_mask_a", TexFmt.RED8, width, height);
         simpleMaskAView = GpuCompat.view(simpleMaskA);
         simpleMaskB = GpuCompat.createTexture(() -> "resolutionscaler_simple_mask_b", TexFmt.RED8, width, height);
         simpleMaskBView = GpuCompat.view(simpleMaskB);
         simpleHand = GpuCompat.createTexture(() -> "resolutionscaler_simple_hand", TexFmt.RED8, width, height);
         simpleHandView = GpuCompat.view(simpleHand);
         simpleMaskToA = true;
         simplePrevMaskValid = false;
         return true;
      } catch (Throwable t) {
         ResolutionScaler.LOGGER.warn("ResolutionScaler: не удалось выделить буферы упрощённой генерации", t);
         releaseSimple();
         return false;
      }
   }

   private static void releaseSimple() {
      if (levelSnapView != null) {
         levelSnapView.close();
      }

      if (levelSnap != null) {
         levelSnap.close();
      }

      if (simpleMaskAView != null) {
         simpleMaskAView.close();
      }

      if (simpleMaskA != null) {
         simpleMaskA.close();
      }

      if (simpleMaskBView != null) {
         simpleMaskBView.close();
      }

      if (simpleMaskB != null) {
         simpleMaskB.close();
      }

      if (simpleHandView != null) {
         simpleHandView.close();
      }

      if (simpleHand != null) {
         simpleHand.close();
      }

      simpleHand = null;
      simpleHandView = null;
      levelSnap = null;
      levelSnapView = null;
      simpleMaskA = null;
      simpleMaskAView = null;
      simpleMaskB = null;
      simpleMaskBView = null;
      simplePrevMaskValid = false;
      simpleCaptured = false;
      simpleHasCamera = false;
      simpleHasPrevCamera = false;
   }

   /**
    * SIMPLE GENERATION: both real frames turned to the camera orientation of the
    * image's moment and blended by its phase -- see frameblend.fsh. The HUD and
    * the hand stay where the current frame has them.
    *
    * <p>THE PREVIOUS FRAME IS ALREADY HERE: heldTarget still holds the real frame
    * of the last cycle -- it went to the screen as that cycle's last image, and
    * the present thread has been drained before this runs -- and FramePresentHook
    * overwrites it with the current one right after this returns.
    */
   private static RenderTarget generateSimple(RenderTarget realMain, int syntheticCount) {
      capturedThisFrame = false;
      boolean captured = simpleCaptured;
      simpleCaptured = false;
      if (!captured || !heldValid || !simpleHasPrevCamera || levelSnap == null
         || realMain.width != width || realMain.height != height) {
         simplePrevMaskValid = false;
         return null;
      }

      TexView curr = GpuCompat.colorView(realMain);
      TexView prev = GpuCompat.colorView(heldTarget);
      if (curr == null || prev == null || synthTarget == null) {
         simplePrevMaskValid = false;
         return null;
      }

      Encoder encoder = GpuCompat.encoder();
      Sampler nearest = GpuCompat.sampler(Filter.NEAREST);
      Sampler linear = GpuCompat.sampler(Filter.LINEAR);

      // What is pinned in THIS frame; the previous frame's verdict is the other
      // texture of the pair.
      if (simpleMaskInfoBuffer == null) {
         simpleMaskInfoBuffer = new UboRing(() -> "resolutionscaler_simple_mask_info", 16);
      }

      TexView currMask = simpleMaskToA ? simpleMaskAView : simpleMaskBView;
      TexView prevMask = simpleMaskToA ? simpleMaskBView : simpleMaskAView;
      try (MappedBuffer mapped = GpuCompat.map(encoder, simpleMaskInfoBuffer.next())) {
         GpuCompat.std140(mapped.data())
            .putVec4(HUD_EPSILON, 0.0F, 0.0F, 0.0F);
      }

      try (Pass pass = GpuCompat.pass(encoder, () -> "ResolutionScaler simplemask", currMask)) {
         pass.setPipeline(ResolutionScalerPipelines.SIMPLE_MASK);
         pass.bindTexture("FullSampler", curr, nearest);
         pass.bindTexture("LevelSampler", levelSnapView, nearest);
         pass.bindTexture("WorldDepthSampler", levelSnapView, nearest);
         pass.bindTexture("HandSampler", simpleHandView, nearest);
         pass.setUniform("SimpleMaskInfo", simpleMaskInfoBuffer.current());
         GpuCompat.draw(pass, 3);
      }

      int phases = Math.max(1, Math.min(MAX_PHASES, syntheticCount));
      for (int i = 1; i < phases; i++) {
         if (!ensureExtraPhase(i)) {
            phases = i;
            break;
         }
      }

      simpleViewPrev.getNormalizedRotation(turnPrev);
      simpleViewCurr.getNormalizedRotation(turnCurr);
      for (int i = 0; i < phases; i++) {
         if (blendInfoBuffers[i] == null) {
            int slot = i;
            blendInfoBuffers[i] = new UboRing(() -> "resolutionscaler_frameblend_info_" + slot, BLEND_INFO_BYTES);
         }

         float phase = (i + 1.0F) / (phases + 1.0F);
         // The camera of this image: orientation slerped, projection lerped (it
         // only moves with the FOV). Then, per source frame,
         // clip_src = P_src * R_src * R_t^-1 * P_t^-1 * ndc_t.
         turnPrev.slerp(turnCurr, phase, turnAt);
         simpleProjPrev.lerp(simpleProjCurr, phase, turnInvProjAt).invert();
         turnAt.conjugate();
         turnCurrFromT.set(simpleProjCurr).rotate(turnCurr).rotate(turnAt).mul(turnInvProjAt);
         turnPrevFromT.set(simpleProjPrev).rotate(turnPrev).rotate(turnAt).mul(turnInvProjAt);
         UboRing info = blendInfoBuffers[i];
         TextureTarget out = i == 0 ? synthTarget : extraTargets[i - 1];
         try (MappedBuffer mapped = GpuCompat.map(encoder, info.next())) {
            GpuCompat.std140(mapped.data())
               .putMat4f(turnCurrFromT)
               .putMat4f(turnPrevFromT)
               .putVec4(phase, simplePrevMaskValid ? 1.0F : 0.0F, 0.0F, 0.0F);
         }

         try (Pass pass = GpuCompat.pass(encoder, () -> "ResolutionScaler frameblend", GpuCompat.colorView(out))) {
            pass.setPipeline(ResolutionScalerPipelines.FRAME_BLEND);
            pass.bindTexture("PrevSampler", prev, linear);
            pass.bindTexture("CurrSampler", curr, linear);
            pass.bindTexture("PrevMaskSampler", prevMask, nearest);
            pass.bindTexture("CurrMaskSampler", currMask, nearest);
            pass.setUniform("BlendInfo", info.current());
            GpuCompat.draw(pass, 3);
         }
      }

      simpleMaskToA = !simpleMaskToA;
      simplePrevMaskValid = true;
      syntheticThisCycle = phases;
      if (!loggedSimple) {
         loggedSimple = true;
         ResolutionScaler.LOGGER.info("ResolutionScaler: упрощённая генерация кадров активна — доворот камеры между кадрами, {}x{}", width, height);
      }

      return synthTarget;
   }

   /**
    * projection x view of a camera {@code phase} of the way from the previous
    * real frame to the current one. The rotation is SLERPED -- for a turn about
    * one axis that is exactly the yaw the game would have had at that instant,
    * and a mouse turn is what this exists for. The projection is lerped element
    * by element: it only changes with the FOV (sprint, spyglass) and the view
    * bob Minecraft folds into it, and both change slowly within one frame.
    */
   //
   // EXACT AT BOTH ENDS, WHATEVER THE VIEW MATRIX HOLDS -- 2026-09-27. The first
   // version slerped the rotation of each view matrix and threw the rest away.
   // That is only right if the view matrix IS a rotation, and nothing checks
   // that: vanilla 1.21.11 folds the view bob into the projection (bytecode:
   // getProjectionMatrix().mul(bobView pose)) and hands over a pure camera
   // rotation, but anything that moves the bob -- or any other translation --
   // into the view matrix makes the camera at phase 1 differ from the one the
   // real frame was rendered with. Every synthetic frame then sits off the real
   // ones by that much, and the picture shakes while walking, harder the more
   // synthetic frames there are: the report on the first build.
   //
   // So the view is split as V = R * N, R its rotation and N = R^-1 * V what is
   // left (identity for a pure rotation), R is slerped and N lerped. At phase 0
   // and 1 that reproduces V exactly, and for a pure rotation it is the slerp.
   private static Matrix4f viewProjAt(float phase) {
      viewPrevKept.getNormalizedRotation(rotPrev);
      viewCurrKept.getNormalizedRotation(rotCurr);
      restOf(viewPrevKept, rotPrev, restPrev);
      restOf(viewCurrKept, rotCurr, restCurr);
      noteViewRest();
      restPrev.lerp(restCurr, phase, restMid);
      rotPrev.slerp(rotCurr, phase);
      return projPrevKept.lerp(projCurrKept, phase, viewProjMid).rotate(rotPrev).mul(restMid);
   }

   /** N = R^-1 * V: what the view matrix holds besides its rotation. */
   private static void restOf(Matrix4f view, org.joml.Quaternionf rotation, Matrix4f out) {
      out.rotation(rotation.conjugate(conjugated)).mul(view);
   }

   private static final org.joml.Quaternionf conjugated = new org.joml.Quaternionf();
   private static final Matrix4f restPrev = new Matrix4f();
   private static final Matrix4f restCurr = new Matrix4f();
   private static final Matrix4f restMid = new Matrix4f();
   private static long viewRestLoggedAt;

   /**
    * One log line, at most every ten seconds, when the current view matrix is NOT
    * a pure rotation -- the measurement behind the note above. Nothing is decided
    * from it; it says whether the "shake while walking" had this cause.
    */
   private static void noteViewRest() {
      float rest = Math.max(
         Math.max(Math.abs(restCurr.m30()), Math.abs(restCurr.m31())),
         Math.max(Math.abs(restCurr.m32()), Math.max(Math.abs(restCurr.m00() - 1.0F), Math.abs(restCurr.m11() - 1.0F)))
      );
      long now = System.nanoTime();
      if (rest > 1.0E-4F && now - viewRestLoggedAt > 10_000_000_000L && ResolutionScalerConfig.get().isPerformanceOverlayEnabled()) {
         viewRestLoggedAt = now;
         ResolutionScaler.LOGGER
            .info(
               "ResolutionScaler: матрица вида — не чистый поворот: сдвиг ({}, {}, {}), масштаб ({}, {}); промежуточная камера его учитывает",
               restCurr.m30(),
               restCurr.m31(),
               restCurr.m32(),
               restCurr.m00(),
               restCurr.m11()
            );
      }
   }

   /** Synthetic frames built for the cycle that is being presented. */
   public static int syntheticThisCycle() {
      return syntheticThisCycle;
   }

   /**
    * The images this cycle still owes the display, in DISPLAY ORDER, after the
    * first synthetic frame has gone out at the end of the loop.
    *
    * <p>At 2x that is one image, the held real frame. At 3x it is two: the second
    * synthetic frame (phase 2/3), then the real one. At 4x it is three: phases
    * 2/4 and 3/4, then the real one. Scene time only moves forwards, so the order
    * is fixed and the caller never chooses.
    */
   @Nullable
   public static RenderTarget pendingFrame(int index) {
      if (index < 0) {
         return null;
      }

      // The synthetic frames still owed come first, in phase order: index 0 is
      // the SECOND synthetic frame of the cycle (the first one went out at the
      // end of the loop), which lives in extraTargets[0].
      int owedSynthetic = syntheticThisCycle - 1;
      if (index < owedSynthetic) {
         return extraTargets[index];
      }

      // Then the real frame, and nothing after it.
      return index == owedSynthetic && heldValid ? heldTarget : null;
   }

   /**
    * Keep the finished frame that was just handed to {@link #generate} so it can
    * go out half a frame later. Must be called AFTER generate (which reads the
    * same texture as FullSampler) and BEFORE Minecraft clears the target for the
    * next frame.
    */
   public static void holdRealFrame(RenderTarget realMain) {
      heldValid = false;
      if (heldTarget == null || realMain.width != width || realMain.height != height) {
         return;
      }

      Tex source = GpuCompat.colorTexture(realMain);
      Tex destination = GpuCompat.colorTexture(heldTarget);
      if (source == null || destination == null) {
         return;
      }

      GpuCompat.copyTexture(GpuCompat.encoder(), source, destination, width, height);
      heldValid = true;
   }

   @Nullable
   public static RenderTarget getHeldFrame() {
      return heldValid ? heldTarget : null;
   }

   /**
    * Drop the interpolation history. Deliberately does NOT drop the held frame:
    * that one is a finished real frame that has been counted but not yet
    * displayed, and throwing it away would skip a real frame outright. It is
    * only invalidated where its texture actually goes away -- a resize or a
    * release.
    */
   public static void invalidate() {
      hasPrevWorld = false;
      heldValid = false;
      simpleCaptured = false;
      simpleHasCamera = false;
      simpleHasPrevCamera = false;
      simplePrevMaskValid = false;
      // The kept depth is as stale as the kept colour once captures stop.
      depthPairHasPrev = false;
      prevDepthValid = false;
      capturedThisFrame = false;
      entityVelView = null;
      handMaskValid = false;
      prevMaskFresh = false;
      syntheticThisCycle = 0;
   }

   /**
    * Allocate one extra phase's target, mask and info buffer the first time a
    * mode that needs it actually runs. {@code slot} is 1 for the cycle's second
    * synthetic frame and 2 for its third. Returns false if anything could not be
    * made, in which case the caller runs this cycle with fewer images -- a cycle
    * that is 3x when it meant to be 4x is a smoothness miss, while a half-built
    * one would be a crash.
    *
    * <p>ALLOCATED ONE AT A TIME, in phase order, so a machine that can afford x3
    * but not x4 keeps x3 instead of losing both: the x4 attempt fails on slot 2
    * and leaves slot 1 standing.
    */
   private static boolean ensureExtraPhase(int slot) {
      if (slot < 1 || slot > MAX_PHASES - 1) {
         return false;
      }

      int i = slot - 1;
      if (extraTargets[i] != null) {
         return true;
      }

      if (width <= 0 || halfWidth <= 0) {
         return false;
      }

      try {
         extraTargets[i] = GpuCompat.createTarget("resolutionscaler_framegen_" + slot, width, height, false);
         extraRejectMasks[i] = GpuCompat.createTexture(
            () -> "resolutionscaler_framegen_reject_" + slot, TexFmt.RED8, halfWidth, halfHeight
         );
         extraRejectViews[i] = GpuCompat.view(extraRejectMasks[i]);
         extraInfoBuffers[i] = new UboRing(() -> "resolutionscaler_framegen_info_" + slot, INFO_BYTES);
         ResolutionScaler.LOGGER
            .info(
               "ResolutionScaler: генерация кадров — выделен синтетический кадр №{} размером {}x{}",
               new Object[]{slot + 1, width, height}
            );
         return true;
      } catch (Throwable t) {
         ResolutionScaler.LOGGER
            .warn("ResolutionScaler: не удалось выделить буферы для синтетического кадра №" + (slot + 1) + ", остаюсь на меньшем множителе", t);
         releaseExtraPhase(slot);
         return false;
      }
   }

   private static void releaseExtraPhase(int slot) {
      int i = slot - 1;
      if (extraTargets[i] != null) {
         extraTargets[i].destroyBuffers();
         extraTargets[i] = null;
      }

      if (extraRejectViews[i] != null) {
         extraRejectViews[i].close();
         extraRejectViews[i] = null;
      }

      if (extraRejectMasks[i] != null) {
         extraRejectMasks[i].close();
         extraRejectMasks[i] = null;
      }

      if (extraInfoBuffers[i] != null) {
         extraInfoBuffers[i].close();
         extraInfoBuffers[i] = null;
      }

      syntheticThisCycle = 0;
   }

   private static void releaseExtraPhases() {
      for (int slot = 1; slot < MAX_PHASES; slot++) {
         releaseExtraPhase(slot);
      }
   }

   public static void releaseBuffers() {
      releaseExtraPhases();
      for (int i = 0; i < blendInfoBuffers.length; i++) {
         if (blendInfoBuffers[i] != null) {
            blendInfoBuffers[i].close();
            blendInfoBuffers[i] = null;
         }
      }

      loggedSimple = false;
      releaseSimple();
      if (simpleMaskInfoBuffer != null) {
         simpleMaskInfoBuffer.close();
         simpleMaskInfoBuffer = null;
      }

      if (simpleHandInfoBuffer != null) {
         simpleHandInfoBuffer.close();
         simpleHandInfoBuffer = null;
      }
      // OUTSIDE the worldA guard: the snapshot is allocated on its own schedule
      // (only the mode that wants it ever asks), so it can exist while the rest
      // has already gone -- and it is the largest single texture here.
      releaseDepthSnapshot();
      releaseDepthPair();
      releaseHandFrame();
      if (worldA != null) {
         worldAView.close();
         worldA.close();
         worldBView.close();
         worldB.close();
         handMaskAView.close();
         handMaskA.close();
         handMaskBView.close();
         handMaskB.close();
         uiMaskView.close();
         uiMask.close();
         uiNearbyView.close();
         uiNearby.close();
         rejectMaskView.close();
         rejectMask.close();
         synthTarget.destroyBuffers();
         heldTarget.destroyBuffers();
         worldA = null;
         worldAView = null;
         worldB = null;
         worldBView = null;
         handMaskA = null;
         handMaskAView = null;
         handMaskB = null;
         handMaskBView = null;
         uiMask = null;
         uiMaskView = null;
         uiNearby = null;
         uiNearbyView = null;
         rejectMask = null;
         rejectMaskView = null;
         halfWidth = -1;
         halfHeight = -1;
         synthTarget = null;
         heldTarget = null;
         heldValid = false;
         currWorldView = null;
         prevWorldView = null;
         currMaskView = null;
         prevMaskView = null;
         depthView = null;
         width = -1;
         height = -1;
         writeToA = true;
         maskToA = true;
         loggedActive = false;
         invalidate();
      }
   }

   private static boolean ensure(int w, int h) {
      if (worldA != null && width == w && height == h) {
         return false;
      }

      // The extra phases are sized like everything else here, so a resize has to
      // take them with it. They come back on the next cycle that asks for them.
      releaseExtraPhases();
      releaseSimple();
      releaseHandFrame();
      if (worldA != null) {
         worldAView.close();
         worldA.close();
         worldBView.close();
         worldB.close();
         handMaskAView.close();
         handMaskA.close();
         handMaskBView.close();
         handMaskB.close();
         uiMaskView.close();
         uiMask.close();
         uiNearbyView.close();
         uiNearby.close();
         rejectMaskView.close();
         rejectMask.close();
         synthTarget.destroyBuffers();
         heldTarget.destroyBuffers();
      }

      heldValid = false;
      worldA = GpuCompat.createCopyTexture(() -> "resolutionscaler_framegen_world_a", TexFmt.RGBA8, w, h);
      worldAView = GpuCompat.view(worldA);
      worldB = GpuCompat.createCopyTexture(() -> "resolutionscaler_framegen_world_b", TexFmt.RGBA8, w, h);
      worldBView = GpuCompat.view(worldB);
      handMaskA = GpuCompat.createTexture(() -> "resolutionscaler_framegen_handmask_a", TexFmt.RED8, w, h);
      handMaskAView = GpuCompat.view(handMaskA);
      handMaskB = GpuCompat.createTexture(() -> "resolutionscaler_framegen_handmask_b", TexFmt.RED8, w, h);
      handMaskBView = GpuCompat.view(handMaskB);
      uiMask = GpuCompat.createTexture(() -> "resolutionscaler_framegen_uimask", TexFmt.RGBA8, w, h);
      uiMaskView = GpuCompat.view(uiMask);
      halfWidth = Math.max(1, (w + 1) / 2);
      halfHeight = Math.max(1, (h + 1) / 2);
      uiNearby = GpuCompat.createTexture(() -> "resolutionscaler_framegen_uinearby", TexFmt.RGBA8, halfWidth, halfHeight);
      uiNearbyView = GpuCompat.view(uiNearby);
      rejectMask = GpuCompat.createTexture(() -> "resolutionscaler_framegen_reject", TexFmt.RED8, halfWidth, halfHeight);
      rejectMaskView = GpuCompat.view(rejectMask);
      maskToA = true;
      synthTarget = GpuCompat.createTarget("resolutionscaler_framegen", w, h, false);
      heldTarget = GpuCompat.createTarget("resolutionscaler_framegen_hold", w, h, false);
      width = w;
      height = h;
      writeToA = true;
      return true;
   }

   private static void ensureBuffer() {
      if (infoBuffer == null) {
         infoBuffer = new UboRing(() -> "resolutionscaler_framegen_info", INFO_BYTES);
      }

      if (uiMaskInfoBuffer == null) {
         uiMaskInfoBuffer = new UboRing(() -> "resolutionscaler_framegen_uimask_info", 16);
      }
   }

   private static void ensureMaskBuffer() {
      if (maskInfoBuffer == null) {
         maskInfoBuffer = new UboRing(() -> "resolutionscaler_framegen_maskinfo", 16);
      }
   }
}
