package neoggtu.resolutionscaler.render;

/**
 * ONE FULL-SCREEN PASS, from the moment its target is bound to the moment it is
 * finished.
 *
 * <p>Always used as a try-with-resources, and the shape of every use in this mod
 * is the same four lines:
 *
 * <pre>
 *   try (Pass pass = GpuCompat.pass(encoder, () -&gt; "label", target)) {
 *      pass.setPipeline(ResolutionScalerPipelines.DENOISE);
 *      pass.bindTexture("ColorSampler", colorView, nearest);
 *      pass.setUniform("DenoiseInfo", infoBuffer);
 *      GpuCompat.draw(pass, 3);
 *   }
 * </pre>
 *
 * <p>WHY THE SAMPLERS AND THE BLOCK ARE ADDRESSED BY NAME and not by slot: the
 * name is the one thing the shader source and the Java agree on, and it is
 * checked. A slot number would be a fourth place to keep in step with
 * {@code accumulate.fsh}, and the three that already exist have cost enough.
 * Every version resolves the name its own way -- blaze3d matches it against the
 * pipeline's declaration, 1.20.1 calls {@code glGetUniformLocation} and
 * {@code glGetUniformBlockIndex} once and caches it.
 *
 * <p>{@code close()} declares no checked exception so the try-with-resources
 * blocks above stay four lines.
 */
public interface Pass extends AutoCloseable {
   /** Which shader runs. Must be called before anything is bound. */
   void setPipeline(Pipeline pipeline);

   /**
    * Bind a texture to the sampler the shader declares under {@code name}.
    *
    * @param name the sampler's name in the fragment shader, spelled exactly
    */
   void bindTexture(String name, TexView view, Sampler sampler);

   /**
    * Bind a uniform buffer to the std140 block the shader declares under
    * {@code name}.
    */
   void setUniform(String name, Ubo buffer);

   @Override
   void close();
}
