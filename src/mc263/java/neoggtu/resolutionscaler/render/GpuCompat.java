package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.mixin.client.SamplerCacheAccessor;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice.MappedView;
import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.renderpearl.backend.opengl.GlSampler;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.SamplerCache;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.nio.ByteBuffer;
import java.util.Optional;
import java.util.function.Supplier;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.lwjgl.opengl.GL33;

/**
 * THE GPU CALLS AND TYPES WHOSE SHAPE MINECRAFT CHANGED, in one place, one copy
 * per version.
 *
 * <p>=====================================================================
 * WHY THE FACADE, AND WHY IN THE SHARED CODE
 * =====================================================================
 *
 * <p>26.1.2 cost this mod one file. 26.2 re-split blaze3d into backends and broke
 * 200 call sites across fourteen SHARED files -- texture formats, render-pass
 * creation, the draw call, buffer mapping and the render target constructor. Two
 * ways out were on the table (PORTING.md records the decision, 2026-09-06):
 * duplicate the GPU layer per version, or name the operations ourselves and
 * translate per version.
 *
 * <p>Duplicating lost. Those files -- FrameGenerator, TemporalAccumulator,
 * FsrUpscaler -- carry the measurements and the dead ends that make the algorithm
 * reproducible, and a second copy of them is a second copy that silently drifts.
 * The build's own header says exactly this about why there is no preprocessor.
 *
 * <p>=====================================================================
 * STEP 2, 2026-09-10: THE TYPES MOVED BEHIND IT TOO
 * =====================================================================
 *
 * <p>The first version of this class hid the CALLS but left the shared code
 * naming the TYPES they return -- {@code GpuTexture}, {@code GpuTextureView},
 * {@code GpuBuffer}, {@code RenderPass}, {@code CommandEncoder},
 * {@code Std140Builder}. That held while every supported Minecraft had them.
 *
 * <p>MinecraftForge 1.20.1 has not one of them. There is no GPU device, no render
 * pipeline, no render pass object, no uniform-block support in the shader system
 * at all -- a texture there is an integer from {@code glGenTextures} and a pass is
 * "bind a framebuffer and call glDrawArrays". So the shared code now holds this
 * mod's OWN handles ({@link Tex}, {@link TexView}, {@link Sampler}, {@link Ubo},
 * {@link Encoder}, {@link Pass}, {@link Pipeline}, {@link Std140},
 * {@link Fence}), and each version's copy of this file is the only code that
 * knows what is inside one.
 *
 * <p>ALL FOUR COPIES MUST KEEP IDENTICAL SIGNATURES: a mismatch is a compile
 * error on one version only, which is the failure mode this whole arrangement
 * exists to produce.
 *
 * <p>THIS IS THE 26.2 COPY, and the version this whole arrangement was created
 * for. Every difference below was read off the real 26.2 client jar with javap,
 * not guessed; the table is in PORTING.md.
 */
public final class GpuCompat {
   /**
    * What every texture this mod creates is for: read by a shader, and drawn
    * into. Used to be spelled {@code 12} at four call sites in the shared code --
    * a blaze3d bitmask that had leaked out of the GPU layer into files that have
    * no business knowing blaze3d has bitmasks.
    */
   private static final int TEXTURE_USAGE = GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT;

   /**
    * The same, plus "may be copied wholesale". Used to be spelled {@code 15}, and
    * it is a different constant rather than a flag on the other one because it
    * describes a different kind of texture: the frame-generation snapshots, which
    * are filled by {@link #copyTexture} rather than by a pass.
    */
   private static final int COPY_TEXTURE_USAGE = TEXTURE_USAGE | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_COPY_DST;

   /**
    * What every buffer this mod creates is for: a uniform block, rewritten from
    * the CPU each frame. Used to be spelled {@code 130} at eleven call sites, for
    * the same bad reason as above.
    */
   private static final int BUFFER_USAGE = GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_MAP_WRITE;

   /** GL_TEXTURE_LOD_BIAS. Core since GL 1.4, no extension check needed. */
   private static final int TEXTURE_LOD_BIAS = 34049;

   /** GL_TEXTURE_MAX_ANISOTROPY_EXT. Guarded by the caller, not here. */
   private static final int TEXTURE_MAX_ANISOTROPY = 34046;

   private static final int MASK_RED = 1;
   private static final int MASK_GREEN = 2;
   private static final int MASK_BLUE = 4;
   private static final int MASK_ALPHA = 8;

   /**
    * The colour format of every off-screen target this mod allocates. 26.2's
    * TextureTarget takes it explicitly where the older versions hardcoded RGBA8
    * internally, so saying RGBA8 here KEEPS the old behaviour rather than choosing
    * new behaviour.
    */
   private static final GpuFormat TARGET_FORMAT = GpuFormat.RGBA8_UNORM;

   /**
    * The clear colour for the one pass that clears. The argument changed type in
    * this version, from an OptionalInt holding a packed ARGB int to an
    * Optional<Vector4fc> holding the four channels. Allocated once: a render pass
    * is created every frame and this value never changes.
    */
   private static final Optional<Vector4fc> CLEAR_TO_ZERO = Optional.of(new Vector4f(0.0F, 0.0F, 0.0F, 0.0F));

   private GpuCompat() {
   }

   // ------------------------------------------------------------------
   // Device
   // ------------------------------------------------------------------

   /**
    * Is there a GPU device yet? Asked once, by the first-launch hardware
    * detection, which can run before the window exists.
    */
   public static boolean deviceReady() {
      return RenderSystem.tryGetDevice() != null;
   }

   /** Human-readable renderer string, for the hardware log and the GPU tiering. */
   public static String rendererName() {
      return RenderSystem.getDevice().getDeviceInfo().name();
   }

   public static boolean onRenderThread() {
      return RenderSystem.isOnRenderThread();
   }

   // ------------------------------------------------------------------
   // Textures
   // ------------------------------------------------------------------

   /**
    * A texture, always single-layer and single-mip -- every texture this mod
    * creates is one of those, and passing 1/1 at ten call sites was noise.
    */
   public static Tex createTexture(Supplier<String> name, TexFmt format, int width, int height) {
      GpuTexture real = RenderSystem.getDevice().createTexture(name, TEXTURE_USAGE, format(format), width, height, 1, 1);
      return new TexHandle(real);
   }

   /**
    * A texture that {@link #copyTexture} may read or write. Otherwise exactly
    * {@link #createTexture}.
    */
   public static Tex createCopyTexture(Supplier<String> name, TexFmt format, int width, int height) {
      GpuTexture real = RenderSystem.getDevice().createTexture(name, COPY_TEXTURE_USAGE, format(format), width, height, 1, 1);
      return new TexHandle(real);
   }

   /**
    * Copy the whole of one texture into another of the same size. Both must have
    * come from {@link #createCopyTexture}.
    */
   public static void copyTexture(Encoder encoder, Tex source, Tex destination, int width, int height) {
      unwrap(encoder).copyTextureToTexture(unwrap(source), unwrap(destination), 0, 0, 0, 0, 0, width, height);
   }

   /** The whole of a texture, as something a pass can bind. */
   public static TexView view(Tex texture) {
      return new ViewHandle(RenderSystem.getDevice().createTextureView(unwrap(texture)), true);
   }

   /** Our own format names to this version's. */
   private static GpuFormat format(TexFmt format) {
      return switch (format) {
         case RGBA8 -> GpuFormat.RGBA8_UNORM;
         case RED8 -> GpuFormat.R8_UNORM;
         // Native here; GlConst maps it to GL_RGB10_A2 / UNSIGNED_INT_2_10_10_10_REV.
         case RGB10A2 -> GpuFormat.RGB10A2_UNORM;
         // Verified in this version's RenderTarget#resize: D32_FLOAT is what
         // Minecraft gives its own depth attachment here, and a depth copy is
         // only legal between matching formats.
         case DEPTH32 -> GpuFormat.D32_FLOAT;
      };
   }

   // ------------------------------------------------------------------
   // Samplers
   // ------------------------------------------------------------------

   /**
    * A clamp-to-edge sampler with this filter. Cached by Minecraft, so this is a
    * lookup and not an allocation, and nothing ever closes the result.
    */
   public static Sampler sampler(Filter filter) {
      FilterMode mode = filter == Filter.LINEAR ? FilterMode.LINEAR : FilterMode.NEAREST;
      return new SamplerHandle(RenderSystem.getSamplerCache().getClampToEdge(mode));
   }

   // ------------------------------------------------------------------
   // Uniform buffers
   // ------------------------------------------------------------------

   /** A std140 uniform block of exactly {@code sizeBytes}, written every frame. */
   public static Ubo createUbo(Supplier<String> name, int sizeBytes) {
      return new UboHandle(RenderSystem.getDevice().createBuffer(name, BUFFER_USAGE, (long)sizeBytes));
   }

   /** Map a uniform buffer for writing, discarding what it held. */
   public static MappedBuffer map(Encoder encoder, Ubo buffer) {
      MappedView view = unwrap(buffer).map(false, true);
      return new MappedBuffer() {
         @Override
         public ByteBuffer data() {
            return view.data();
         }

         @Override
         public void close() {
            view.close();
         }
      };
   }

   /** Start writing the std140 layout at the beginning of a mapped range. */
   public static Std140 std140(ByteBuffer into) {
      return new Std140Handle(Std140Builder.intoBuffer(into));
   }

   // ------------------------------------------------------------------
   // Passes
   // ------------------------------------------------------------------

   /**
    * The recorder. Fetched fresh at each use rather than held: nothing in this
    * mod assumes an encoder survives a frame, and that is what let 1.20.1, which
    * has no encoders at all, hand back a stateless singleton instead.
    */
   public static Encoder encoder() {
      return new EncoderHandle(RenderSystem.getDevice().createCommandEncoder());
   }

   /**
    * A render pass that LEAVES THE TARGET ALONE -- no clear. Every full-screen
    * pass here writes every pixel it owns, so clearing first would be work with
    * no effect.
    */
   public static Pass pass(Encoder encoder, Supplier<String> label, TexView target) {
      return new PassHandle(unwrap(encoder).createRenderPass(label, unwrap(target), Optional.empty()));
   }

   /**
    * A render pass that clears to zero first. Used by the entity-velocity pass
    * alone, and it needs it: that pass draws a quad per moving entity and leaves
    * the rest of the screen untouched, so "no motion here" has to be written by
    * the clear rather than by a fragment.
    */
   public static Pass passClearedToZero(Encoder encoder, Supplier<String> label, TexView target) {
      return new PassHandle(unwrap(encoder).createRenderPass(label, unwrap(target), CLEAR_TO_ZERO));
   }

   /**
    * Draw {@code vertexCount} vertices with no vertex buffer -- the positions come
    * out of {@code gl_VertexID}. Three for a full-screen triangle, six per entity
    * for the velocity pass.
    */
   public static void draw(Pass pass, int vertexCount) {
      ((PassHandle)pass).real.draw(vertexCount, 1, 0, 0);
   }

   // ------------------------------------------------------------------
   // Render targets
   //
   // RenderTarget and TextureTarget keep their Minecraft names in the shared
   // code, and that is not an oversight: unlike everything above, those two types
   // exist under the same package and the same name on 1.20.1. What differs is
   // the ACCESSORS, so only those are here.
   // ------------------------------------------------------------------

   /** An off-screen colour target, with or without a depth attachment. */
   public static TextureTarget createTarget(String name, int width, int height, boolean useDepth) {
      // 26.3 names the depth FORMAT instead of taking a flag: null means none,
      // and D32_FLOAT is what vanilla's own MainTarget asks for.
      return new TextureTarget(name, width, height, TARGET_FORMAT, useDepth ? GpuFormat.D32_FLOAT : null);
   }

   /**
    * The target's colour attachment as something a pass can bind. NOT OURS TO
    * CLOSE -- it belongs to the target, and the shared code does not close it.
    */
   public static TexView colorView(RenderTarget target) {
      return new ViewHandle(target.getColorTextureView(), false);
   }

   /** The target's depth attachment, same ownership rule as {@link #colorView}. */
   public static TexView depthView(RenderTarget target) {
      return new ViewHandle(target.getDepthTextureView(), false);
   }

   /** The target's colour attachment as a texture. Same ownership rule again. */
   public static Tex colorTexture(RenderTarget target) {
      return new TexHandle(target.getColorTexture());
   }

   /**
    * The GL name of the target's colour texture, for {@link AsyncPresenter}'s own
    * context to read -- texture names are shared between shared contexts. 0 when
    * the backend is not OpenGL, which keeps the images on the render thread.
    */
   public static int glTextureId(RenderTarget target) {
      return target.getColorTexture() instanceof com.mojang.renderpearl.backend.opengl.GlTexture gl ? gl.glId() : 0;
   }

   /**
    * The target's depth attachment as a texture, so {@link #copyDepthTexture} can
    * read it. Same ownership rule as {@link #colorTexture}; null when the target
    * has no depth at all. See the 1.21.11 copy for what was verified about the
    * usage flags Minecraft gives that texture.
    */
   public static Tex depthTexture(RenderTarget target) {
      GpuTexture depth = target.getDepthTexture();
      return depth == null ? null : new TexHandle(depth);
   }

   /**
    * Copy a whole depth attachment into a texture of the same size and format.
    * Separate from {@link #copyTexture} because the 1.20.1 line cannot answer the
    * two questions with one call -- see that copy.
    */
   public static void copyDepthTexture(Encoder encoder, Tex source, Tex destination, int width, int height) {
      unwrap(encoder).copyTextureToTexture(unwrap(source), unwrap(destination), 0, 0, 0, 0, 0, width, height);
   }

   // ------------------------------------------------------------------
   // Vanilla's own sampling state
   //
   // Not this mod's textures -- the GAME's. A reduced render resolution makes
   // every block texture too blurry unless the mip selection is biased to match,
   // which is the same thing FSR and DLSS ask their hosts for. See MipBias for
   // the policy; this is only the reaching-in.
   // ------------------------------------------------------------------

   /**
    * Something that changes identity when the game rebuilds its set of samplers.
    * {@link MipBias} holds the last one it applied to and re-applies when it
    * differs, because a rebuilt sampler has vanilla's defaults again.
    *
    * @return null when there are no samplers yet
    */
   public static Object samplerSetToken() {
      return RenderSystem.getSamplerCache();
   }

   /**
    * Put {@code bias} into every sampler the game draws through, and
    * {@code anisotropy} too when the hardware has it.
    *
    * @return how many samplers were touched. ZERO IS A REAL ANSWER and not a
    *         failure: it means the samplers do not exist yet, or the backend is
    *         not OpenGL. The caller logs it once and carries on.
    */
   public static int applyLodBias(float bias, float anisotropy, boolean withAnisotropy) {
      SamplerCache cache = RenderSystem.getSamplerCache();
      if (cache == null) {
         return 0;
      }

      GpuSampler[] samplers = ((SamplerCacheAccessor)cache).resolutionScaler$getSamplers();
      if (samplers == null) {
         return 0;
      }

      int applied = 0;

      for (GpuSampler sampler : samplers) {
         if (sampler instanceof GlSampler glSampler) {
            GL33.glSamplerParameterf(glSampler.getId(), TEXTURE_LOD_BIAS, bias);
            if (withAnisotropy) {
               GL33.glSamplerParameterf(glSampler.getId(), TEXTURE_MAX_ANISOTROPY, anisotropy);
            }

            applied++;
         }
      }

      return applied;
   }

   // ------------------------------------------------------------------
   // Pipeline state, written back through Minecraft's own caching layer
   //
   // These exist because presenting a frame from the middle of another one
   // clobbers viewport, scissor and both write masks, and the frame it
   // interrupted has to find them as it left them. WHY THEY GO THROUGH
   // GlStateManager RATHER THAN RAW GL is in FramePresenter#restoreState and is
   // the part worth reading; all that is version-specific is the spelling, and
   // even the package moved (com.mojang.blaze3d.opengl on the Fabric lines,
   // com.mojang.blaze3d.platform on 1.20.1).
   // ------------------------------------------------------------------

   /** {@code target} is an LWJGL constant and means the same on every version. */
   public static void bindFramebuffer(int target, int framebuffer) {
      GlStateManager._glBindFramebuffer(target, framebuffer);
   }

   public static void viewport(int x, int y, int width, int height) {
      GlStateManager._viewport(x, y, width, height);
   }

   public static void scissorBox(int x, int y, int width, int height) {
      GlStateManager._scissorBox(x, y, width, height);
   }

   public static void scissorTest(boolean enabled) {
      if (enabled) {
         GlStateManager._enableScissorTest();
      } else {
         GlStateManager._disableScissorTest();
      }
   }

   public static void depthMask(boolean enabled) {
      GlStateManager._depthMask(enabled);
   }

   /**
    * Colour write mask. THIS VERSION PACKS THE FOUR CHANNELS INTO AN INT, and the
    * bit order was read out of GlStateManager itself rather than assumed: it tests
    * 1, 2, 4 and 8 in that order and hands the four results straight to
    * GL11.glColorMask(ZZZZ), so bit 0 is red and bit 3 is alpha.
    */
   public static void colorMask(boolean red, boolean green, boolean blue, boolean alpha) {
      GlStateManager._colorMask(
         (red ? MASK_RED : 0) | (green ? MASK_GREEN : 0) | (blue ? MASK_BLUE : 0) | (alpha ? MASK_ALPHA : 0)
      );
   }

   /**
    * NOTHING TO SAVE ON THIS VERSION, and the empty body is the statement.
    *
    * <p>{@link FramePresenter} brackets a mid-frame present with these two so the
    * interrupted frame finds the driver as it left it. Here a present is an
    * acquire, a blit and a present on the window surface, and the viewport,
    * scissor, write masks and framebuffer bindings the shared code already saves
    * are the whole of what it disturbs.
    *
    * <p>MinecraftForge 1.20.1 is the copy with a body: there a blit is a textured
    * quad drawn with vanilla's blit shader, which also switches blending and the
    * depth test off and replaces the ONE GLOBAL projection matrix every later draw
    * reads. The full account is in that copy.
    */
   public static void saveVersionState() {
   }

   /** @see #saveVersionState() */
   public static void restoreVersionState() {
   }

   // ------------------------------------------------------------------
   // Fences
   // ------------------------------------------------------------------

   /**
    * Drop a marker into the GPU queue here. Used by {@link PipelineProbe} alone;
    * see {@link Fence} for what its answer settled.
    */
   public static Fence fence() {
      return new FenceHandle(RenderSystem.getDevice().createCommandEncoder().createFence());
   }

   // ------------------------------------------------------------------
   // The handles
   //
   // Package-private so PipelineCompat, which lives beside this file in every
   // source set, can make and unwrap a Pipeline without a public accessor that
   // the shared code could reach for.
   // ------------------------------------------------------------------

   static GpuTexture unwrap(Tex texture) {
      return ((TexHandle)texture).real;
   }

   static GpuTextureView unwrap(TexView view) {
      return ((ViewHandle)view).real;
   }

   static GpuSampler unwrap(Sampler sampler) {
      return ((SamplerHandle)sampler).real;
   }

   static GpuBuffer unwrap(Ubo buffer) {
      return ((UboHandle)buffer).real;
   }

   static CommandEncoder unwrap(Encoder encoder) {
      return ((EncoderHandle)encoder).real;
   }

   private record TexHandle(GpuTexture real) implements Tex {
      @Override
      public void close() {
         this.real.close();
      }
   }

   /**
    * @param owned false for a view read off a {@link RenderTarget}: closing one of
    *              those would take the target's attachment out from under
    *              Minecraft. The shared code never closes them, and this makes
    *              that guarantee structural rather than a rule to remember.
    */
   private record ViewHandle(GpuTextureView real, boolean owned) implements TexView {
      @Override
      public void close() {
         if (this.owned) {
            this.real.close();
         }
      }
   }

   private record SamplerHandle(GpuSampler real) implements Sampler {
   }

   private record UboHandle(GpuBuffer real) implements Ubo {
      @Override
      public void close() {
         this.real.close();
      }
   }

   private record EncoderHandle(CommandEncoder real) implements Encoder {
   }

   private record Std140Handle(Std140Builder real) implements Std140 {
      @Override
      public Std140 putVec2(float x, float y) {
         this.real.putVec2(x, y);
         return this;
      }

      @Override
      public Std140 putVec4(float x, float y, float z, float w) {
         this.real.putVec4(x, y, z, w);
         return this;
      }

      @Override
      public Std140 putMat4f(Matrix4fc matrix) {
         this.real.putMat4f(matrix);
         return this;
      }
   }

   private record FenceHandle(com.mojang.renderpearl.api.commands.GpuFence real) implements Fence {
      @Override
      public boolean signalled() {
         // Zero timeout: ask, never wait. See Fence.
         return this.real.awaitCompletion(0L);
      }

      @Override
      public boolean await(long timeoutNanos) {
         if (this.real.awaitCompletion(0L)) {
            return true;
         }

         // GpuFence waits with NO flush bit, so a fence still in an unsubmitted
         // command buffer would sit out the whole timeout. Flush, then wait.
         GL33.glFlush();
         return this.real.awaitCompletion(timeoutNanos);
      }

      @Override
      public void close() {
         this.real.close();
      }
   }

   private record PassHandle(RenderPass real) implements Pass {
      @Override
      public void setPipeline(Pipeline pipeline) {
         // 26.3 draws with a COMPILED pipeline. The device compiles on first
         // request and caches per RenderPipeline -- see PipelineCache#get -- so
         // this is a map lookup after the first frame.
         this.real.setPipeline(RenderSystem.getCompiledPipeline(PipelineCompat.unwrap(pipeline)));
      }

      @Override
      public void bindTexture(String name, TexView view, Sampler sampler) {
         // bindTexture became an overload of setUniform in 26.3.
         this.real.setUniform(name, unwrap(view), unwrap(sampler));
      }

      @Override
      public void setUniform(String name, Ubo buffer) {
         this.real.setUniform(name, unwrap(buffer));
      }

      @Override
      public void close() {
         this.real.close();
      }
   }
}
