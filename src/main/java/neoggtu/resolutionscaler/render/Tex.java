package neoggtu.resolutionscaler.render;

/**
 * A texture this mod owns, as an OPAQUE HANDLE.
 *
 * <p>=====================================================================
 * WHY THE SHARED CODE MAY NOT NAME MINECRAFT'S TEXTURE TYPE
 * =====================================================================
 *
 * <p>The 2026-09-06 facade ({@link GpuCompat}) hid the CALLS that differ between
 * Minecraft versions but left the shared code naming the TYPES they return --
 * {@code GpuTexture}, {@code GpuTextureView}, {@code GpuBuffer} and the rest.
 * That was enough while every supported Minecraft still had those types. It stops
 * being enough on 1.20.1, which has none of them: there is no GPU device, no
 * texture object and no view, only a raw {@code glGenTextures} name and a
 * framebuffer to hang it on.
 *
 * <p>So the shared code holds one of these instead, and never asks what is
 * inside. Every version's {@link GpuCompat} makes them, hands them back, and is
 * the only code that knows how to open them again.
 *
 * <p>NOT ONE ACCESSOR, and that is measured rather than minimalism for its own
 * sake: nothing in the shared tree ever asks a texture its size. Every pass
 * already knows the dimensions it created the texture at, and keeps them in its
 * own {@code width}/{@code height} fields for the resize check. So the handle
 * carries nothing but its own lifetime.
 *
 * <p>{@code close()} declares no checked exception for the same reason
 * {@link MappedBuffer#close()} does not: every call site is a release path with
 * nothing sensible to do about a failure.
 */
public interface Tex extends AutoCloseable {
   @Override
   void close();
}
