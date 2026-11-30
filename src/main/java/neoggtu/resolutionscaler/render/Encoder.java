package neoggtu.resolutionscaler.render;

/**
 * The thing that RECORDS work for the GPU: opens passes and maps buffers.
 *
 * <p>On the Fabric versions this wraps {@code CommandEncoder}, which the mod
 * fetches fresh from the device at each use. On Minecraft 1.20.1 there is no such
 * object -- GL calls take effect where they are written -- so the 1.20.1 copy of
 * {@link GpuCompat} hands back a stateless singleton and the shared code cannot
 * tell the difference.
 *
 * <p>THE SHARED CODE ASKS FOR ONE PER USE rather than holding it, which is what
 * made this type portable at all: nothing here assumes an encoder survives a
 * frame, so a version that has no encoders loses nothing.
 */
public interface Encoder {
}
