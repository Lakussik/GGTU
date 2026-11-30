package neoggtu.resolutionscaler.render;

import java.util.function.Supplier;

/**
 * A uniform block that is rewritten every frame, as a RING of buffers with a GPU
 * fence per slot -- the same shape as Minecraft's own MappableRingBuffer.
 *
 * <p>=====================================================================
 * WHY A SINGLE BUFFER SMEARED THE PICTURE ABOVE THE REFRESH RATE, 2026-09-28
 * =====================================================================
 *
 * <p>Since 1.21.6 Minecraft allocates every {@code USAGE_MAP_WRITE} buffer with
 * {@code glBufferStorage} and maps it ONCE, persistently, whenever the driver has
 * GL_ARB_buffer_storage (BufferStorage.Immutable -- every desktop card).
 * {@code CommandEncoder#mapBuffer} then hands back a slice of that pointer and
 * waits for nothing. Writing it is writing memory the GPU reads when it gets to
 * the draw, not when the draw was issued.
 *
 * <p>Every UBO in this mod was ONE such buffer, rewritten each frame. While the
 * CPU and GPU stay in step that is invisible. When the CPU runs ahead -- no
 * frame limiter, frame rate over the refresh, a shaderpack keeping the GPU the
 * bottleneck -- the accumulate pass of frame N executes with the jitter, frame
 * scale and matrices of frame N+1 or N+2 already in the buffer. Every low-res
 * sample is then placed one jitter step away from where it was rendered: texture
 * detail smears and the kernel's weight pattern turns into fine speckle. That is
 * the whole report, down to its odd details -- camera standing still, any jitter
 * order (a shorter step only smears less, which is what the walk "fixed" in
 * August), any frame limiter curing it, vanilla clean (CPU-bound, the GPU is
 * never behind), measured in the game's own source rather than guessed.
 *
 * <p>A ring removes the race by construction: each write goes to the next slot,
 * and a slot is written again only after the fence dropped behind its last use
 * has passed. With Mojang's own uniforms already holding the GPU within about
 * three frames, {@link #DEPTH} slots are never waited on in practice; the fence
 * is there so that stays a fact rather than an assumption.
 */
public final class UboRing implements AutoCloseable {
   /**
    * Slots per ring. Mojang uses three for its per-frame uniforms, which also
    * caps how far the GPU can fall behind; one ring here may be written more
    * than once a frame, so it gets twice that.
    */
   private static final int DEPTH = 6;
   /**
    * Longest single wait for a slot. Past it the write goes ahead anyway: a
    * wrong uniform for one frame is a glitch, a render thread that never comes
    * back is a hung game.
    */
   private static final long WAIT_LIMIT_NANOS = 100_000_000L;

   private static long waits;

   private final Ubo[] slots = new Ubo[DEPTH];
   private final Fence[] fences = new Fence[DEPTH];
   private int current = -1;

   public UboRing(Supplier<String> name, int sizeBytes) {
      for (int i = 0; i < DEPTH; i++) {
         int slot = i;
         this.slots[i] = GpuCompat.createUbo(() -> name.get() + " #" + slot, sizeBytes);
      }
   }

   /**
    * True when the GPU has NOT yet run the last pass that read this ring -- the
    * exact moment a single buffer would have been overwritten under it. Only
    * meaningful where the caller marks its uses with {@link #used()}.
    */
   public boolean lastUsePending() {
      return this.current >= 0 && this.fences[this.current] != null && !this.fences[this.current].signalled();
   }

   /**
    * The slot to write this time. Call once per write, OUTSIDE a render pass,
    * and bind {@link #current()} to the pass that reads it.
    */
   public Ubo next() {
      if (this.current >= 0 && this.fences[this.current] == null) {
         // No used() since the last write: fence here instead. Later than the
         // draw it guards, so it only ever errs toward waiting.
         this.fences[this.current] = GpuCompat.fence();
      }

      this.current = (this.current + 1) % DEPTH;
      Fence fence = this.fences[this.current];
      if (fence != null) {
         if (!fence.signalled()) {
            waits++;
            fence.await(WAIT_LIMIT_NANOS);
         }

         fence.close();
         this.fences[this.current] = null;
      }

      return this.slots[this.current];
   }

   /** The slot written last, for binding. Slot 0 before the first write. */
   public Ubo current() {
      return this.slots[Math.max(this.current, 0)];
   }

   /**
    * Mark that every pass reading {@link #current()} has been submitted. Places
    * the slot's fence right behind them rather than at the next write, which is
    * what makes {@link #lastUsePending()} a measurement of THIS pass. Optional.
    */
   public void used() {
      if (this.current < 0) {
         return;
      }

      if (this.fences[this.current] != null) {
         this.fences[this.current].close();
      }

      this.fences[this.current] = GpuCompat.fence();
   }

   /** Slot waits across all rings since the last call, for the log. */
   public static long takeWaits() {
      long taken = waits;
      waits = 0L;
      return taken;
   }

   @Override
   public void close() {
      for (int i = 0; i < DEPTH; i++) {
         this.slots[i].close();
         if (this.fences[i] != null) {
            this.fences[i].close();
            this.fences[i] = null;
         }
      }

      this.current = -1;
   }
}
