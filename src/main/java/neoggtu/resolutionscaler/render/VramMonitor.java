package neoggtu.resolutionscaler.render;

import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;

/**
 * Free video memory and evictions, from GL_NVX_gpu_memory_info (NVIDIA only).
 *
 * <p>WHY, 2026-09-30. Rethinking Voxels at x4 froze the game for 4-36 s: the
 * GPU sat for seconds before running anything -- our images ("задержка
 * видеокарты 5819 мс") and the game's own swap (2-3 s) alike -- and only
 * minimizing ended it. tools/Deadlock.java reproduces the shape exactly with
 * video memory oversubscribed: 6.5 s with the second context and 1.7-2.8 s
 * without it, each time right after ~430 evictions. Whether the game is out of
 * video memory is what these numbers answer.
 *
 * <p>Render thread only (a GL context must be current). Every call is a plain
 * glGetInteger, no sync.
 */
public final class VramMonitor {
   private static final int TOTAL_AVAILABLE_KB = 0x9048;
   private static final int CURRENT_AVAILABLE_KB = 0x9049;
   private static final int EVICTION_COUNT = 0x904A;
   private static final int EVICTED_KB = 0x904B;
   private static int state;
   private static int lastEvictions = -1;
   private static int lastEvictedKb;

   private VramMonitor() {
   }

   private static boolean available() {
      if (state == 0) {
         try {
            state = GL.getCapabilities().GL_NVX_gpu_memory_info ? 1 : 2;
         } catch (Throwable t) {
            state = 2;
         }
      }

      return state == 1;
   }

   /**
    * One line for the log: free of total, and evictions since the previous call
    * (the first call reports the session's total so far). Null without the extension.
    */
   public static String describe() {
      if (!available()) {
         return null;
      }

      int total = GL11C.glGetInteger(TOTAL_AVAILABLE_KB);
      int free = GL11C.glGetInteger(CURRENT_AVAILABLE_KB);
      int evictions = GL11C.glGetInteger(EVICTION_COUNT);
      int evictedKb = GL11C.glGetInteger(EVICTED_KB);
      int newEvictions = lastEvictions < 0 ? evictions : evictions - lastEvictions;
      int newEvictedKb = lastEvictions < 0 ? evictedKb : evictedKb - lastEvictedKb;
      lastEvictions = evictions;
      lastEvictedKb = evictedKb;
      return String.format(
         "видеопамять — свободно %d МБ из %d, вытеснено с прошлой строки %d раз (%d МБ)",
         free / 1024,
         total / 1024,
         newEvictions,
         newEvictedKb / 1024
      );
   }
}
