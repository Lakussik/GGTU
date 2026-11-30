package neoggtu.resolutionscaler.render;

import java.nio.ByteBuffer;

/**
 * A uniform buffer mapped for writing, for as long as the try-with-resources
 * block lasts.
 *
 * <p>The type the shared code used to name, {@code GpuBuffer.MappedView}, moved
 * inside {@code GpuBufferSlice} in Minecraft 26.2, and the call that produced it
 * moved too: {@code encoder.mapBuffer(buffer, false, true)} became
 * {@code buffer.map(false, true)}. Both are hidden behind
 * {@link GpuCompat#map}; this interface is what the shared code holds.
 *
 * <p>{@code close()} deliberately declares NO checked exception, unlike
 * {@link AutoCloseable#close()}. Every one of the eight call sites is a
 * try-with-resources around a few putVec4 calls, and inheriting {@code throws
 * Exception} would force each of them to catch something that cannot happen.
 */
public interface MappedBuffer extends AutoCloseable {
   /** The mapped range. Write the std140 layout into it and nothing else. */
   ByteBuffer data();

   @Override
   void close();
}
