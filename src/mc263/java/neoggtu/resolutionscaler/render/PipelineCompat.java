package neoggtu.resolutionscaler.render;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline.Snippet;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.UniformType;
import java.util.Optional;
import net.minecraft.resources.Identifier;
import org.jetbrains.annotations.Nullable;

/**
 * HOW A PASS IS DECLARED -- the 26.2 copy, and the version that forced this class
 * to own the whole declaration. Reasoning is in the 1.21.11 copy's header.
 *
 * <p>=====================================================================
 * WHAT 26.2 CHANGED ABOUT DECLARING A PASS -- four things
 * =====================================================================
 *
 * <ol>
 *   <li>{@code withSampler(name)} and {@code withUniform(name, type)} are gone
 *       from the pipeline builder. Both now live in a {@code BindGroupLayout},
 *       built with the SAME two method names, and the layout is handed over in one
 *       {@code withBindGroupLayout} call. So the migration is a wrapper, not a
 *       redesign: the sampler names and the uniform block name are unchanged, and
 *       the shaders did not have to be touched at all;</li>
 *   <li>{@code withVertexFormat(DefaultVertexFormat.EMPTY, Mode.TRIANGLES)} split
 *       into {@code withVertexBinding} + {@code withPrimitiveTopology}, and
 *       {@code DefaultVertexFormat.EMPTY} no longer exists;</li>
 *   <li>{@code VertexFormat.Mode} became {@code com.mojang.renderpearl.api.pipeline.PrimitiveTopology};</li>
 *   <li>the depth state kept 26.1.2's {@code DepthStencilState} shape unchanged.</li>
 * </ol>
 *
 * <p>NO VERTEX BINDING IS DECLARED HERE, and that is copied from vanilla rather
 * than assumed: its own full-screen pass {@code pipeline/entity_outline_blit}
 * calls withLocation / withVertexShader("core/screenquad") / withFragmentShader /
 * withBindGroupLayout / withColorTargetState / withPrimitiveTopology and NOTHING
 * else -- no vertex binding at all, because a screen-covering triangle takes its
 * corners from {@code gl_VertexID} and reads no vertex buffer. 34 of vanilla's 87
 * pipelines call withVertexBinding; the other 53 are this case.
 *
 * <p>=====================================================================
 * THE COLOUR TARGET STATE IS NO LONGER OPTIONAL HERE -- 2026-09-07
 * =====================================================================
 *
 * <p>The 26.1.2 copy leaves it at its default and says so, because nothing looked
 * at it. 26.2 does look: {@code RenderPass#setPipeline} compares the pipeline's
 * declared format against the format of the attachment it is about to draw into,
 * and throws {@code "Render pass color attachment 0 format doesn't match pipeline
 * format."} when they differ. {@code ColorTargetState.DEFAULT} is RGBA8, so the
 * four single-channel mask passes -- handmask, uimask, uidilate, framegenreject --
 * crashed the client the moment frame generation asked for one.
 *
 * <p>Only the FORMAT is set. The blend function stays empty and the write mask
 * stays {@code WRITE_ALL}, which is what DEFAULT holds and what these passes want:
 * none of them blends, and each writes every channel its format has.
 */
public final class PipelineCompat {
   /** Namespace of every shader and pipeline id this mod declares. */
   private static final String MOD = "resolutionscaler";
   /** Depth test off, depth writes off -- what every full-screen pass here wants. */
   private static final DepthStencilState NO_DEPTH = new DepthStencilState(CompareOp.ALWAYS_PASS, false);

   private PipelineCompat() {
   }

   /** A full-screen pass: vanilla's screenquad vertex shader, our fragment shader. */
   public static Pipeline fullScreen(String name, TexFmt output, String[] samplers, @Nullable String uniform) {
      return build(name, null, output, samplers, uniform);
   }

   /** A pass with our own vertex shader -- the entity-velocity pass alone. */
   public static Pipeline ownVertexShader(String name, TexFmt output, String[] samplers, @Nullable String uniform) {
      return build(name, name, output, samplers, uniform);
   }

   /**
    * The declared format of the one colour attachment, from our own name for it.
    * Same translation {@link GpuCompat} makes for texture creation, and it has to
    * be the same or the check in setPipeline is exactly what catches it.
    */
   private static ColorTargetState colorTarget(TexFmt output) {
      GpuFormat format = switch (output) {
         case RGBA8 -> GpuFormat.RGBA8_UNORM;
         case RED8 -> GpuFormat.R8_UNORM;
         case RGB10A2 -> GpuFormat.RGB10A2_UNORM;
         // A COLOUR attachment, and DEPTH32 is not one. That format exists for
         // frame generation's depth copy, which is filled by a depth COPY and never
         // by a pass, so no pipeline can name it as its output. Throwing says so
         // at the one instant a mistake would be cheap -- pipeline construction,
         // on the first frame that uses it -- rather than leaving a pipeline
         // whose declared format silently disagrees with its target.
         case DEPTH32 -> throw new IllegalArgumentException("DEPTH32 не может быть выходом прохода");
      };
      return new ColorTargetState(Optional.empty(), format, ColorTargetState.WRITE_ALL);
   }

   private static Pipeline build(
      String name, @Nullable String ownVertexShader, TexFmt output, String[] samplers, @Nullable String uniform
   ) {
      BindGroupLayout.Builder bindings = BindGroupLayout.builder();
      // 26.3: a sampler is one more uniform in the layout, of the combined
      // image-sampler type -- withSampler is gone.
      for (String sampler : samplers) {
         bindings = bindings.withUniform(sampler, UniformType.COMBINED_IMAGE_SAMPLER);
      }

      if (uniform != null) {
         bindings = bindings.withUniform(uniform, UniformType.UNIFORM_BUFFER);
      }

      RenderPipeline built = RenderPipeline.builder(new Snippet[0])
         .withLocation(Identifier.fromNamespaceAndPath(MOD, "pipeline/" + name))
         .withVertexShader(
            ownVertexShader == null
               ? Identifier.withDefaultNamespace("core/screenquad")
               : Identifier.fromNamespaceAndPath(MOD, "core/" + ownVertexShader)
         )
         .withFragmentShader(Identifier.fromNamespaceAndPath(MOD, "core/" + name))
         .withBindGroupLayout(bindings.build())
         .withColorTargetState(colorTarget(output))
         .withDepthStencilState(NO_DEPTH)
         .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
         .build();
      return new PipelineHandle(built);
   }

   /**
    * Package-private, and used by {@link GpuCompat}'s pass alone. The shared code
    * holds a {@link Pipeline} and can no more look inside it than it can look
    * inside a {@link Tex} -- that is the whole point of step 2 of the facade, and
    * a public accessor here would be the hole through which blaze3d types leaked
    * back into files that must compile on a Minecraft that has none.
    */
   static RenderPipeline unwrap(Pipeline pipeline) {
      return ((PipelineHandle)pipeline).real;
   }

   private record PipelineHandle(RenderPipeline real) implements Pipeline {
   }
}
