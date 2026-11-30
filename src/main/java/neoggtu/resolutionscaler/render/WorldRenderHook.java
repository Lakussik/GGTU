package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScaler;
import neoggtu.resolutionscaler.ResolutionScalerConfig;
import neoggtu.resolutionscaler.compat.IrisCompat;
import neoggtu.resolutionscaler.compat.IrisDepthVersionFix;
import neoggtu.resolutionscaler.compat.VersionCompat;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * Everything this mod does around the level render, in one version-independent
 * place.
 *
 * <p>=====================================================================
 * WHY THIS CLASS EXISTS -- 2026-08-21, THE 26.1.2 PORT
 * =====================================================================
 *
 * <p>All of this used to live directly in {@code GameRendererMixin}. That was
 * fine while there was one Minecraft to support, and it stopped being fine the
 * moment there were two: {@code LevelRenderer#renderLevel} changed shape between
 * 1.21.11 and 26.1.2 (three matrices and a {@code Camera} collapsed into one
 * matrix and a {@code CameraRenderState}), so the mixin's ANNOTATIONS have to
 * differ per version -- while the six hundred lines of reasoning underneath them
 * do not differ at all.
 *
 * <p>Duplicating the mixin per version would have duplicated that reasoning, and
 * every future fix would have had to be made twice or silently apply to one
 * version only. So the split runs along the seam that actually exists: the mixin
 * is reduced to "where do the projection, the view rotation and the camera
 * position come from on THIS Minecraft", and everything downstream of those
 * three inputs lives here and is shared.
 *
 * <p>Static state, like {@link FrameGenerator}, {@link TemporalAccumulator} and
 * {@link FsrUpscaler} next door -- there is exactly one GameRenderer, the
 * previous fields were per-instance only as an accident of where they were
 * written, and a static field read is no slower than an instance one.
 *
 * <p>=====================================================================
 * THE ORDER THESE ARE CALLED IN, WHICH IS LOAD-BEARING
 * =====================================================================
 *
 * <ol>
 *   <li>{@link #jitterGpuProjection} -- earlier in GameRenderer#renderLevel than
 *       anything else here, because that is where the projection buffer is
 *       filled. It both CAPTURES the unjittered projection and adds this frame's
 *       jitter to it, IN PLACE; everything below reads the result.
 *   <li>{@link #captureViewRotation} -- the view rotation handed to the level
 *       render.
 *   <li>{@link #beforeLevelRender} -- swaps the main render target.
 *   <li>{@link #afterLevelRender} -- swaps it back, runs the upscale, feeds the
 *       frame generator.
 *   <li>{@link #captureHandMask} -- at the very end of the level render.
 * </ol>
 */
public final class WorldRenderHook {
   private static TextureTarget worldTarget;
   private static int scaledWidth;
   private static int scaledHeight;
   private static RenderTarget realMainTarget;
   /**
    * Whether the upscaler's own history (accumulator, geometry, entity vectors,
    * denoiser) is currently allocated, so the branch that turns the upscaler off
    * knows whether there is anything to release.
    */
   private static boolean upscaleHistoryLive;
   private static int lastJitterWidth;
   private static int lastJitterHeight;
   private static final Matrix4f projCurr = new Matrix4f();
   private static final Matrix4f viewCurr = new Matrix4f();
   private static final Matrix4f projPrev = new Matrix4f();
   private static final Matrix4f viewPrev = new Matrix4f();
   private static final Matrix4f invViewProjCurr = new Matrix4f();
   private static final Matrix4f viewProjPrev = new Matrix4f();
   private static final float[] jitterOut = new float[2];
   private static double camXCurr;
   private static double camYCurr;
   private static double camZCurr;
   private static double camXPrev;
   private static double camYPrev;
   private static double camZPrev;
   private static float jitterNdcX;
   private static float jitterNdcY;
   private static boolean hasPrevFrame;
   private static boolean hasAccumFrame;
   /**
    * This frame's entity motion field, shared by its two consumers: the
    * accumulator (TAAU path, when its own switch is on) and frame generation
    * (every path). EntityVelocity keeps a previous-frame position per entity,
    * so it must be built AT MOST ONCE per frame -- a second call would measure
    * zero motion against the first. {@link #entityCapturedThisFrame} says
    * whether it was, since a null field also means "nothing moved".
    */
   private static TexView entityVelThisFrame;
   private static boolean entityCapturedThisFrame;

   private WorldRenderHook() {
   }

   /**
    * The size the world is ACTUALLY drawn at, or -1 while nothing is being
    * scaled. For the overlay, and the reason is the same one that put the
    * jitter verdict there: {@link TemporalJitter#smoothForRate} now refuses the
    * walk below a render scale, so the setting that decides it has to be
    * readable from inside the game or the rule cannot be checked against what
    * the screen is doing.
    *
    * <p>Reports the TARGET rather than {@code renderScale * mainTarget}, so the
    * rounding in the two {@code Math.round} calls above is in the number the
    * player reads instead of being recomputed slightly differently here. -1 --
    * not the full resolution -- when the upscaler is off, because "no world
    * target exists" and "the world target happens to be full size" are
    * different facts and the caller decides how to say the first one.
    */
   public static int renderWidth() {
      return worldTarget != null ? scaledWidth : -1;
   }

   /** Companion to {@link #renderWidth}; the same -1 means the same thing. */
   public static int renderHeight() {
      return worldTarget != null ? scaledHeight : -1;
   }

   /** Camera rotation only -- Minecraft renders camera-relative, the translation rides in DeltaCam. */
   public static void captureViewRotation(Matrix4fc viewRotation) {
      viewCurr.set(viewRotation);
   }

   /**
    * Records the UNJITTERED projection for the accumulator and produces this
    * frame's JITTERED one for the render to use. Called from the one hook every
    * version has: the argument of {@code ProjectionMatrixBuffer#getBuffer}.
    *
    * <p>=====================================================================
    * INTO THE CALLER'S MATRIX, AND WHY THERE IS NO LONGER A COPY
    * =====================================================================
    *
    * <p>A copy reaches whoever reads the ARGUMENT: vanilla (through the buffer
    * this call fills), Iris (Sodium wraps this very call and keeps a copy of the
    * argument), Voxy (it carries over {@code field^-1 * projection} from Sodium's
    * terrain matrices) and, on 1.21.11, the level render itself through
    * {@link #captureProjection}. It does NOT reach anything that holds the
    * caller's own object -- Distant Horizons 3.3 and newer capture that local.
    *
    * <p>Content rendered without the jitter is not merely un-improved, it is
    * actively WORSE than it would be with no upscaler at all, because the
    * accumulator undoes a shift that was never applied: the LODs slide by up to
    * half a low-res pixel in a new direction every frame, at any frame rate, and
    * they never accumulate anything. Both halves of that were reported from the
    * game -- a shake identical at 200 fps and at 20, and "standing still the LODs
    * look like I just lowered the resolution".
    *
    * <p>It WAS a setting for a while, because the same question had produced two
    * wrong attributions and a toggle settles in one session what two builds could
    * not. It is settled: the switch shipped on, every report since was taken with
    * it on, and the copy path it guarded has not been the shipping behaviour on
    * any version for weeks. The release cleanup takes both the switch and the
    * copy out, which also removes a matrix copy from every frame.
    *
    * <p>SAFE TO MUTATE, checked in the bytecode of all three versions: the object
    * is built fresh every frame ({@code new Matrix4f().perspective(...)} on
    * 1.21.11, {@code new Matrix4f(cameraRenderState.projectionMatrix)} on 26.x),
    * so the offset cannot accumulate; {@code getBuffer} does not keep the
    * reference; and the only later reader is the level render's own projection
    * argument, which is the same object and is meant to have it.
    *
    * <p>{@code projCurr} IS TAKEN FIRST, and by value: it is what the accumulator
    * reprojects with and it must stay unjittered. Taking it at the top also covers
    * the early returns below, where no jitter is produced at all.
    */
   public static Matrix4f jitterGpuProjection(Matrix4f projection) {
      // FIRST, and by value -- see the last paragraph of the header.
      projCurr.set(projection);
      jitterNdcX = 0.0F;
      jitterNdcY = 0.0F;
      ResolutionScalerConfig config = ResolutionScalerConfig.get();
      if (!config.isUpscalingEnabled()) {
         TemporalJitter.reset();
         return projection;
      }

      // JITTER ONLY WHEN SOMETHING ACCUMULATES ACROSS FRAMES. Otherwise it is
      // not merely useless, it actively shimmers, and this is where the shimmer
      // that survived every experiment in the accumulator actually lived.
      //
      // MEASU picks its 2x2 input quad with floor(gl_FragCoord.xy * scale - 0.5
      // - jitterPix). The compensation is correct -- it has to read at the
      // jittered position -- but the quad index is an INTEGER, so for output
      // pixels near a quad boundary it flips to the neighbouring quad as soon as
      // the jitter crosses a texel edge. MEASU then classifies that quad with
      // DISCRETE pattern matching, so the flip is a step change in the output,
      // not a sub-pixel slide. New jitter every frame means that step happens
      // every frame, along every quad boundary in the image.
      //
      // MEASURED 2026-08-14, with the spatial-only diagnostic that has since been
      // removed: the spatial path WITH the jitter still applied shimmers, while
      // the full temporal path in the same scene at the same moment does not.
      // That also retired the older explanation that blamed the accumulator's
      // clip box -- the accumulator was never involved.
      if (!config.isTemporalUpscale()) {
         TemporalJitter.reset();
         return projection;
      }

      RenderTarget realMain = VersionCompat.mainTarget(Minecraft.getInstance());
      int width = Math.max(1, Math.round(realMain.width * config.getRenderScale()));
      int height = Math.max(1, Math.round(realMain.height * config.getRenderScale()));
      if (width != lastJitterWidth || height != lastJitterHeight) {
         TemporalJitter.reset();
         lastJitterWidth = width;
         lastJitterHeight = height;
      }

      // The user's toggle is a master switch; whether the walk actually runs is
      // the frame rate's call AND the render scale's, because it is free only
      // while the history window still covers the cycle and only while what it
      // leaves behind is too small to see -- see TemporalJitter#smoothForRate.
      // The scale is handed in rather than read there so that this stays the one
      // place the resolved jitter is decided.
      int jitterPoints = config.getJitterPoints();
      int jitterOrder = TemporalJitter.orderForRate(
         config.isTaauSmoothJitterOrder(), TemporalAccumulator.sustainedFps(), jitterPoints, config.getRenderScale()
      );
      boolean smoothOrder = jitterOrder != TemporalJitter.ORDER_NATURAL;
      TemporalJitter.next(jitterPoints, jitterOrder, config.getRenderScale(), jitterOut);
      // Amplitude scaling goes HERE, on the offset itself, before it becomes
      // NDC -- not on any consumer. The sequence still advances at full rate
      // and still covers the output grid, only the swing shrinks, so the
      // accumulator, the shaderpack's projection and the frame generator all
      // see one consistent jitter without any of them being told about the
      // setting. Scaling it further downstream would leave the shader
      // reconstructing motion vectors from an offset the world was not
      // rendered with, which is the exact bug this file's header describes.
      // The rate factor is the mod's own, and it is handed the ordering because
      // that is what it was ever compensating for -- the amplitude cut was
      // measured with the walk on, and a natural order at a low frame rate gets
      // the full design amplitude. See TemporalJitter#rateScale.
      float jitterScale = TemporalJitter.rateScale(TemporalAccumulator.sustainedFps(), smoothOrder);
      TemporalJitter.recordScale(jitterScale);
      TemporalJitter.logState(TemporalAccumulator.sustainedFps(), jitterPoints, width, height, config.getRenderScale());
      float jitterX = jitterOut[0] * jitterScale * 2.0F / width;
      float jitterY = jitterOut[1] * jitterScale * 2.0F / height;
      jitterNdcX = jitterX;
      jitterNdcY = jitterY;
      // INTO THE CALLER'S OWN MATRIX, so that a renderer holding that object --
      // Distant Horizons 3.3 and newer -- draws with the same jitter as
      // everything else. projCurr was taken by value at the top, so the
      // accumulator still reprojects with an unjittered matrix.
      //
      // WAS A SWITCH UNTIL THE RELEASE CLEANUP, and what it settled is settled:
      // DH 3.3.x reads the LOCAL of GameRenderer#renderLevel and is NOT covered
      // by substituting the argument, so without this its LODs are jittered by
      // nothing, slide half a low-res pixel a frame and get no temporal
      // reconstruction at all ("on 26.2 it shakes the same at 200 fps as at 20",
      // "standing still, the LODs look like I just lowered the resolution").
      // The cost is bounded because the caller's matrix is a fresh object every
      // frame on all three versions -- verified in bytecode -- so the offset
      // cannot accumulate, and nothing else reads that local.
      projection.m20(projection.m20() + jitterX);
      projection.m21(projection.m21() + jitterY);
      return projection;
   }

   /**
    * 1.21.11 ONLY: the projection argument of {@code LevelRenderer#renderLevel},
    * which is what the terrain, the entities and Distant Horizons 3.0.1 all read
    * on that version.
    *
    * <p>IT HANDS BACK WHAT IT WAS GIVEN, and that is the correct behaviour rather
    * than a stub. It runs AFTER {@link #jitterGpuProjection} -- {@code getBuffer}
    * is invoked earlier in {@code GameRenderer#renderLevel}, bytecode offsets 334
    * and 480 -- and that call jitters the caller's matrix IN PLACE, so by the time
    * the level render is handed its argument the jitter is already in it. The
    * method stays because the substitution point is version-specific knowledge
    * worth keeping in one named place, and because a mixin that hands back the
    * original is free.
    *
    * <p>NO {@code projCurr} WRITE HERE, and that is the whole of the trap this
    * method used to carry: the object handed to the level render IS the jittered
    * one, and capturing the accumulator's reprojection matrix from it would make
    * every motion vector in the frame wrong by the jitter. {@code projCurr} is
    * taken in {@link #jitterGpuProjection}, from the same object, one call earlier
    * and before anything was added to it.
    */
   public static Matrix4f captureProjection(Matrix4f projection) {
      return projection;
   }

   /**
    * Swap Minecraft's main render target for the low-resolution world target.
    *
    * @param camX the camera position, in world coordinates. Passed as three
    *             doubles rather than as the camera object so that nothing here
    *             depends on a type whose shape changed between Minecraft
    *             versions ({@code Camera} in 1.21.11, {@code CameraRenderState}
    *             in 26.1.2).
    */
   public static void beforeLevelRender(double camX, double camY, double camZ) {
      // Guarded like the present hook, and for a related reason: this one
      // REDIRECTS THE WORLD'S RENDER TARGET (see below), so a throw between here
      // and afterLevelRender would leave the game drawing into a target nothing
      // ever resolves. Falling back means never making the swap in the first
      // place. See FailSafe.
      if (FailSafe.isTripped()) {
         // Still synced: the mod being switched off is itself a change of target
         // -- the game is back on its own -- and the sky renderer has to hear
         // about that one too. See the note below.
         VersionCompat.syncSkyRenderTarget(Minecraft.getInstance());
         return;
      }

      try {
         beforeLevelRenderUnguarded(camX, camY, camZ);
      } catch (Throwable t) {
         FailSafe.trip("подготовка кадра мира", t);
         // Put the game back on its own target if the swap had already
         // happened, so this frame draws normally rather than into ours.
         restoreMainTargetAfterFailure();
      }

      // LAST, AND ON EVERY PATH, because what it asks is "which target is
      // installed NOW" -- after the swap above, after a failure has undone it,
      // and after the branch that never swaps at all. It is one reference
      // comparison unless the answer actually changed, and on every Minecraft but
      // 26.2 it is an empty method: see VersionCompat#syncSkyRenderTarget for the
      // captured-target crash it exists to prevent.
      VersionCompat.syncSkyRenderTarget(Minecraft.getInstance());
   }

   private static void beforeLevelRenderUnguarded(double camX, double camY, double camZ) {
      ResolutionScalerConfig config = ResolutionScalerConfig.get();
      // The frame boundary for BOTH instruments. The pipeline probe latches the
      // overlay flag itself rather than being gated here, because it has a fence
      // to close when the overlay goes off and an unconditional call is the only
      // way it hears about that.
      PipelineProbe.beginFrame();
      long cpuStart = PipelineProbe.mark();
      // Timed whether or not the upscaler is on, so the two can be compared
      // directly: the whole question "does this mod buy anything here" is
      // whether the world render is a large enough share of the frame for
      // shrinking it to matter.
      if (config.isPerformanceOverlayEnabled()) {
         GpuTimer.beginFrame();
         GpuTimer.begin(GpuTimer.SPAN_WORLD);
      }

      if (!config.isUpscalingEnabled()) {
         MipBias.apply(false, 1.0F, 0.0F, 1);
         // Frame generation no longer depends on the upscaler. It needs the
         // camera trail and, after the level render, a depth buffer -- with the
         // upscaler off both come from Minecraft's own main target, so nothing
         // is swapped. The depth is COPIED aside after the level render, see
         // FrameGenerator#depthSnapshot for why it has to be.
         if (config.isFrameGenerationEnabled()) {
            camXCurr = camX;
            camYCurr = camY;
            camZCurr = camZ;
         }

         // Hand back the upscaler's own history while it is off: the two
         // full-resolution RGBA8 history textures, the geometry buffers and the
         // entity motion field are together tens of megabytes of VRAM that
         // nothing is going to read.
         //
         // KEYED ON A FLAG RATHER THAN ON worldTarget, since 2026-09-22: the
         // flag says what is allocated, the target is released separately below.
         if (upscaleHistoryLive) {
            upscaleHistoryLive = false;
            hasAccumFrame = false;
            TemporalAccumulator.release();
            GeometryHistory.release();
            // Also drops the entity position history, so nothing claims motion
            // across the gap when the upscaler comes back on.
            EntityVelocity.reset();
            EntityVelocity.release();
            Denoiser.release();
            // Nothing is being issued any more, so the pipeline numbers would
            // otherwise freeze at whatever the last upscaled frame cost -- the
            // same stale-reading defect the GPU timer's STALE_FRAMES fixes.
            PipelineProbe.reset();
         }

         // The low-res world target itself.
         releaseWorldTarget();
      } else {
         // Same for switching to the classic path: its history is dead weight.
         if (!config.isTemporalUpscale() && hasAccumFrame) {
            hasAccumFrame = false;
            TemporalAccumulator.release();
            GeometryHistory.release();
            EntityVelocity.reset();
            EntityVelocity.release();
         }

         Minecraft mc = Minecraft.getInstance();
         RenderTarget realMain = VersionCompat.mainTarget(mc);
         upscaleHistoryLive = true;
         ensureWorldTarget(
            Math.max(1, Math.round(realMain.width * config.getRenderScale())),
            Math.max(1, Math.round(realMain.height * config.getRenderScale())),
            config.getRenderScale()
         );

         // The EXTRA negative stop only makes sense where something accumulates
         // it back into detail. On the classic path there is no accumulator: the
         // higher-frequency texture content it pushes through cannot be resolved
         // by a single frame, so it arrives as sparkle on distant surfaces and
         // nothing else. log2(renderScale) still applies -- that part only
         // restores the texel density the smaller render took away.
         // The anisotropy goes on BOTH paths, unlike the extra bias: it removes
         // aliasing rather than adding detail, so a single frame benefits from
         // it exactly as much as an accumulated one.
         MipBias.apply(
            true,
            config.getRenderScale(),
            config.isTemporalUpscale() ? config.getTaauMipBias() : 0.0F,
            config.getTextureAnisotropy()
         );
         camXCurr = camX;
         camYCurr = camY;
         camZCurr = camZ;
         realMainTarget = realMain;
         VersionCompat.setMainTarget(mc, worldTarget);
         IrisDepthVersionFix.bump(worldTarget);
      }

      PipelineProbe.addCpu(cpuStart);
   }

   /**
    * Make sure {@link #worldTarget} is exactly {@code w}x{@code h}, rebuilding it
    * if it is not.
    *
    * @param scale only for the log line.
    */
   private static void ensureWorldTarget(int w, int h, float scale) {
      if (worldTarget != null && scaledWidth == w && scaledHeight == h) {
         return;
      }

      if (worldTarget != null) {
         worldTarget.destroyBuffers();
      }

      worldTarget = GpuCompat.createTarget("resolutionscaler_world", w, h, true);
      // CHECKED, because the swap by the caller is the point of no return. A
      // colour+depth target can come back unusable on old drivers -- an
      // incomplete framebuffer is logged by Minecraft and returned anyway -- and
      // handing the game a target it cannot draw into produces a black screen
      // with nothing in the log to attribute it to. Throwing here instead puts
      // the whole thing through FailSafe, which turns the mod off and leaves the
      // game rendering normally.
      if (GpuCompat.colorView(worldTarget) == null || GpuCompat.depthView(worldTarget) == null) {
         worldTarget.destroyBuffers();
         worldTarget = null;
         scaledWidth = -1;
         scaledHeight = -1;
         throw new IllegalStateException("не удалось создать буфер мира " + w + "x" + h + " (цвет или глубина отсутствуют)");
      }

      scaledWidth = w;
      scaledHeight = h;
      hasPrevFrame = false;
      hasAccumFrame = false;
      ResolutionScaler.LOGGER.info("ResolutionScaler: world target {}x{} (scale={})", new Object[]{w, h, scale});
   }

   /** The other half of {@link #ensureWorldTarget}: give the VRAM back. */
   private static void releaseWorldTarget() {
      if (worldTarget != null) {
         worldTarget.destroyBuffers();
         worldTarget = null;
         scaledWidth = -1;
         scaledHeight = -1;
         PipelineProbe.reset();
      }
   }

   /** Swap the real target back, run the upscale, feed the frame generator. */
   public static void afterLevelRender() {
      // Guarded, and the fallback here is not "do nothing": if the target was
      // swapped in beforeLevelRender, the game is drawing into ours right now
      // and something has to give it back. See FailSafe.
      if (FailSafe.isTripped()) {
         restoreMainTargetAfterFailure();
         return;
      }

      try {
         afterLevelRenderUnguarded();
      } catch (Throwable t) {
         FailSafe.trip("сборка кадра мира", t);
         restoreMainTargetAfterFailure();
      }
   }

   /**
    * Hand Minecraft its own render target back after a failure, so the rest of
    * the frame -- and every frame after it -- draws exactly as it would with the
    * mod absent. Safe to call when no swap ever happened.
    */
   private static void restoreMainTargetAfterFailure() {
      try {
         if (realMainTarget != null) {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null) {
               VersionCompat.setMainTarget(mc, realMainTarget);
            }

            realMainTarget = null;
         }
      } catch (Throwable ignored) {
         // Already on the failure path; there is nothing further to try.
      }
   }

   private static void afterLevelRenderUnguarded() {
      ResolutionScalerConfig config = ResolutionScalerConfig.get();
      long cpuStart = PipelineProbe.mark();
      GpuTimer.end(GpuTimer.SPAN_WORLD);
      entityVelThisFrame = null;
      entityCapturedThisFrame = false;

      // THE REPROJECTION MATRICES ARE BUILT HERE, FOR EVERY PATH -- 4.0.1,
      // 2026-08-21. They used to be built inside the TEMPORAL branch of
      // doAccumulate() and nowhere else, while BOTH FrameGenerator.captureWorld
      // call sites below read them unconditionally. So on the classic upscale
      // path, and with the upscaler switched off entirely, frame generation was
      // handed a pair of matrices that no code had ever written: two IDENTITIES.
      //
      // What that does is worth writing down, because the symptom does not look
      // like "wrong matrices". With both matrices identity, framegen.fsh's
      // motionAt() unprojects to posH = (ndc, 1), adds DeltaCam, and projects
      // with w = 1 again, so it comes out as
      //
      //     mv = -DeltaCam.xy / 2
      //
      // -- a single screen-space shift for the WHOLE screen, with no dependence
      // on depth at all, and taken along WORLD axes rather than camera ones. At
      // walking speed DeltaCam.xy is about 0.07 blocks per frame, i.e. roughly
      // 90 output pixels at 1440p, which is well under framegen's MAX_MOTION
      // bail-out of 0.25 -- so the synthetic frame was not rejected, it was
      // built, displaced by ~45 pixels, and shown.
      //
      // Alternating that against the correct real frame is a doubling at the
      // PRESENT rate, i.e. twice the frame rate, which is why it reads as a fast
      // blur rather than as the frame-rate shimmer jitter produces. It shows up
      // on near objects first because flat distant terrain and sky look much the
      // same after a uniform shift, so the reject pass has nothing to catch
      // there, while a detailed nearby surface doubles visibly. Standing still
      // and turning hid it completely: DeltaCam is then ~0, so the displacement
      // this bug produced went to zero with it. (At the time a static camera also
      // suppressed generation outright; that gate was removed on 2026-09-06 --
      // see the note at the top of FrameGenerator#generate -- which is why this
      // paragraph now explains the symptom by DeltaCam alone.)
      //
      // Camera-relative rendering is what makes this the right place: viewCurr is
      // rotation only, the translation rides in DeltaCam, and projPrev/viewPrev
      // still hold the previous frame's values until they are advanced at the
      // bottom of this method.
      invViewProjCurr.set(projCurr).mul(viewCurr).invert();
      viewProjPrev.set(projPrev).mul(viewPrev);

      // Frame generation with the upscaler OFF: no target was swapped, so the
      // world and its depth are Minecraft's own, and only the camera trail has
      // to be advanced afterwards.
      if (realMainTarget == null) {
         // COLOUR GRADING WITHOUT THE UPSCALER -- 2026-09-20. The grade lives in
         // the sharpen pass, which is the tail of the upscale chain, so switching
         // the upscaler off switched the grade off with it and nothing said so.
         //
         // BEFORE the frame-generation capture below, and that ordering is the
         // whole of the correctness here: the capture is what the synthetic
         // frames are built from, so a grade applied after it would show graded
         // real frames alternating with ungraded synthetic ones -- a flicker at
         // half the present rate, which is far worse than no grade at all.
         //
         // Costs nothing when there is nothing to do: IDENTITY is the preset
         // every config ships with.
         ColorGradeParams grade = ColorGrader.paramsFor(config.getColorGrading());
         if (!ColorGradeParams.IDENTITY.equals(grade)) {
            RenderTarget graded = VersionCompat.mainTarget(Minecraft.getInstance());
            if (graded != null) {
               FsrUpscaler.postProcessInPlace(graded, config.getSharpness(), config.getMcasTuning(), grade);
            }
         }

         if (config.isFrameGenerationEnabled()) {
            // THE SAME GATE THE UPSCALE BRANCH HAS ALWAYS HAD, added here
            // 2026-09-22. It was missing, and the cost was not subtle: while the
            // auto-disable has generation bypassed, captureWorld below still ran
            // a full-resolution RGBA8 copy every single frame for a consumer that
            // never runs. captureHandMask IS gated, so handMaskValid stayed
            // false, so canInterpolate was false, so generate() threw the copy
            // away -- every frame, ~15 MB of traffic at 1440p, for nothing.
            if (!FramePacer.isGenerationActive()) {
               FrameGenerator.invalidate();
            } else if (!FrameGenerator.isSimple()) {
               // The simple mode blends finished frames and needs nothing from the
               // world render -- skipping this is most of what makes it cheap.
               RenderTarget main = VersionCompat.mainTarget(Minecraft.getInstance());
               TexView fgDepth = main == null ? null : GpuCompat.depthView(main);
               if (fgDepth != null) {
                  FrameGenerator.captureWorld(
                     main,
                     main,
                     fgDepth,
                     invViewProjCurr,
                     viewProjPrev,
                     projPrev,
                     viewPrev,
                     projCurr,
                     viewCurr,
                     (float)(camXCurr - camXPrev),
                     (float)(camYCurr - camYPrev),
                     (float)(camZCurr - camZPrev),
                     0.0F,
                     0.0F,
                     hasPrevFrame,
                     // Take the depth away from Minecraft before it wipes it, a
                     // few statements from now. CHOSEN 2026-09-23 out of three
                     // fixes that all passed in game: a whole-world target
                     // (colour+depth, plus a colour blit every frame) cost the
                     // most; an early hand mask cost nothing but left every
                     // motion vector at the far plane, i.e. parallax-free while
                     // walking; this is one depth copy and fixes both.
                     true,
                     // Half the display is plenty: the field is one flat vector
                     // per screen box, there is no detail in it to resolve.
                     entityMotionFor(Math.max(1, main.width / 2), Math.max(1, main.height / 2))
                  );
               }
            } else {
               // Simple mode: one colour copy and the camera, nothing else.
               RenderTarget main = VersionCompat.mainTarget(Minecraft.getInstance());
               if (main != null) {
                  FrameGenerator.captureSimple(main, GpuCompat.depthView(main), projCurr, viewCurr, simpleHandMax());
               }
            }

            // OUTSIDE the depth test since 2026-09-22, to match the upscale
            // branch. It used to sit inside it, so a frame that could not get a
            // depth view left camPrev where it was and handed the NEXT frame a
            // DeltaCam covering two frames of movement.
            advanceHistory();
         } else {
            // Frame generation is this path's only reader of the entity field.
            EntityVelocity.reset();
            EntityVelocity.release();
         }
      } else {
         Minecraft mc = Minecraft.getInstance();
         VersionCompat.setMainTarget(mc, realMainTarget);
         int outWidth = realMainTarget.width;
         int outHeight = realMainTarget.height;
         GpuTimer.begin(GpuTimer.SPAN_UPSCALE);
         doAccumulate(config, outWidth, outHeight);
         GpuTimer.end(GpuTimer.SPAN_UPSCALE);
         // Nothing to capture while frame generation is bypassing itself -- see
         // FramePacer#generationWorthwhile. The capture is a full-resolution copy
         // every frame, so skipping it is the point; invalidating tells the
         // generator not to interpolate against that stale colour when it comes
         // back.
         if (config.isFrameGenerationEnabled() && !FramePacer.isGenerationActive()) {
            FrameGenerator.invalidate();
         }

         if (config.isFrameGenerationEnabled() && FramePacer.isGenerationActive() && FrameGenerator.isSimple()) {
            // Simple mode: the upscaled world is in the main target now, before
            // the vanilla hand and the GUI.
            FrameGenerator.captureSimple(realMainTarget, GpuCompat.depthView(worldTarget), projCurr, viewCurr, simpleHandMax());
         }

         if (config.isFrameGenerationEnabled() && FramePacer.isGenerationActive() && !FrameGenerator.isSimple()) {
            TexView fgDepth = GpuCompat.depthView(worldTarget);
            if (fgDepth != null) {
               FrameGenerator.captureWorld(
                  realMainTarget,
                  worldTarget,
                  fgDepth,
                  invViewProjCurr,
                  viewProjPrev,
                  projPrev,
                  viewPrev,
                  projCurr,
                  viewCurr,
                  (float)(camXCurr - camXPrev),
                  (float)(camYCurr - camYPrev),
                  (float)(camZCurr - camZPrev),
                  jitterNdcX,
                  jitterNdcY,
                  hasPrevFrame,
                  // Never: this depth is OURS and survives to the present on its
                  // own. The snapshot exists for the path where it does not.
                  false,
                  // Already built by the accumulator when it wanted one; built
                  // here otherwise (classic path, or TAAU with its switch off).
                  entityMotionFor(worldTarget.width, worldTarget.height)
               );
            }
         }

         advanceHistory();
         realMainTarget = null;
      }

      // THE FENCE GOES HERE, after everything this mod issues for the frame and
      // before the CPU span is closed: what the next frame asks is whether the
      // GPU had run out of this work by then. Costs one glFenceSync per frame,
      // and only while the overlay is on.
      PipelineProbe.fenceHere();
      PipelineProbe.addCpu(cpuStart);
   }

   /**
    * AND NOT WHILE GENERATION IS BYPASSING ITSELF, 2026-09-20. This is a
    * full-resolution pass, and the only thing that ever reads its output is the
    * interpolation in framegen.fsh; when {@link FramePacer#isGenerationActive}
    * is false, {@code afterLevelRender} has already invalidated the generator
    * and no synthetic frame will be built, so the mask was being drawn every
    * frame for a consumer that does not run.
    *
    * <p>Exactly the gate the world capture next door already has, and for the
    * same reason it was put there: "the capture is a full-resolution copy every
    * frame, so skipping it is the point". The two now agree, which also means
    * the mask can never be newer than the colour it belongs to.
    */
   /** The Iris hand depth cutoff for the simple generation's mask; 0 without a shaderpack. */
   private static float simpleHandMax() {
      return IrisCompat.isShaderPackInUse() ? TemporalAccumulator.handDepthMax() : 0.0F;
   }

   public static void captureHandMask() {
      if (ResolutionScalerConfig.get().isFrameGenerationEnabled() && FramePacer.isGenerationActive() && !FrameGenerator.isSimple()) {
         FrameGenerator.captureHandMask(VersionCompat.mainTarget(Minecraft.getInstance()));
      }
   }

   /**
    * This frame's entity motion field at {@code w}x{@code h}, building it if
    * nothing has yet this frame. Must run BEFORE {@link #advanceHistory}, which
    * overwrites the previous-frame matrices it projects through.
    */
   private static TexView entityMotionFor(int w, int h) {
      if (!entityCapturedThisFrame) {
         entityCapturedThisFrame = true;
         // The renderer draws entities at their INTERPOLATED positions -- see
         // the note at the accumulator's call.
         entityVelThisFrame = EntityVelocity.capture(
            w,
            h,
            projCurr,
            viewCurr,
            projPrev,
            viewPrev,
            camXCurr,
            camYCurr,
            camZCurr,
            camXPrev,
            camYPrev,
            camZPrev,
            VersionCompat.partialTick(Minecraft.getInstance()),
            hasPrevFrame
         );
      }

      return entityVelThisFrame;
   }

   /** Whether frame generation will build a synthetic frame from this one. */
   private static boolean generationWantsFrame(ResolutionScalerConfig config) {
      return config.isFrameGenerationEnabled() && FramePacer.isGenerationActive();
   }

   /**
    * This frame becomes the previous one. Both call sites did this identically
    * and inline; the only reason it was written twice is that the two branches
    * grew separately.
    */
   private static void advanceHistory() {
      projPrev.set(projCurr);
      viewPrev.set(viewCurr);
      camXPrev = camXCurr;
      camYPrev = camYCurr;
      camZPrev = camZCurr;
      hasPrevFrame = true;
   }

   private static void doAccumulate(ResolutionScalerConfig config, int outWidth, int outHeight) {
      TexView depth = GpuCompat.depthView(worldTarget);
      // NDC jitter back to low-res pixels: jitterNdc = jitterPix * 2 / lowSize.
      // MEASU subtracts these so its output stops sliding around every frame --
      // see the derivation in measu.fsh.
      float jitterPixX = jitterNdcX * scaledWidth * 0.5F;
      float jitterPixY = jitterNdcY * scaledHeight * 0.5F;
      // The before/after split shows the frame as RENDERED -- before the denoiser
      // and every other pass of ours -- because that is what "without the
      // upscaler" means. Withdrawn at the end so nothing else picks it up.
      CompareView.offer(GpuCompat.colorView(worldTarget), worldTarget.width, worldTarget.height, outWidth, jitterPixX, jitterPixY);

      try {
         accumulateAndSharpen(config, outWidth, outHeight, depth, jitterPixX, jitterPixY);
      } finally {
         CompareView.clear();
      }
   }

   private static void accumulateAndSharpen(
      ResolutionScalerConfig config, int outWidth, int outHeight, TexView depth, float jitterPixX, float jitterPixY
   ) {
      // The shaderpack's own sampling noise comes off FIRST, while a blotch of
      // it is still one texel wide and before anything has copied it around. It
      // returns the input untouched when the pass is off, so both paths below
      // read this the same way and neither knows whether it ran. See denoise.fsh
      // for why this is the right place and for what the filter is not allowed
      // to touch.
      TexView lowColor = Denoiser.filter(
         GpuCompat.colorView(worldTarget),
         depth,
         worldTarget.width,
         worldTarget.height,
         config.getShaderNoiseStrength(),
         config.getSkyNoiseStrength()
      );
      if (depth == null || !config.isTemporalUpscale()) {
         FsrUpscaler.upscale(
            lowColor,
            depth,
            worldTarget.width,
            worldTarget.height,
            outWidth,
            outHeight,
            GpuCompat.colorView(realMainTarget),
            jitterPixX,
            jitterPixY,
            config.getSharpness(),
            config.getMcasTuning(),
            config.getFxaaTuning(),
            ColorGrader.paramsFor(config.getColorGrading())
         );
         hasAccumFrame = false;
         // The classic path never reads a previous frame, so the record and its
         // two low-res targets are dead weight -- and leaving a stale one behind
         // would be worse than dead, because the next temporal frame would
         // compare against geometry from before the switch.
         GeometryHistory.release();
         // ...except the entity field while frame generation reads it: it is
         // built after this, in afterLevelRender, and resetting it here every
         // frame would leave it no previous positions to measure against.
         if (!generationWantsFrame(config)) {
            EntityVelocity.reset();
            EntityVelocity.release();
         }
      } else {
         // The two reprojection matrices are built once per frame in
         // afterLevelRender, for every path -- see the note there for why
         // computing them only here was the frame-generation bug.
         // ...unless the temporal path is itself using them for FXAA, in which
         // case releasing them every frame would reallocate 30 MB every frame.
         if (!config.isTemporalFxaa() || config.getFxaaStrengthPercent() <= 0) {
            FsrUpscaler.releaseSpatialTargets();
         }
         // Records THIS frame's low-res depth and shading and hands back the
         // record made LAST frame, which is what lets the accumulator ask
         // whether a pixel's history is about a surface that was visible. Must
         // run AFTER the denoiser, because the shading-change test compares the
         // luma written here against a luma the accumulator computes from the
         // same image.
         TaauTuning taau = config.getTaauTuning();
         TexView geomPrev = null;
         if (taau.needsGeometryHistory()) {
            geomPrev = GeometryHistory.capture(
               depth,
               lowColor,
               worldTarget.width,
               worldTarget.height,
               IrisCompat.isShaderPackInUse() ? TemporalAccumulator.handDepthMax() : 0.0F
            );
         } else {
            GeometryHistory.release();
         }

         // A1: the true screen-space motion of everything that moves on its own.
         // Runs before the accumulator and returns null whenever nothing was
         // moving, which is the common case and costs nothing at all -- see
         // EntityVelocity.
         TexView entityVel = null;
         if (taau.entityMotion()) {
            // The renderer draws entities at their INTERPOLATED positions, so
            // the splat has to be built at the same instant or the boxes sit
            // where the entities were on the last tick -- up to six frames of
            // motion away at a high frame rate. false = do not use the paused
            // clock; a paused game does not move entities, and the frozen
            // fraction is the right one to interpolate with. Built through the
            // shared once-per-frame entry, because frame generation reads the
            // same field afterwards.
            entityVel = entityMotionFor(worldTarget.width, worldTarget.height);
         } else if (!generationWantsFrame(config)) {
            // reset() as well as release(): without it, switching the feature
            // back on would compare each entity against wherever it was when
            // the feature was switched OFF -- an arbitrary interval, and the
            // one frame of wild vectors it produces is exactly the artifact
            // this whole mechanism exists to remove. Not while frame generation
            // is running: it builds the field itself, after the accumulator.
            EntityVelocity.reset();
            EntityVelocity.release();
         }

         // No MEASU pass here any more: the accumulator builds its own fallback
         // out of the low-res samples it already reads. That removed a
         // full-resolution pass and a full-resolution RGBA8 target from every
         // temporal frame -- see the header of accumulate.fsh.
         TexView blended = TemporalAccumulator.accumulate(
            depth,
            lowColor,
            geomPrev,
            // This frame's record, written moments ago by the same pass. The
            // accumulator reads the dilation winner out of it instead of
            // repeating that search per output pixel, and the coverage test
            // compares it against the previous one.
            taau.needsGeometryHistory() ? GeometryHistory.current() : null,
            entityVel,
            worldTarget.width,
            worldTarget.height,
            invViewProjCurr,
            viewProjPrev,
            (float)(camXCurr - camXPrev),
            (float)(camYCurr - camYPrev),
            (float)(camZCurr - camZPrev),
            jitterNdcX,
            jitterNdcY,
            jitterPixX,
            jitterPixY,
            hasPrevFrame,
            // Bit-for-bit identical camera means a bit-for-bit identical
            // reprojection, i.e. a motion vector of exactly zero. Checked here
            // rather than in the shader because it is one comparison per frame
            // instead of one per pixel, and because the shader cannot see the
            // previous matrices except through the ones it is handed.
            projCurr.equals(projPrev)
               && viewCurr.equals(viewPrev)
               && camXCurr == camXPrev
               && camYCurr == camYPrev
               && camZCurr == camZPrev,
            outWidth,
            outHeight,
            taau,
            hasAccumFrame
         );
         // Optional spatial anti-aliasing between the accumulator and the
         // sharpener, in the same order the classic path uses. Off by default;
         // see FsrUpscaler#antialias for why this path can need it at all.
         TexView sharpenSource = config.isTemporalFxaa()
            ? FsrUpscaler.antialias(
               blended, outWidth, outHeight, config.getFxaaTuning(), config.getFxaaStrengthPercent())
            : blended;
         FsrUpscaler.sharpen(
            sharpenSource,
            outWidth,
            outHeight,
            GpuCompat.colorView(realMainTarget),
            config.getSharpness(),
            config.getMcasTuning(),
            ColorGrader.paramsFor(config.getColorGrading())
         );
         hasAccumFrame = true;
      }
   }
}
