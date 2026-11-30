package neoggtu.resolutionscaler.compat;

import neoggtu.resolutionscaler.ResolutionScaler;
import neoggtu.resolutionscaler.mixin.client.LevelRendererAccessor;
import neoggtu.resolutionscaler.mixin.client.MinecraftAccessor;
import neoggtu.resolutionscaler.render.FramePresentHook;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.SurfaceException;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.network.chat.Component;

/**
 * The 26.2 copy. Reasoning and signatures are in the 1.21.11 one.
 *
 * <p>=====================================================================
 * SHOWING AN IMAGE IS A DIFFERENT MECHANISM ON THIS VERSION
 * =====================================================================
 *
 * <p>{@code RenderTarget.blitToScreen()}, {@code RenderSystem.flipFrame} and
 * {@code GpuDevice.presentFrame()} were all deleted -- every one of the three
 * points this mod's frame generation stood on. Presentation is now a
 * {@code GpuSurface} owned by {@code Minecraft}, driven by an explicit triple that
 * vanilla runs once per frame inside {@code renderFrame} (offsets from the real
 * bytecode):
 *
 * <pre>
 *   ~214  windowSurface.acquireNextTexture()
 *    622  windowSurface.blitFromTexture(encoder, gameRenderer.mainRenderTarget().getColorTextureView())
 *    706  windowSurface.present()
 * </pre>
 *
 * <p>THAT IS BETTER FOR THIS MOD, not worse. Showing several images in one frame
 * used to mean calling glfwSwapBuffers behind Minecraft's back and hoping the back
 * buffer still held what we drew -- the mechanism behind the "frozen screen with
 * one live band of scanlines" defect of 2026-09-04, whose full account is in
 * FramePresenter. Here, acquiring and presenting are operations the API offers,
 * and the surface can even be asked whether it currently holds an image.
 */
public final class VersionCompat {
   /**
    * Bit per channel, in the order glColorMask takes them -- unchanged from
    * 26.1.2, where it was read out of the bytecode of _colorMask(int).
    */
   private static final int MASK_RED = 1;
   private static final int MASK_GREEN = 2;
   private static final int MASK_BLUE = 4;
   private static final int MASK_ALPHA = 8;
   /**
    * The target the sky renderer was last rebuilt against. Weak on purpose: this
    * is an identity check and nothing more, and a strong reference would keep a
    * destroyed low-resolution world target alive for the rest of the session.
    * A cleared reference costs one needless rebuild, which is why it is safe.
    */
   private static WeakReference<RenderTarget> skyRenderTarget;
   private static boolean loggedSkyResetFailure;
   private static boolean loggedReacquireFailure;
   /** Cache for {@link #isZeroToOneDepth()}; see there for why one read is enough. */
   private static Boolean zeroToOneDepth;

   private VersionCompat() {
   }

   /**
    * Is another mod present? The loader answers this, not Minecraft, so it is the
    * one thing in this class that differs between FABRIC AND FORGE rather than
    * between Minecraft versions -- see the Forge copy.
    */
   public static boolean isModLoaded(String id) {
      return FabricLoader.getInstance().isModLoaded(id);
   }

   /**
    * TRUE ON 26.2: this Minecraft renders with a REVERSED depth buffer -- 1.0 at
    * the near plane, 0.0 at the far one and in the sky.
    *
    * <p>=====================================================================
    * HOW IT WAS FOUND, AND WHAT IT HAD BEEN BREAKING
    * =====================================================================
    *
    * <p>{@code Projection#getMatrix} on this version calls
    * {@code Matrix4f.setPerspective(fov, aspect, zFar, zNear, zZeroToOne)} --
    * the two planes SWAPPED, which is the standard way to build a reversed-Z
    * projection. 1.21.11 calls {@code Matrix4f.perspective(fov, aspect, 0.05f,
    * getDepthFar())} and 26.1.2 calls {@code setPerspective(..., zNear, zFar,
    * ...)}; both are the ordinary convention. Read out of the bytecode of all
    * three jars on 2026-09-18, not inferred.
    *
    * <p>The mod had been reading that buffer as though 0 were near everywhere,
    * which is not a subtle error: the depth-based dilation picked the FARTHEST
    * texel instead of the nearest, the disocclusion test had its sign inverted,
    * {@code 1/(1-d)} returned near-1 for the whole scene, the hand test never
    * fired, the sky test never fired, and the frame generator's depth logic was
    * inverted with all of them. It is the single cause behind every 26.2 report:
    * a shake that did not depend on the frame rate, distance that looked like a
    * plain low-resolution image, a denoiser that changed nothing at 100 %, and
    * frame generation that paced evenly without ever looking smoother.
    *
    * <p>It is a VERSION FACT, not a device one -- the swap in
    * {@code Projection#getMatrix} is unconditional, with no branch on the
    * backend -- so it lives here as a constant rather than being queried.
    *
    * <p>The shaders take it as a flag and canonicalise at the read:
    * {@code d = reversed ? 1.0 - raw : raw}, which is EXACT rather than
    * approximate. For the same planes, the reversed mapping is algebraically
    * {@code 1 - d}: both are affine in 1/z, and swapping n and f in the
    * perspective formula gives {@code n/(n-f) - nf/((n-f)z)}, which is the
    * complement of {@code f/(f-n) - nf/((f-n)z)} term by term.
    *
    * <p>WHAT MUST STILL USE THE RAW VALUE: anything that feeds depth back
    * through the projection, i.e. the {@code ndcZ} of an unprojection. That
    * matrix is the real, reversed one, so it expects the real, reversed depth --
    * and this is why world positions and motion vectors were the one part of the
    * chain that stayed correct on 26.2.
    */
   public static boolean isReversedDepth() {
      return true;
   }

   /**
    * Does this Minecraft's clip space run z from 0 to 1 rather than from -1 to
    * 1? MEASURED IN THE BYTECODE 2026-09-20, and it is the SECOND half of the
    * 26.2 depth story -- the half {@link #isReversedDepth} missed.
    *
    * <p>{@code GlDevice}'s constructor issues
    * {@code glClipControl(GL_LOWER_LEFT, GL_ZERO_TO_ONE)} whenever
    * {@code GL_ARB_clip_control} is present, and {@code GlHeuristics} passes that
    * same capability flag straight into {@code DeviceInfo#isZZeroToOne}, which is
    * what {@code Projection#getMatrix} hands to {@code setPerspective}. The
    * extension is core in GL 4.5 and present on everything this mod runs on, so
    * in practice 26.2 on OpenGL is a [0,1] clip space. On 26.1.2 the same method
    * is a hardcoded {@code return false}; 1.21.11 uses JOML's four-argument
    * {@code perspective}, which is [-1,1]. TRUE on 26.2 alone.
    *
    * <p>WHY IT MATTERS, AND WHY IT SURVIVED THE REVERSED-DEPTH FIX. The two facts
    * are independent. {@link #isReversedDepth} is about the ORDER of the planes,
    * and {@code flipDepth} answers it at every depth READ. This one is about the
    * RANGE, and it is only ever asked where a depth goes back THROUGH a
    * projection matrix: the {@code ndcZ} of an unprojection, and the
    * {@code prevClip.z / prevClip.w} that comes back out of one. There are four
    * such places in the whole mod -- accumulate.fsh, framegen.fsh and
    * framegenreject.fsh -- and every one of them was written {@code d * 2 - 1}.
    *
    * <p>WHAT THAT COST HERE, worked through for a block 20 away with n = 0.05 and
    * f = 1000. Its window depth is {@code n(f-z)/(z(f-n))} = 0.00245, and that
    * number IS the correct ndcZ on this version. {@code 2d-1} gives -0.9951
    * instead, and inverting the real (reversed) projection at -0.9951 puts the
    * point at {@code z = nf/(t(f-n)+n)} = -0.05 -- five centimetres BEHIND the
    * camera. Every world pixel unprojected onto the camera itself, so the
    * camera's own translation became the whole of the parallax and the motion
    * vector degenerated into {@code DeltaCam}. That is the 2026-09-20 report
    * exactly: trails behind everything while walking, block edges flaring where
    * the disocclusion test compared against a depth the pixel was never at, and
    * frame generation gathering trees onto the player's face and sliding them up
    * and down with the camera.
    *
    * <p>The same mistake on 26.1.2 -- natural planes, same {@code 2d-1} -- sends
    * the point to about 10 000 blocks instead, i.e. to infinity, where only the
    * parallax is lost and rotation still tracks exactly. That asymmetry is why
    * 26.2 was the version that looked broken and the other two did not, and it is
    * why this is still worth having as a flag rather than a constant.
    *
    * <p>A DEVICE FACT, not a version one, unlike {@link #isReversedDepth}: the
    * call above sits behind an extension test. So it is QUERIED rather than
    * asserted, and cached on the first read -- it cannot change while the process
    * lives, and the first caller is a render pass, long after the device exists.
    */
   public static boolean isZeroToOneDepth() {
      Boolean cached = zeroToOneDepth;
      if (cached == null) {
         // Never allowed to take the renderer down. A mod that cannot answer this
         // is better off assuming the convention every other version uses than
         // throwing out of a uniform upload.
         try {
            cached = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
         } catch (Throwable var2) {
            ResolutionScaler.LOGGER.warn("[ResolutionScaler] clip-space convention unreadable, assuming -1..1", var2);
            cached = Boolean.FALSE;
         }

         zeroToOneDepth = cached;
      }

      return cached;
   }

   /** Where the mod's settings file lives. Same loader-not-Minecraft note. */
   public static Path configDir() {
      return FabricLoader.getInstance().getConfigDir();
   }

   /**
    * Is the shader-pack mod present? SEPARATE FROM {@link #isModLoaded} because
    * the id is not the same everywhere: it is `iris` on Fabric and `oculus` on
    * Forge, where Oculus is the FML fork of Iris. The reflection behind
    * {@link IrisWrapper} needs no such split -- Oculus 1.8.0 already carries the
    * same net.irisshaders.iris classes with the same signatures, verified with
    * javap; see PORTING.md.
    */
   public static boolean isShaderModLoaded() {
      return isModLoaded("iris");
   }

   /** Colour write mask, packed into an int bitmask. */
   public static void colorMask(boolean red, boolean green, boolean blue, boolean alpha) {
      GlStateManager._colorMask(
         (red ? MASK_RED : 0) | (green ? MASK_GREEN : 0) | (blue ? MASK_BLUE : 0) | (alpha ? MASK_ALPHA : 0)
      );
   }

   /** A line of chat to the player -- the "not the action bar" one. */
   public static void sendChat(LocalPlayer player, Component message) {
      player.sendSystemMessage(message);
   }

   /**
    * WHAT THIS BUILD CAN RENDER ON, said once in chat. NeoGGTU 1.0.0 is the
    * OpenGL build: 26.2 put a backend behind the GPU device, this mod's GPU layer
    * talks to the OpenGL one directly in several places, and the shaders are GLSL
    * 150. So the limit is stated instead of discovered. The reasoning, and what
    * exactly is OpenGL-only, is in {@link RendererNotice}.
    *
    * <p>The other two versions have one renderer and nothing to announce, so they
    * return null.
    */
   public static String rendererNoticeKey() {
      return "message.resolutionscaler.openGlOnly";
   }

   /**
    * Is the F3 debug overlay open? ASKED THROUGH HERE because the frame counter
    * shares the top-right corner with it and stands aside while it is up, and
    * because 1.20.1 answers it with a field on {@code Options} instead of an
    * object of its own.
    */
   public static boolean isDebugOverlayShown(Minecraft mc) {
      return mc.getDebugOverlay().showDebugScreen();
   }

   /**
    * How far this frame is between two client ticks, on the GAME clock.
    *
    * <p>The {@code false} is "not the paused clock": a paused game does not move
    * entities, and the frozen fraction is the right one to interpolate with. The
    * entity-velocity pass needs exactly the instant the renderer draws entities
    * at, or the motion boxes sit where the entities were on the last tick -- up to
    * six frames of motion away at a high frame rate.
    */
   public static float partialTick(Minecraft mc) {
      return mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
   }
   /** Open a screen. Renamed from setScreen in this version. */
   public static void setScreen(Minecraft mc, Screen screen) {
      mc.setScreenAndShow(screen);
   }

   /**
    * Whether the player has hidden the HUD (F1). The flag left {@code Options} and
    * became state on the Hud itself.
    */
   public static boolean isHudHidden(Minecraft mc) {
      return mc.gui.hud.isHidden();
   }

   /**
    * The target the world is drawn into. It moved from {@code Minecraft} to
    * {@code GameRenderer} in this version -- vanilla's own present reads it as
    * {@code gameRenderer.mainRenderTarget()}, which is what made the move visible.
    */
   public static RenderTarget mainTarget(Minecraft mc) {
      return mc.gameRenderer.mainRenderTarget();
   }

   /** Whether a menu or other screen is open over the world. 26.2 moved it onto Gui. */
   public static boolean isScreenOpen(Minecraft mc) {
      return mc.gui.screen() != null;
   }

   /**
    * Put a different target where the world renderer will find it. The accessor
    * mixin is version-specific for the same reason: on this version the field
    * lives on GameRenderer, so the mixin targets that class.
    */
   public static void setMainTarget(Minecraft mc, RenderTarget target) {
      ((MinecraftAccessor)(Object)mc.gameRenderer).resolutionScaler$setMainRenderTarget(target);
   }

   /**
    * Throw away the sky renderer when the target it CAPTURED is no longer the one
    * the world is about to be drawn into. On the other two versions this is a
    * no-op; here it is the difference between working and a crash.
    *
    * <p>=====================================================================
    * THE ONE PLACE IN 26.2 THAT REMEMBERS THE RENDER TARGET
    * =====================================================================
    *
    * <p>Every other consumer of {@code gameRenderer.mainRenderTarget()} in the
    * client reads it live, once per use -- LevelRenderer, GuiRenderer,
    * CloudRenderer, WorldBorderRenderer, the particle renderer, Screenshot,
    * OutputTarget, all of them (checked by disassembling every class in the jar
    * that mentions the method, and every class that holds a RenderTarget field).
    * {@code SkyRenderer} is the single exception: 26.2 gave it a {@code private
    * final RenderTarget} filled in {@code LevelRenderer#addSkyPass} and kept for
    * the object's whole life, and the object is rebuilt only when
    * {@code shouldResetSkyRenderer} is set, which happens on a resource reload and
    * nowhere else.
    *
    * <p>So a mod that swaps the target -- which is this entire mod -- hands the
    * sky renderer a target and can never take it back. Destroying that target
    * (upscaling switched off, render scale changed, window resized) leaves the sky
    * pass holding null texture views and the next frame dies inside
    * {@code CommandEncoder#createRenderPass}; the full account is in
    * {@link LevelRendererAccessor}.
    *
    * <p>WHY DROP IT RATHER THAN REPOINT IT. Setting the captured field would be
    * cheaper -- no GPU buffers rebuilt -- but it is {@code final}, so it would
    * need an accessor on SkyRenderer, and SkyRenderer has no such field on the
    * other two versions, which would force the shared mixin config to grow a
    * version-specific entry. Dropping the object uses vanilla's own lifecycle
    * instead: {@code addSkyPass} sees null and rebuilds against whatever is
    * installed now. It costs eight small GPU buffers, and only on the frames where
    * the target actually changed identity -- a toggle, a resize, a scale change.
    *
    * <p>Closing it first is not optional: vanilla closes the old renderer itself
    * when it replaces one, and it cannot do that for an object it can no longer
    * see.
    */
   public static void syncSkyRenderTarget(Minecraft mc) {
      RenderTarget installed = mc.gameRenderer == null ? null : mc.gameRenderer.mainRenderTarget();
      if (installed == null || (skyRenderTarget != null && skyRenderTarget.get() == installed)) {
         return;
      }

      LevelRenderer levelRenderer = mc.levelRenderer;
      if (levelRenderer == null) {
         return;
      }

      try {
         LevelRendererAccessor accessor = (LevelRendererAccessor)levelRenderer;
         SkyRenderer stale = accessor.resolutionScaler$getSkyRenderer();
         if (stale != null) {
            stale.close();
            accessor.resolutionScaler$setSkyRenderer(null);
         }

         // Recorded even when there was nothing to drop: the next sky pass will
         // build against this target, so from here on it IS the synced one.
         skyRenderTarget = new WeakReference<>(installed);
      } catch (Throwable t) {
         // Never fatal. Leaving the record untouched means the next frame tries
         // again, which is the right behaviour if this failed for a transient
         // reason and harmless if it failed for a permanent one.
         if (!loggedSkyResetFailure) {
            loggedSkyResetFailure = true;
            ResolutionScaler.LOGGER
               .warn("ResolutionScaler: не удалось сбросить кэш неба при подмене render target — небо может рисоваться не в тот буфер", t);
         }
      }
   }

   /**
    * Hand a finished image to the window surface, without publishing it.
    *
    * <p>ACQUIRES FIRST IF NEEDED, and that is the one thing this version demands
    * that the old ones did not: a surface holds at most one image, and after a
    * present it holds none. Vanilla acquires once at the top of the frame, which
    * covers the cycle-end image; every EXTRA image this mod shows in the same
    * frame has to acquire its own. Asking {@code isAcquired()} rather than
    * counting presents keeps that correct even when vanilla's own acquire failed
    * (a minimised window, a surface being reconfigured), in which case
    * {@code acquireNextTexture} throws and the caller falls back to the vanilla
    * order -- exactly what the old path did when a swap failed.
    */
   public static void blitToScreen(RenderTarget frame) {
      GpuSurface surface = Minecraft.getInstance().windowSurface();
      if (!surface.isAcquired()) {
         // THE CHECKED EXCEPTION IS TURNED UNCHECKED ON PURPOSE, and it is not a
         // shortcut. acquireNextTexture throws SurfaceException when the surface
         // cannot hand out an image at all -- a minimised window, a swap chain
         // being reconfigured after a resize -- and the shared signature cannot
         // declare it, because on 1.21.11 and 26.1.2 this method is a plain blit
         // that throws nothing.
         //
         // Every caller already treats a failed present as "fall back to the
         // vanilla order": FramePresenter catches Throwable around both the mid
         // and the cycle-end present, logs once and lets Minecraft publish the
         // frame itself, and FramePresentHook is wrapped by FailSafe. So an
         // unchecked throw lands exactly where a failed glfwSwapBuffers used to,
         // which is the behaviour those handlers were written for.
         try {
            surface.acquireNextTexture();
         } catch (SurfaceException e) {
            throw new IllegalStateException("ResolutionScaler: window surface has no image to draw into", e);
         }
      }

      surface.blitFromTexture(RenderSystem.getDevice().createCommandEncoder(), frame.getColorTextureView());
   }

   /**
    * Whether a MID-FRAME present may go ahead at all -- asked at a render pass
    * boundary, before anything is blitted.
    *
    * <p>=====================================================================
    * "THE SURFACE IS ACQUIRED" IS ALSO "MINECRAFT IS IN THE MIDDLE OF A FRAME"
    * =====================================================================
    *
    * <p>On 26.2 a present is not the swap of a buffer that is always there; it
    * hands back an image the surface lent out, and the lending happens once per
    * frame inside {@code renderFrame}. Between frames -- and during shutdown, and
    * while the window is minimised, and whenever vanilla's own acquire failed --
    * the surface holds nothing, and taking an image THEN is taking one that nobody
    * is going to publish.
    *
    * <p>Two real failures, both of them this one condition:
    *
    * <ol>
    *   <li>{@code IllegalStateException: Cannot close a surface while it is
    *       acquired} at {@code Minecraft#close} -- 2026-09-07, on quitting the
    *       game after frame generation had been running for a minute. A render
    *       pass during shutdown reached {@link
    *       neoggtu.resolutionscaler.render.FramePresenter#onRenderPassFinished}
    *       with an image still owed; the present took an image outside any frame,
    *       and the re-acquire below then held it for good;
    *   <li>a minimised window, where vanilla deliberately skips its acquire. The
    *       mod would have acquired anyway, presented, re-acquired -- and the NEXT
    *       {@code renderFrame} would have returned at its first instruction, for
    *       ever, because nothing would ever present again.
    * </ol>
    *
    * <p>So a mid present runs only while vanilla is holding an image, which is
    * exactly the window in which handing one back means anything. The other two
    * versions have no such state and always say yes.
    */
   public static boolean canPresentMidFrame() {
      Minecraft mc = Minecraft.getInstance();
      return mc != null && mc.windowSurface().isAcquired();
   }

   /**
    * Publish whatever {@link #blitToScreen} last handed over, AND -- when this is
    * a mid-frame present -- take the next image straight away, so the frame ends
    * in the state Minecraft expects to find it in.
    *
    * <p>=====================================================================
    * WHY A MID-FRAME PRESENT HAS TO RE-ACQUIRE ON THIS VERSION
    * =====================================================================
    *
    * <p>{@code Minecraft#renderFrame} is bracketed by two tests of the same flag,
    * and both of them are new here -- the old versions blitted and swapped
    * unconditionally:
    *
    * <pre>
    *     0  if (windowSurface.isAcquired()) return;   // the WHOLE frame is skipped
    *   214  windowSurface.acquireNextTexture()
    *   572  if (windowSurface.isAcquired()) { ... blitFromTexture(...) }
    *   692  if (windowSurface.isAcquired()) { present() }
    * </pre>
    *
    * <p>A surface holds at most one image and a present gives it up. So the mid
    * present -- {@code FramePresenter#onRenderPassFinished}, fired at a render
    * pass boundary halfway through the frame -- consumes the image vanilla
    * acquired at 214, and without this re-acquire the test at 572 fails: the blit
    * this mod redirects never happens, so on every cycle that placed a mid image
    * there would be NO generation, NO real frame shown, and the pacer would never
    * reach a frame boundary. Frame generation would deliver every other cycle at
    * best.
    *
    * <p>And it must NOT re-acquire at the end of the frame, which is why the
    * question is asked of {@link FramePresentHook#isInEndOfFramePresent} rather
    * than answered here: a surface still acquired when {@code renderFrame} returns
    * makes the NEXT call return at offset 0 without drawing anything, for ever.
    * That is a frozen client, not a dropped frame.
    *
    * <p>The other half of keeping that safe is {@link #canPresentMidFrame}, which
    * stops a mid present from happening at all when no frame is in flight -- so a
    * re-acquire here can only ever land between vanilla's acquire and vanilla's
    * blit, where it is consumed a few hundred microseconds later.
    */
   public static void swapBuffers(Minecraft mc) {
      GpuSurface surface = mc.windowSurface();
      surface.present();
      // TAKE ANOTHER IMAGE ONLY WHERE ONE WILL BE CONSUMED: inside renderFrame,
      // and before its own blit. Outside a frame -- a tick point, the shutdown
      // sequence -- nothing is going to publish it, the next renderFrame returns
      // at its first instruction on finding the surface acquired, and
      // Minecraft#close throws "Cannot close a surface while it is acquired".
      // Both halves of that condition were learned from a crash; see
      // FramePresentHook#inRenderFrame.
      if (!FramePresentHook.mayTakeAnotherImage()) {
         return;
      }

      try {
         surface.acquireNextTexture();
      } catch (SurfaceException | RuntimeException e) {
         // The frame simply does not reach the display this once: vanilla's own
         // test at 572 sees an unacquired surface and skips its blit, exactly as
         // it does for a minimised window. Not rethrown, because the caller would
         // trip FailSafe over what can be a single bad frame during a resize.
         if (!loggedReacquireFailure) {
            loggedReacquireFailure = true;
            ResolutionScaler.LOGGER
               .warn("ResolutionScaler: не удалось снова занять кадровый буфер после показа в середине кадра — кадр пропущен", e);
         }
      }
   }

   /**
    * The primary monitor's current mode as {width, height, refresh Hz}, or null
    * when there is none to ask. THROUGH SDL3 on this version: 26.3 replaced GLFW
    * for the window and ships no lwjgl-glfw at all. SDL reports the refresh rate
    * as a float (59.94 and friends), rounded here to the whole hertz the other
    * versions report.
    */
   public static int[] primaryDisplayMode() {
      int display = org.lwjgl.sdl.SDLVideo.SDL_GetPrimaryDisplay();
      if (display == 0) {
         return null;
      }

      org.lwjgl.sdl.SDL_DisplayMode mode = org.lwjgl.sdl.SDLVideo.SDL_GetCurrentDisplayMode(display);
      return mode == null ? null : new int[]{mode.w(), mode.h(), Math.round(mode.refresh_rate())};
   }

   /**
    * A line above the hotbar, where vanilla puts "now playing" -- for the hotkey
    * feedback. 26.2 moved it: Gui grew a Hud that owns the overlay message.
    */
   public static void showActionBar(Minecraft mc, Component message) {
      mc.gui.hud.setOverlayMessage(message, false);
   }

   /** Exclusive fullscreen without focus: a swap there can block for seconds (see FramePresentHook). */
   public static boolean isFullscreenInBackground(Minecraft mc) {
      return mc != null && mc.getWindow() != null && mc.getWindow().isExclusiveFullscreen() && (!mc.isWindowActive() || mc.getWindow().isIconified());
   }
}
