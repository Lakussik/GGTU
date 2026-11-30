package neoggtu.resolutionscaler.render;

/**
 * A marker dropped into the GPU's queue, used to ask ONE question: has the GPU
 * caught up to where the CPU was when this was made?
 *
 * <p>Used by {@link PipelineProbe} alone, and the answer it gives is what settled
 * the 26.2 pacing argument -- "GPU caught up 100%" is this type saying yes on
 * every frame, which is how the mod learned the render thread was asleep in the
 * frame limiter rather than busy. The whole account is in PORTING.md.
 *
 * <p>On the Fabric versions this wraps {@code GpuFence}. On 1.20.1 it is
 * {@code glFenceSync} plus {@code glClientWaitSync} with a zero timeout, which is
 * the same object one layer down.
 */
public interface Fence extends AutoCloseable {
   /**
    * @return true if the GPU has passed this point. Never blocks -- a fence that
    *         has not been reached answers false and is asked again next frame.
    */
   boolean signalled();

   /**
    * Block until the GPU passes this point or {@code timeoutNanos} runs out.
    * Flushes the command stream first when the fence is not reached yet, so the
    * wait cannot outlast a fence still sitting in an unsubmitted buffer.
    * Used by {@link UboRing} alone, and only when the GPU is a whole ring behind.
    *
    * @return true if the fence was reached
    */
   boolean await(long timeoutNanos);

   @Override
   void close();
}
