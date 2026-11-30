package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScaler;
import neoggtu.resolutionscaler.ResolutionScalerConfig;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.opengl.GL33C;

/**
 * The mid images of a frame generation cycle, shown from a thread and a GL
 * context of their own -- an independent queue, which is how every frame
 * generator that paces well does it.
 *
 * <p>=====================================================================
 * WHY THE RENDER THREAD CANNOT DO THIS -- MEASURED 2026-09-26
 * =====================================================================
 *
 * <p>One GL context is one command queue, executed in order. An image sent from
 * the render thread reaches the screen when the GPU has finished everything
 * queued in front of it, so it can only land BETWEEN two pieces of the frame's
 * work. {@link PassTimeline} timed where those gaps are, and on the players'
 * own machines the answer was final: the shaderpack's shadow pass is 55-78 % of
 * the whole GPU cycle with no boundary inside (1.21.11, Rethinking Voxels + DH:
 * {@code [#s............s#.###]}; 26.3, Complementary: 0-70 %), and on 26.3
 * Sodium draws inside a renderpearl pass nothing can be inserted into at all.
 * The plan placed the x2 image exactly where it predicted -- 60/40 gave 44-56 %
 * even on screen, up from 0-5 % -- and 78/22 where the shadows took 78 %, which
 * no placement from that queue can beat.
 *
 * <p>FSR 3, DLSS Frame Generation and Lossless Scaling all present their
 * generated frames from a queue of their own, and the GPU interleaves it with
 * the game's. {@code tools/AsyncPresent.java} measured that a second shared GL
 * context gets the same treatment on the driver the players use (RTX 5080,
 * 616.92): its small blit ran 0.47 ms (median) after submission while the first
 * context was saturated with 1 ms draws, and was let in even in the middle of
 * 15 ms ones. {@code tools/AsyncWgl.java} then ran the exact mechanism below --
 * a context made from the current one, current on the game window's DC in
 * another thread, blitting and swapping -- with no GL error on either side.
 *
 * <p>=====================================================================
 * THE PROTOCOL
 * =====================================================================
 *
 * <ol>
 *   <li>The render thread shows the cycle-end image as before, puts a fence
 *       behind its swap and hands this thread the fence and the textures of the
 *       images still owed ({@link #submit}).
 *   <li>This thread waits for the fence on the CPU -- the moment the cycle-end
 *       image is on screen -- and shows image i at {@code i/M} of the cycle
 *       measured end image to end image, submitted early by its own measured
 *       submit-to-screen delay. Nothing about the game's pass structure enters
 *       into it.
 *   <li>Behind its last present it puts a fence of its own. Before the render
 *       thread next writes those textures or the window ({@link #drain}, at the
 *       top of the end-of-frame present) it waits for that fence ON THE GPU, so
 *       the two queues can never reorder the images or overwrite one being read.
 * </ol>
 *
 * <p>Windows only, where WGL makes the context; everywhere else, and on any
 * failure, the images go out from the render thread exactly as before. JSON
 * switch: {@code frameGenAsyncPresent}.
 */
public final class AsyncPresenter {
   /** A cycle longer than this is a hitch, not a cycle, and teaches the prediction nothing. */
   private static final long MAX_CYCLE_NANOS = 250_000_000L;
   /** The render thread waits at most this long for the images of the last cycle before asking for them at once. */
   private static final long DRAIN_WAIT_NANOS = 40_000_000L;
   /**
    * And at most this long more; past it this thread is declared STALLED: the
    * render thread shows the images itself and takes this one back as soon as it
    * finishes the job it was stuck in ({@link #tryRecover}).
    *
    * <p>HISTORY. Was 200 ms until 2026-09-28 and the verdict was "off for the
    * session": Rethinking Voxels at 20 real fps held one swap for 560 ms (a chunk
    * burst) and the rest of the session placed the images from the render
    * thread -- "ровно 0 %, слипшихся 70/с" until restart. Raising it to 2 s kept
    * the verdict, and on 2026-09-30 it struck twice in one day: with the game in
    * EXCLUSIVE fullscreen, losing focus (pauseOnLostFocus, Alt+Tab) iconifies
    * the window and switches the display mode, and every swap on that window --
    * this thread's and the render thread's alike -- blocked for 3.7 and 5.6 s.
    * Nothing in the Windows logs, no driver reset: an ordinary mode switch. Both
    * times the game came back at "ровно 0 %" for good.
    *
    * <p>A stall is not a failure, so it no longer costs the feature, and with
    * that the limit only decides how long the RENDER thread may freeze waiting
    * for it: half a second, not two. Exceptions still switch the thread off.
    */
   private static final long DRAIN_FORCE_NANOS = 500_000_000L;
   /** Idle this long, the context is let go of, so a closing window never has it current. */
   private static final long IDLE_RELEASE_NANOS = 100_000_000L;
   /**
    * The ceiling of this thread's spin margin; the margin itself is learned --
    * see SpinMargin. Owned by the present thread only.
    */
   private static final long SPIN_NANOS = 600_000L;
   private static final SpinMargin SPIN = new SpinMargin(150_000L, SPIN_NANOS);
   /** This thread's park -- see PreciseSleep. Closed when the thread ends. */
   private static final PreciseSleep SLEEP = new PreciseSleep("поток показа");
   private static final double CYCLE_ALPHA = 0.5;
   private static final double LEAD_ALPHA = 0.1;
   /** The early start never exceeds this share of a slot, whatever the delay measured. */
   private static final double MAX_LEAD_SHARE = 0.35;
   private static final int QUERIES = 64;
   /**
    * =====================================================================
    * THE HEAVY-PASS WINDOW, 2026-09-28
    * =====================================================================
    *
    * <p>Some packs hold the GPU in one pass the card will not interrupt for this
    * thread's context -- Rethinking Voxels for 15-20 ms of a 45 ms frame. An image
    * whose moment falls inside that stretch reaches the screen only when it ends,
    * together with the next one ("bunched"). Measured on the same day: the present
    * thread was on time and out of its GL calls in 0.05 ms, and still image 1
    * reached the GPU 20-27 ms after the cycle end at any slot. Showing images from
    * the queue with V-Sync instead was tried and halved the real frame rate.
    *
    * <p>So the window is MEASURED and avoided. Once a cycle this thread drops a
    * bare timestamp query at a rotating phase of the cycle and records how long
    * the GPU took to reach it: {@link #PROBE_BINS} phases over the first
    * {@link #PROBE_SPAN} of the cycle, where the images of every multiplier fall.
    * A phase whose delay was above {@link #PROBE_BLOCKED_MS} in two of its last
    * three probes is inside the window. FramePacer then lets AUTO use only a multiplier whose images all
    * land outside it -- fewer images, evenly spaced, instead of more in bunches.
    */
   static final int PROBE_BINS = 20;
   static final double PROBE_SPAN = 0.8;
   private static final double PROBE_BLOCKED_MS = 2.5;
   private static final int PROBES = 8;
   private static final Object PROBE_LOCK = new Object();
   private static final int[] probeSamples = new int[PROBE_BINS];
   /**
    * The last three over/under-threshold verdicts per phase, as bits. A phase is
    * inside the window only when at least two of them were over: one hitch (a
    * chunk upload, a GC pause) must not cut the multiplier on a pack like Solas,
    * whose worst delay in a whole session was 1.5 ms against the 2.5 ms line.
    */
   private static final int[] probeOver = new int[PROBE_BINS];
   private static final int[] probeQueries = new int[PROBES];
   private static final long[] probeSubmit = new long[PROBES];
   private static final int[] probeBin = new int[PROBES];
   private static long probesIssued;
   private static long probesRead;
   private static int probeTurn;
   /** This thread's lead as a share of the cycle, for the render thread's phase check. */
   private static volatile double leadShare;


   private static final Object LOCK = new Object();
   private static WglShare share;
   private static Thread thread;
   private static volatile boolean failed;
   /** Stuck in a swap past DRAIN_FORCE_NANOS; cleared by tryRecover. Render thread writes, both read. */
   private static volatile boolean stalled;
   /** Drop what is left of the current job -- set with stalled, read by this thread. */
   private static volatile boolean abandon;
   private static long stalledAtNanos;
   private static int stalls;
   /** The second stall in a session switches this thread off for the rest of it. */
   private static final int MAX_STALLS = 2;
   /** Refused swaps in a row on this thread; see MAX_SWAP_FAILURES. */
   private static int swapFailures;
   private static final int MAX_SWAP_FAILURES = 50;
   private static volatile boolean quit;
   private static boolean loggedStart;

   // ---- The job, written by the render thread under LOCK.
   private static long jobSeq;
   private static long jobFence;
   private static int jobCount;
   private static final int[] jobTex = new int[FramePacer.MAX_MULTIPLIER];
   private static int jobWidth;
   private static int jobHeight;
   private static int jobMultiplier;
   /** The pacer's slot, used until this thread has measured a cycle of its own. */
   private static long jobSlotHint;
   /** Filled in presentCycleEnd, consumed by submit: the fence behind the cycle-end swap. */
   private static long endFence;

   // ---- Progress, written by this thread under LOCK.
   private static long doneSeq;
   private static long doneFence;
   private static volatile boolean flushNow;

   // ---- What the meters need, handed across in order.
   /** {slot, cpu nanos, swap blocked nanos}, drained by the render thread. */
   private static final ConcurrentLinkedQueue<long[]> presented = new ConcurrentLinkedQueue<>();
   /** {slot, GPU clock nanos}, merged by PresentClock with its own stamps. */
   private static final ConcurrentLinkedQueue<long[]> shown = new ConcurrentLinkedQueue<>();
   /** Presents submitted whose GPU time has not been reported yet. */
   private static final AtomicInteger unreported = new AtomicInteger();

   // ---- For the log.
   private static volatile double latencyMsEma;
   private static volatile double leadMsEma;
   private static final AtomicInteger forced = new AtomicInteger();
   /** Jobs dropped because their cycle-end never reached the GPU in time -- see run(). */
   private static final AtomicInteger dropped = new AtomicInteger();

   private AsyncPresenter() {
   }

   /** Whether the mid images of this cycle go out from here. */
   public static boolean isActive() {
      return thread != null && !failed && !stalled;
   }

   /**
    * Start the thread if this machine and the settings allow it. Render thread
    * only -- the context is made from the one current there. Cheap after the
    * first call.
    */
   public static void ensureStarted() {
      if (thread != null || failed) {
         return;
      }

      if (!ResolutionScalerConfig.get().isFrameGenAsyncPresent() || !WglShare.isSupportedPlatform()) {
         return;
      }

      try {
         share = WglShare.createFromCurrent();
      } catch (Throwable t) {
         fail("не удалось создать второй контекст OpenGL", t);
         return;
      }

      quit = false;
      thread = new Thread(AsyncPresenter::run, "GGTU present");
      thread.setDaemon(true);
      // The one thread in the process whose lateness is visible as judder.
      thread.setPriority(Thread.MAX_PRIORITY);
      thread.start();
      if (!loggedStart) {
         loggedStart = true;
         ResolutionScaler.LOGGER
            .info(
               "ResolutionScaler: сгенерированные кадры показываются из отдельного потока и контекста OpenGL — видеокарта вставляет их посреди работы кадра, и разнос больше не зависит от проходов шейдерпака (интервал обмена игры {})",
               share.swapInterval
            );
      }
   }

   /**
    * Right after the cycle-end image's swap: the fence this thread waits on. The
    * flush makes it reachable from the other context.
    */
   public static void onCycleEndSwapped() {
      if (!isActive()) {
         return;
      }

      if (endFence != 0L) {
         GL32C.glDeleteSync(endFence);
      }

      endFence = GL32C.glFenceSync(GL32C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
      GL32C.glFlush();
   }

   /**
    * Hand the images still owed this cycle to the present thread. Returns false
    * if it did not take them, in which case the render thread keeps them and
    * places them as it always did.
    *
    * @param textures GL names, in display order
    */
   public static boolean submit(int[] textures, int count, int width, int height, int multiplier, long slotHintNanos) {
      if (!isActive() || endFence == 0L || count <= 0) {
         return false;
      }

      synchronized (LOCK) {
         if (doneSeq != jobSeq) {
            // The previous job is somehow still open; drain() should have made
            // that impossible. Keep the images on the render thread this once.
            return false;
         }

         jobFence = endFence;
         endFence = 0L;
         jobCount = Math.min(count, jobTex.length);
         System.arraycopy(textures, 0, jobTex, 0, jobCount);
         jobWidth = width;
         jobHeight = height;
         jobMultiplier = multiplier;
         jobSlotHint = slotHintNanos;
         flushNow = false;
         jobSeq++;
         LOCK.notifyAll();
      }

      return true;
   }

   /**
    * Top of the end-of-frame present, before anything writes the images' textures
    * or the window: wait until the last job has gone out, then make the render
    * thread's GPU queue wait for it too. Also hands the CPU-side record of those
    * presents to the meter, in order, before this frame adds its own.
    *
    * @return how long the render thread waited here, which is not frame work
    *         and is taken out of it by the pacer
    */
   public static long drain() {
      if (thread == null) {
         return 0L;
      }

      if (stalled) {
         // Nothing to wait for: the render thread shows the images itself until
         // the other one is back. Its late records describe a stall, not pacing.
         presented.clear();
         tryRecover();
         return 0L;
      }

      // Whatever this frame has queued goes to the GPU before this thread waits on
      // the other one: waiting with commands unsent is how the flush after
      // generation was found to cost 4 ms of phantom GPU time, and a wait on
      // another context must never depend on work nobody has submitted.
      GL32C.glFlush();
      long fence = 0L;
      long start = System.nanoTime();
      synchronized (LOCK) {
         boolean asked = false;
         while (doneSeq != jobSeq && !failed) {
            long waited = System.nanoTime() - start;
            if (!asked && waited > DRAIN_WAIT_NANOS) {
               // The images are overdue by any prediction; the next cycle's
               // must not wait behind them.
               asked = true;
               flushNow = true;
               forced.incrementAndGet();
            }

            if (waited > DRAIN_FORCE_NANOS) {
               // Stuck, not broken: see DRAIN_FORCE_NANOS. What is left of its
               // job is dropped -- the render thread is about to overwrite those
               // textures -- and the thread is taken back once it answers.
               stalled = true;
               abandon = true;
               stalledAtNanos = System.nanoTime() - waited;
               stalls++;
               if (stalls >= MAX_STALLS) {
                  // Twice in one session is a condition, not an accident: the
                  // images go out from the render thread for the rest of it.
                  failed = true;
               }
               ResolutionScaler.LOGGER.warn(
                  "ResolutionScaler: поток показа не закончил работу за {} мс — {}; {}; поток показа сейчас: {}",
                  DRAIN_FORCE_NANOS / 1_000_000L,
                  failed
                     ? "застревание " + stalls + "-е за сеанс, картинки до конца сеанса показывает поток рендера"
                     : "картинки временно показывает поток рендера",
                  VramMonitor.describe(),
                  where(thread)
               );
               break;
            }

            try {
               LOCK.wait(1L);
            } catch (InterruptedException e) {
               Thread.currentThread().interrupt();
               break;
            }
         }

         fence = doneFence;
         doneFence = 0L;
      }

      if (fence != 0L) {
         // ON THE GPU, not here: the render thread goes on submitting, and its
         // queue simply does not run past this point before the other one has.
         GL32C.glWaitSync(fence, 0, GL32C.GL_TIMEOUT_IGNORED);
         GL32C.glDeleteSync(fence);
      }

      long[] e;
      while ((e = presented.poll()) != null) {
         PresentPacing.onPresented((int)e[0], e[1]);
         PresentPacing.noteSwapBlock((int)e[0], e[2]);
      }

      return System.nanoTime() - start;
   }

   /**
    * While stalled, once a frame: has the thread finished the job it was stuck
    * in? Then its fence is ordered against like any other and it takes the next
    * cycle's images again. Never waits.
    */
   private static void tryRecover() {
      long fence;
      synchronized (LOCK) {
         if (doneSeq != jobSeq || failed) {
            return;
         }

         fence = doneFence;
         doneFence = 0L;
         abandon = false;
         stalled = false;
      }

      if (fence != 0L) {
         GL32C.glWaitSync(fence, 0, GL32C.GL_TIMEOUT_IGNORED);
         GL32C.glDeleteSync(fence);
      }

      // Its GPU times from the stuck job are still reported as they come in;
      // they are older than anything since, so the merge in PresentClock puts
      // them first and the meters see one bad second, not a broken order.
      ResolutionScaler.LOGGER.info(
         "ResolutionScaler: поток показа снова отвечает (стоял {} мс, застреваний за сеанс {}; {}) — сгенерированные кадры снова показываются из отдельного контекста",
         (System.nanoTime() - stalledAtNanos) / 1_000_000L,
         stalls,
         VramMonitor.describe()
      );
   }

   /** The top of a thread's stack, for the stall line: which call it is sitting in. */
   private static String where(Thread t) {
      if (t == null) {
         return "нет";
      }

      StackTraceElement[] stack = t.getStackTrace();
      StringBuilder out = new StringBuilder(t.getState().toString());
      for (int i = 0; i < Math.min(5, stack.length); i++) {
         out.append(i == 0 ? " в " : " <- ").append(stack[i].getClassName().replaceAll(".*\\.", "")).append('.').append(stack[i].getMethodName());
      }

      return out.toString();
   }

   /** The next GPU-reported instant from this thread, without taking it; null if none yet. */
   /** One bare timestamp at this phase; its delay is read back by {@link #readProbes}. */
   private static void probe(int bin) {
      if (probesIssued - probesRead >= PROBES) {
         return;
      }

      int p = (int)(probesIssued % PROBES);
      probeSubmit[p] = GL32C.glGetInteger64(GL33C.GL_TIMESTAMP);
      probeBin[p] = bin;
      GL33C.glQueryCounter(probeQueries[p], GL33C.GL_TIMESTAMP);
      GL32C.glFlush();
      probesIssued++;
   }

   private static void readProbes() {
      while (probesRead < probesIssued) {
         int p = (int)(probesRead % PROBES);
         if (GL33C.glGetQueryObjecti(probeQueries[p], GL33C.GL_QUERY_RESULT_AVAILABLE) == 0) {
            return;
         }

         long at = GL33C.glGetQueryObjecti64(probeQueries[p], GL33C.GL_QUERY_RESULT);
         double ms = Math.max(0L, at - probeSubmit[p]) / 1.0e6;
         int bin = probeBin[p];
         synchronized (PROBE_LOCK) {
            probeOver[bin] = ((probeOver[bin] << 1) | (ms > PROBE_BLOCKED_MS ? 1 : 0)) & 0b111;
            probeSamples[bin]++;
         }

         probesRead++;
      }
   }

   private static boolean overTwoOfThree(int bin) {
      return Integer.bitCount(probeOver[bin]) >= 2;
   }

   private static boolean binBlocked(int bin) {
      return probeSamples[bin] < 3 || overTwoOfThree(bin);
   }

   /**
    * The largest multiplier, at most {@code max}, whose every image is issued at a
    * phase measured to be clear of the heavy-pass window; {@code max} when none is
    * (nothing to gain by going down) or nothing is measured yet.
    */
   static int windowSafeMultiplier(int max) {
      if (!isActive()) {
         return max;
      }

      double lead = leadShare;
      synchronized (PROBE_LOCK) {
         boolean anyBlocked = false;
         for (int bin = 0; bin < PROBE_BINS; bin++) {
            anyBlocked |= probeSamples[bin] >= 3 && overTwoOfThree(bin);
         }

         if (!anyBlocked) {
            return max;
         }

         for (int m = max; m >= 2; m--) {
            boolean clear = true;
            for (int k = 1; k < m && clear; k++) {
               double phase = Math.max(0.0, (double)k / m - lead);
               int bin = (int)Math.min(PROBE_BINS - 1, phase / PROBE_SPAN * PROBE_BINS);
               clear = !binBlocked(bin);
            }

            if (clear) {
               return m;
            }
         }
      }

      return max;
   }

   /** The measured profile for the log: '#' inside the window, '.' clear, '?' not measured yet. */
   static String windowProfile() {
      StringBuilder out = new StringBuilder(PROBE_BINS);
      synchronized (PROBE_LOCK) {
         for (int bin = 0; bin < PROBE_BINS; bin++) {
            out.append(probeSamples[bin] < 3 ? '?' : overTwoOfThree(bin) ? '#' : '.');
         }
      }

      return out.toString();
   }

   static long[] peekShown() {
      return shown.peek();
   }

   static void pollShown() {
      shown.poll();
   }

   /** Whether a present from here is still waiting for its GPU time to be reported. */
   static boolean hasUnreported() {
      // Not while stalled: PresentClock would hold every stamp of the render
      // thread back waiting for GPU times a stuck thread cannot report.
      return thread != null && !failed && !stalled && unreported.get() > 0;
   }

   /** For the log: delay submit-to-screen, early start, and images forced out per call. */
   public static String describe(double seconds) {
      if (!isActive()) {
         return null;
      }

      return String.format(
         "показ из отдельного контекста — задержка видеокарты %.2f мс, упреждение %.2f мс, досрочно %d/с, сброшено %d/с | окно тяжёлого прохода по фазам цикла 0–80 %% [%s]",
         latencyMsEma,
         leadMsEma,
         Math.round(forced.getAndSet(0) / seconds),
         Math.round(dropped.getAndSet(0) / seconds),
         windowProfile()
      );
   }

   private static void fail(String what, Throwable t) {
      failed = true;
      ResolutionScaler.LOGGER.warn("ResolutionScaler: {} — сгенерированные кадры показываются из потока рендера, как раньше", what, t);
   }

   // =====================================================================
   // THE PRESENT THREAD
   // =====================================================================

   private static void run() {
      boolean current = false;
      int fbo = 0;
      int[] queries = new int[QUERIES];
      int[] querySlot = new int[QUERIES];
      long[] submitGpu = new long[QUERIES];
      long issued = 0L;
      long read = 0L;
      long lastEnd = 0L;
      double cycleEma = 0.0;
      int rejected = 0;
      long idleSince = System.nanoTime();

      try {
         while (!quit && !failed) {
            long seq;
            long fence;
            int count;
            int[] tex = new int[FramePacer.MAX_MULTIPLIER];
            int width;
            int height;
            int m;
            long hint;
            synchronized (LOCK) {
               while (jobSeq == doneSeq && !quit && !failed) {
                  if (current) {
                     // Keep reporting while idle, then let go of the context.
                     read = report(queries, querySlot, submitGpu, issued, read);
                     if (read == issued && System.nanoTime() - idleSince > IDLE_RELEASE_NANOS) {
                        WglShare.release();
                        current = false;
                     }
                  }

                  LOCK.wait(1L);
               }

               if (quit || failed) {
                  break;
               }

               seq = jobSeq;
               fence = jobFence;
               count = jobCount;
               System.arraycopy(jobTex, 0, tex, 0, count);
               width = jobWidth;
               height = jobHeight;
               m = jobMultiplier;
               hint = jobSlotHint;
            }

            if (!current) {
               if (!share.makeCurrent()) {
                  throw new IllegalStateException("wglMakeCurrent отказал");
               }

               current = true;
               if (fbo == 0) {
                  GL.createCapabilities();
                  share.applySwapInterval();
                  fbo = GL30C.glGenFramebuffers();
                  GL33C.glGenQueries(queries);
                  GL33C.glGenQueries(probeQueries);
               }
            }

            // THE CYCLE-END IMAGE REACHING THE SCREEN. The render thread flushed
            // behind the fence, so this cannot wait for commands nobody sent.
            //
            // NEVER A SWAP OF OURS BEFORE THAT ONE HAS RUN -- 2026-09-30. This
            // loop used to give up on the fence when the render thread asked for
            // the images at once (flushNow) or after MAX_CYCLE_NANOS, and swap
            // anyway: two contexts queueing presents on one window while the
            // other context's present had not even executed. Every freeze of that
            // day (Rethinking Voxels, walking up to a lava lake: world 13 -> 42 ms
            // in two seconds) came right after this path fired ("досрочно 10-12/с"),
            // and then this thread sat in SwapBuffers with the GPU at 0 % (nvidia-smi)
            // and the whole window's presentation with it, until the window was
            // minimized. Images whose cycle-end has not reached the GPU are
            // dropped instead: they would have gone out bunched anyway.
            long waitStart = System.nanoTime();
            boolean endRan = true;
            int status;
            while ((status = GL32C.glClientWaitSync(fence, 0, 2_000_000L)) == GL32C.GL_TIMEOUT_EXPIRED) {
               read = report(queries, querySlot, submitGpu, issued, read);
               if (flushNow || abandon || System.nanoTime() - waitStart > MAX_CYCLE_NANOS) {
                  endRan = false;
                  break;
               }
            }

            if (status == GL32C.GL_WAIT_FAILED) {
               endRan = false;
            }

            GL32C.glDeleteSync(fence);
            if (!endRan) {
               dropped.incrementAndGet();
               count = 0;
            }
            long end = System.nanoTime();
            if (endRan && lastEnd != 0L) {
               long cycle = end - lastEnd;
               // A cycle far longer than the prediction is a frame with no
               // synthetic image in between, or a hitch; three in a row is a
               // new frame rate.
               if (cycle < MAX_CYCLE_NANOS && (cycleEma == 0.0 || cycle < cycleEma * 1.8 || ++rejected >= 3)) {
                  cycleEma = cycleEma == 0.0 ? cycle : cycleEma + CYCLE_ALPHA * (cycle - cycleEma);
                  rejected = 0;
               }
            }

            // A dropped job never saw its cycle end, so its instant says nothing about the cycle.
            lastEnd = endRan ? end : 0L;
            double slot = cycleEma > 0.0 ? cycleEma / m : hint;
            double lead = Math.min(leadMsEma * 1.0e6, slot * MAX_LEAD_SHARE);
            double cycleLen = slot * m;
            leadShare = cycleLen > 0.0 ? lead / cycleLen : 0.0;
            boolean probing = endRan && ResolutionScalerConfig.get().isFrameGenAvoidHeavyPass();
            // Rotating phase: 7 is coprime with the bin count, so every bin is
            // visited once per PROBE_BINS cycles and neighbours are far apart in time.
            int probeBinNow = probeTurn;
            probeTurn = (probeTurn + 7) % PROBE_BINS;
            long probeAt = end + (long)((probeBinNow + 0.5) / PROBE_BINS * PROBE_SPAN * cycleLen);
            for (int i = 0; i < count; i++) {
               if (abandon) {
                  // The render thread gave up on this job while a swap held us
                  // and has since written over these textures.
                  probing = false;
                  break;
               }

               long target = end + (long)((i + 1) * slot - lead);
               if (probing && probeAt < target) {
                  read = waitUntil(probeAt, queries, querySlot, submitGpu, issued, read);
                  if (!flushNow) {
                     probe(probeBinNow);
                  }
                  probing = false;
               }

               read = waitUntil(target, queries, querySlot, submitGpu, issued, read);
               int q = (int)(issued % QUERIES);
               submitGpu[q] = GL32C.glGetInteger64(GL33C.GL_TIMESTAMP);
               querySlot[q] = i + 1;
               GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, fbo);
               GL30C.glFramebufferTexture2D(GL30C.GL_READ_FRAMEBUFFER, GL30C.GL_COLOR_ATTACHMENT0, GL30C.GL_TEXTURE_2D, tex[i], 0);
               GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, 0);
               GL30C.glBlitFramebuffer(0, 0, width, height, 0, 0, width, height, GL30C.GL_COLOR_BUFFER_BIT, GL30C.GL_NEAREST);
               GL33C.glQueryCounter(queries[q], GL33C.GL_TIMESTAMP);
               long before = System.nanoTime();
               if (!share.swapBuffers()) {
                  // A window mid mode switch or iconified can refuse a swap for a
                  // while; only a refusal that never ends is a broken context.
                  if (++swapFailures >= MAX_SWAP_FAILURES) {
                     throw new IllegalStateException("SwapBuffers отказал " + swapFailures + " раз подряд");
                  }

                  break;
               }

               swapFailures = 0;
               long after = System.nanoTime();
               issued++;
               unreported.incrementAndGet();
               presented.add(new long[]{i + 1, before, after - before});
            }

            if (probing) {
               // After the last image: still inside the span every multiplier uses,
               // so the render thread is not kept waiting for it.
               read = waitUntil(probeAt, queries, querySlot, submitGpu, issued, read);
               if (!flushNow) {
                  probe(probeBinNow);
               }
            }

            long done = WglShare.fence();
            GL32C.glFlush();
            idleSince = System.nanoTime();
            synchronized (LOCK) {
               doneFence = done;
               doneSeq = seq;
               flushNow = false;
               LOCK.notifyAll();
            }
         }
      } catch (Throwable t) {
         fail("поток показа остановлен ошибкой", t);
         synchronized (LOCK) {
            LOCK.notifyAll();
         }
      } finally {
         SLEEP.close();
         if (current) {
            WglShare.release();
         }
      }
   }

   /** Park, then spin, until the instant -- reporting GPU times and honouring a flush meanwhile. */
   private static long waitUntil(long target, int[] queries, int[] querySlot, long[] submitGpu, long issued, long read) {
      while (!flushNow) {
         long left = target - System.nanoTime();
         if (left <= 0L) {
            break;
         }

         read = report(queries, querySlot, submitGpu, issued, read);
         long margin = SPIN.margin();
         if (left > margin) {
            long before = System.nanoTime();
            long request = Math.min(left - margin, 1_000_000L);
            SLEEP.sleep(request);
            SPIN.recordPark(before + request, System.nanoTime(), target);
         } else {
            Thread.onSpinWait();
         }
      }

      return read;
   }

   /** Hand every present whose GPU time is in over to the meter, oldest first, and learn the delay. */
   private static long report(int[] queries, int[] querySlot, long[] submitGpu, long issued, long read) {
      readProbes();
      while (read < issued) {
         int q = (int)(read % QUERIES);
         if (GL33C.glGetQueryObjecti(queries[q], GL33C.GL_QUERY_RESULT_AVAILABLE) == 0) {
            break;
         }

         long at = GL33C.glGetQueryObjecti64(queries[q], GL33C.GL_QUERY_RESULT);
         double ms = Math.max(0L, at - submitGpu[q]) / 1.0e6;
         latencyMsEma = latencyMsEma == 0.0 ? ms : latencyMsEma + LEAD_ALPHA * (ms - latencyMsEma);
         leadMsEma = latencyMsEma;
         shown.add(new long[]{querySlot[q], at});
         unreported.decrementAndGet();
         read++;
      }

      return read;
   }
}
