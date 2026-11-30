package neoggtu.resolutionscaler.render;

/**
 * A uniform buffer -- the std140 block a pass reads its parameters out of.
 *
 * <p>Written through {@link GpuCompat#map} and {@link Std140}, bound to a pass by
 * name through {@link Pass#setUniform}. The shared code never learns the binding
 * point or the GL name; on the Fabric versions the name is matched against the
 * pipeline's declared uniform, and on 1.20.1 {@link GpuCompat} resolves it with
 * {@code glGetUniformBlockIndex} the first time it is asked.
 *
 * <p>CLOSEABLE FOR THE SAKE OF EXACTLY ONE OF THEM. Ten of the eleven buffers in
 * this mod are made once and live as long as the game -- they are a few dozen
 * bytes each and the sizes never change. The eleventh is
 * {@code FrameGenerator.infoBufferB}, the second frame-generation info block,
 * which exists only while x3 is switched on and is released when it is not. That
 * one buffer is why this interface has a lifetime at all.
 */
public interface Ubo extends AutoCloseable {
   @Override
   void close();
}
