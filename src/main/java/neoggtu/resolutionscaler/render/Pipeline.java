package neoggtu.resolutionscaler.render;

/**
 * One declared pass of this mod -- a fragment shader plus the samplers and the
 * uniform block it reads.
 *
 * <p>The shared {@link ResolutionScalerPipelines} lists WHICH passes exist and
 * holds them as these; {@link PipelineCompat}, one copy per Minecraft, knows how
 * a pass is spelled on that version. On the Fabric lines that is a
 * {@code RenderPipeline} built by blaze3d; on 1.20.1 it is a linked GL program
 * with its sampler uniforms and uniform-block index resolved once.
 *
 * <p>Opaque on purpose. Pipelines are created once at startup and never closed:
 * there are twelve, and a shader that goes away while the mod runs is a bug in
 * something else.
 */
public interface Pipeline {
}
