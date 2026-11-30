package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScaler;
import com.sun.jna.Function;
import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import java.util.concurrent.locks.LockSupport;

/**
 * The park the precise waits use: a Windows HIGH-RESOLUTION waitable timer where
 * there is one, {@link LockSupport#parkNanos} everywhere else.
 *
 * <p>=====================================================================
 * WHY, 2026-09-30
 * =====================================================================
 *
 * <p>{@link SpinMargin} learns how late a park wakes and spins the rest, and in
 * game the render thread spun 18-270 ms a second. parkNanos on Windows waits in
 * whole milliseconds -- it drops the fraction, so it wakes up to a millisecond
 * EARLY as well as late -- and both ends of that land in the spin. The
 * high-resolution timer (Windows 10 1803+) never wakes early and wakes late by a
 * quantum of 0.5 ms on the test machine. tools/Park.java, the mod's own wait
 * copied (deadlines 2-8 ms ahead, SpinMargin's rule, timer period 1 ms as in
 * game), 1500 waits:
 *
 * <pre>
 *                 spin per wait   late wakes   learned margin
 *   parkNanos       1.35 ms           3           375 us
 *   timer           0.50 ms           1           736 us
 * </pre>
 *
 * <p>Called through JNA, which every Minecraft this mod supports ships (5.12 on
 * 1.20.1, 5.15 on 1.21, 5.17 on 26.x) -- no native code of our own. Anything
 * that goes wrong -- not Windows, a Windows without the flag, JNA not visible
 * to the mod -- falls back to parkNanos for the rest of the session, which is
 * exactly the behaviour before this class.
 *
 * <p>Not thread-safe: one instance per waiting thread, like SpinMargin. A
 * waitable timer is a kernel object, so a thread that ends calls {@link #close}.
 */
final class PreciseSleep {
   private static final int CREATE_WAITABLE_TIMER_HIGH_RESOLUTION = 0x2;
   private static final int TIMER_ALL_ACCESS = 0x1F0003;
   private static final int WAIT_OBJECT_0 = 0;
   private static final int INFINITE = -1;
   /** Once the timer failed anywhere, nobody tries again this session. Off Windows it never exists. */
   private static volatile boolean unavailable = !System.getProperty("os.name", "").startsWith("Windows");
   private static boolean loggedUse;
   private static Function create;
   private static Function set;
   private static Function waitFor;
   private static Function closeHandle;

   private final String owner;
   private Pointer timer;
   private Memory due;

   /** @param owner which wait this is, for the one log line on failure */
   PreciseSleep(String owner) {
      this.owner = owner;
   }

   /** Sleep about {@code nanos}; never early with the timer, as parkNanos otherwise. */
   void sleep(long nanos) {
      if (nanos <= 0L) {
         return;
      }

      if (!unavailable && (this.timer != null || this.open())) {
         try {
            // Negative = relative, in 100 ns units.
            this.due.setLong(0L, -Math.max(1L, nanos / 100L));
            if (set.invokeInt(new Object[]{this.timer, this.due, 0, null, null, 0}) != 0
               && waitFor.invokeInt(new Object[]{this.timer, INFINITE}) == WAIT_OBJECT_0) {
               return;
            }

            this.fail(null);
         } catch (Throwable t) {
            this.fail(t);
         }
      }

      LockSupport.parkNanos(nanos);
   }

   /** Release the timer; the next sleep on this instance opens a new one. */
   void close() {
      if (this.timer != null) {
         try {
            closeHandle.invokeInt(new Object[]{this.timer});
         } catch (Throwable ignored) {
            // The handle dies with the process either way.
         }

         this.timer = null;
      }
   }

   private boolean open() {
      try {
         synchronized (PreciseSleep.class) {
            if (create == null) {
               create = Function.getFunction("kernel32", "CreateWaitableTimerExW");
               set = Function.getFunction("kernel32", "SetWaitableTimer");
               waitFor = Function.getFunction("kernel32", "WaitForSingleObject");
               closeHandle = Function.getFunction("kernel32", "CloseHandle");
            }
         }

         Pointer handle = (Pointer)create.invoke(Pointer.class, new Object[]{null, null, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS});
         if (handle == null) {
            this.fail(null);
            return false;
         }

         this.timer = handle;
         this.due = new Memory(8L);
         synchronized (PreciseSleep.class) {
            if (!loggedUse) {
               loggedUse = true;
               ResolutionScaler.LOGGER.info("ResolutionScaler: точные ожидания кадра спят на таймере высокого разрешения Windows");
            }
         }

         return true;
      } catch (Throwable t) {
         // NoClassDefFoundError included: JNA not visible from the mod's layer.
         this.fail(t);
         return false;
      }
   }

   private void fail(Throwable t) {
      this.close();
      if (!unavailable) {
         unavailable = true;
         ResolutionScaler.LOGGER.info(
            "ResolutionScaler: таймер высокого разрешения недоступен ({}: {}) — ожидания кадра спят как раньше",
            this.owner,
            t == null ? "вызов Windows отказал" : t.toString()
         );
      }
   }
}
