package neoggtu.resolutionscaler.render;

/**
 * What a pass BINDS -- a texture seen through one particular view.
 *
 * <p>Kept a separate type from {@link Tex} even though on Minecraft 1.20.1 the
 * two are the same integer, because on the Fabric versions they are genuinely two
 * objects with two lifetimes, and collapsing them in the shared code would mean
 * the shared code deciding a question that belongs to the version. The 1.20.1
 * copy of {@link GpuCompat} is free to hand back a view that wraps the same GL
 * name; nothing shared can tell.
 *
 * <p>A view is what travels: {@code Denoiser.filter} takes two and returns one,
 * and its caller passes that straight on without knowing whether the pass ran.
 *
 * <p>SOME VIEWS ARE NOT OURS TO CLOSE. The ones that come out of
 * {@link GpuCompat#colorView} and {@link GpuCompat#depthView} belong to the
 * render target they were read off, and the shared code does not close them --
 * it closes only the views it asked {@link GpuCompat#view} to make. That rule
 * predates this interface and is unchanged by it.
 */
public interface TexView extends AutoCloseable {
   @Override
   void close();
}
