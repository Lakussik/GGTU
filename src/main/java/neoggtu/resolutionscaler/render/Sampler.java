package neoggtu.resolutionscaler.render;

/**
 * The sampler state a texture is read through -- filter plus clamp-to-edge.
 *
 * <p>CLAMP-TO-EDGE IS NOT A PARAMETER because nothing here wants anything else:
 * every pass in this mod reads a full-screen image, and a wrap mode that folded
 * the far edge back in would put the top of the frame into the bottom of a blur.
 * The one axis that varies is the filter, so {@link GpuCompat#sampler} takes a
 * {@link Filter} and nothing more.
 *
 * <p>Samplers are CACHED BY THE VERSION LAYER and never closed by shared code:
 * there are two of them for the whole mod and they live as long as the device.
 */
public interface Sampler {
}
