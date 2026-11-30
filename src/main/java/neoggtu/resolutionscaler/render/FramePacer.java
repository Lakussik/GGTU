package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScaler;
import neoggtu.resolutionscaler.ResolutionScalerConfig;
import neoggtu.resolutionscaler.hardware.DisplayResolutionDetector;

/**
 * Decides WHEN the two frames of one generation cycle reach the display.
 *
 * <p>=====================================================================
 * THE STRUCTURE, AND WHY PARKING ONLY WORKS INSIDE IT
 * =====================================================================
 *
 * <p>One cycle has two presents and one anchor:
 *
 * <pre>
 *   t             synthetic frame, midpoint of real N-1 and real N   (end of the loop)
 *   t + slot      real frame N, held since t                         (middle of the next frame's work)
 *   t + 2*slot    synthetic frame, midpoint of real N and real N+1   (end of the loop)
 * </pre>
 *
 * <p>Until 2026-08-18 BOTH presents sat at the end of the loop, so the frame's
 * entire work W fell between them in one direction and only a wait could
 * separate them in the other. Equal gaps then required parking = W, i.e. a
 * cycle of 2W for two presents, i.e. a presented rate of 1/W -- the NATIVE
 * frame rate. That is the arithmetic that killed the old pacer, and it is still
 * correct FOR THAT SHAPE.
 *
 * <p>What changed is the shape, not the arithmetic. There is now a present in
 * the MIDDLE of the cycle ({@link FramePresenter}), so stretching the cycle
 * stretches BOTH gaps by the same amount, and a wait finally buys something.
 * That is the whole reason parking comes back on 2026-08-20 after being deleted
 * two days earlier: the idea was never wrong, it was applied to a cycle with
 * nothing in its middle.
 *
 * <p>=====================================================================
 * THE ONE FORMULA
 * =====================================================================
 *
 * <p>With R the refresh interval, W the work one real frame costs and M the
 * generation multiplier (2, 3 or 4 images on the display per real frame):
 *
 * <pre>
 *   slot = max(R, W/M)          -- every display gap
 *   cycle = M*slot = max(M*R, W)
 * </pre>
 *
 * <ul>
 *   <li>W &lt;= M*R: the cycle is M*R, so a frame reaches the display every R --
 *       the output is LOCKED to the refresh rate, real frames land at exactly
 *       Hz/M and synthetic ones fill the gaps. "F3 shows exactly half (or a
 *       third of) the Hz" is this mode's signature, not a fault.
 *   <li>W &gt; M*R: nothing is parked, the cycle is W, and the images are spaced
 *       W/M apart.
 * </ul>
 *
 * <p>=====================================================================
 * THE WAIT PRESENTS TOO -- WHY 3x USED TO CLUMP, AND THE FIX -- 2026-08-31
 * =====================================================================
 *
 * <p>M comes from the frame-generation setting (off / x2 / x3 / x4) and nothing
 * here overrides it. It used to: 5.0.0 silently ran 3x as 2x whenever the machine was
 * faster than half the refresh rate, because the third image genuinely could not
 * be placed then. That check is gone, and so is the reason for it.
 *
 * <p>WHY THEY CLUMPED. {@link FramePresenter} could only put an image out at a
 * RENDER PASS boundary, and those exist only while the frame is actually
 * working: a span of W inside a cycle of M*slot. The mid presents sit at slot
 * and (M-1)*slot. If the working span did not reach them -- because the machine
 * finished early and the pacer is parking the rest -- their deadlines passed
 * while nothing was running, and both fired at the first pass boundaries they
 * could, microseconds apart. Three presents in a row is ONE visible image, so
 * the display updated once per real frame: Hz/3 at 3x where 2x was giving Hz/2.
 * Slower than not generating at all, which is exactly what it felt like, twice.
 *
 * <p>THE FIX IS TO NOTICE WHAT THE PARK IS. The pacer is already sitting on the
 * render thread doing nothing at precisely the instants those presents are owed.
 * A present is a blit plus a buffer swap -- it needs no render pass and no frame
 * in progress -- so the wait now WAKES at each mid deadline that falls inside it,
 * presents that image, and goes back to sleep ({@link #parkThroughMids}). The
 * two mechanisms are complements and together they cover the whole range:
 *
 * <ul>
 *   <li>W &gt;= (M-1)*slot -- the mid deadlines fall inside the working span, and
 *       pass boundaries serve them exactly as before.
 *   <li>W &lt; (M-1)*slot -- they fall inside the park, and the park serves them.
 * </ul>
 *
 * <p>So 3x now spaces its images evenly at any frame rate. What it still cannot
 * do is make a display show more images than it has refreshes: above Hz/2 the
 * grid gives 3x and 2x the same one image per refresh, and 3x pays for that with
 * a third fewer real frames and one more slot of latency. That is a real reason
 * to prefer 2x up there, and it is now stated in the setting's description and
 * in the log instead of being enforced behind the player's back -- a mode that
 * changes itself is a mode nobody can file a bug against.
 *
 * <p>x4 (2026-09-18) is the same statement one step further out, and the window
 * where it pays is correspondingly narrower: it needs W &gt; 3R, i.e. real frames
 * below a QUARTER of the refresh rate -- about 41 fps on a 165 Hz display. Above
 * that it is x3 with one more image nobody sees and one more slot of latency, and
 * {@link #isExtraImagePointless} says so on the overlay. Nothing in the pacing
 * itself needed a new mechanism for it: the slot is already W/M, the deadlines
 * are already anchor + k*slot, and the end-of-cycle hold already converges for
 * any M -- see {@link #END_HOLD_SHARE}, whose fixed point C = W/(1 - k/M) makes
 * the hold CHEAPER at a longer M, not dearer.
 *
 * <p>Prices, stated plainly. Real frames are capped at Hz/M, so the F3 counter
 * drops -- but every refresh still gets a fresh image. The held real frame waits
 * (M-1) slots, and that wait IS the input latency this buys smoothness with;
 * {@link #awaitNextCycle} exists to hand most of the rest of it back. In
 * exchange the GPU renders M times less often, and each real frame gets an M*R
 * budget instead of a W one, so an occasional heavy frame stops being a visible
 * hitch.
 *
 * <p>=====================================================================
 * MEASURING W WITHOUT MEASURING OURSELVES -- THE 4.5.1 LESSON
 * =====================================================================
 *
 * <p>4.5.0 oscillated every single frame because one mode was judged on the pure
 * work and the other on the present interval, which includes the parking: each
 * switch immediately produced a number demanding the opposite switch. Hysteresis
 * cannot save a decision whose act of being made changes the measured quantity.
 * So there is exactly ONE measurement here, {@code interval - parked}, which is
 * "what this machine spends on one real frame" in every mode.
 *
 * <p>=====================================================================
 * WHERE THE WAIT SITS, AND WHY MOVING IT CUTS INPUT LATENCY -- 5.0.0
 * =====================================================================
 *
 * <p>The parking is dead time, and until 5.0.0 all of it sat between the frame's
 * work and its present. That put it INSIDE the input-to-photon path: the frame
 * showed input that was sampled at the top of the loop, then waited, then went
 * out. Every parked millisecond was a millisecond of lag, on top of the (M-1)
 * slots the held real frame owes to interpolation.
 *
 * <p>Nothing about the pacing needs it there. What the grid controls is the
 * SPACING of the presents, not their absolute phase, and the same spacing comes
 * out if the frame presents as soon as it is done and the wait follows. The wait
 * then lands between one frame's present and the NEXT frame's input poll -- the
 * loop reads input at the top of {@code runTick}, and this class is called from
 * the bottom of it -- so it stops being latency and becomes what it should have
 * been: idle time before the next sample. That is the same trick Reflex and
 * Anti-Lag play, and it needs no new hook here because the end of the present
 * already IS the last thing in the frame.
 *
 * <p>WHAT IT COSTS, because it is not free. With the wait after the present, the
 * present happens whenever the work happens to finish, so frame-time jitter goes
 * straight onto the display instead of being swallowed by the wait. So the wait
 * is SPLIT: {@link #awaitNextCycle} takes the bulk of it right after the
 * present, and {@link #awaitPresentSlot} keeps a small guard before the next
 * one, sized to absorb ordinary variation in W. Latency saved is the parked time
 * minus that guard; what is left of the guard is what still smooths the jitter.
 *
 * <p>The mechanism is a setting, and OFF restores the pre-5.0.0 ordering exactly
 * -- the whole wait goes back in front of the present. That is deliberate: this
 * trades a measurable amount of lag for a bounded amount of pacing accuracy, and
 * which side of that trade a player wants is not something to decide for them.
 */
public final class FramePacer {
   private static final int MIN_REFRESH_HZ = 30;
   private static final double WORK_EMA_ALPHA = 0.1;
   /** Anything longer is a hitch, a load screen or a debugger, not a frame. */
   private static final long MAX_PLAUSIBLE_PERIOD_NANOS = 200000000L;
   /** Hysteresis on the auto-disable below, as a fraction of one refresh interval. */
   private static final double BYPASS_ENTER = 0.9;
   private static final double BYPASS_LEAVE = 1.1;
   /**
    * Frames the estimate is left alone for after a flip. Bypassing changes the
    * measured quantity (no generation cost in the frame), so a decision made
    * immediately after a flip is made on numbers collected in the other mode --
    * the mistake that made 4.5.0 oscillate every single frame.
    */
   private static final int FLIP_COOLDOWN_FRAMES = 120;
   /**
    * How early the wait stops parking and starts spinning. Windows' timer
    * granularity is milliseconds, and the slot being aimed at is single-digit
    * milliseconds wide, so parking the whole way would overshoot the grid by a
    * large fraction of the thing being paced. Spinning the tail costs one core
    * for that fraction of a millisecond and nothing else.
    *
    * <p>Since 2026-09-27 this is the CEILING and the starting value, not the
    * margin: {@link SpinMargin} learns how late this machine's parks really wake
    * and shrinks it to that (floor 0.2 ms). At x3 there are several waits a
    * cycle, so 1.5 ms each was a real share of a 4-core CPU.
    */
   private static final long SPIN_MARGIN_NANOS = 1500000L;
   private static final SpinMargin SPIN = new SpinMargin(200_000L, SPIN_MARGIN_NANOS);
   /** The render thread's park -- see PreciseSleep; it lives as long as the game. */
   private static final PreciseSleep SLEEP = new PreciseSleep("поток рендера");
   private static final long SPIN_LOG_INTERVAL_NANOS = 10_000_000_000L;
   private static long spinLogNanos;
   /**
    * The grid is followed by advancing the target a cycle at a time, so tiny
    * overshoots do not accumulate. Beyond this much lateness the frame is a
    * genuine hitch and the grid re-anchors to now instead of trying to catch up
    * by presenting a burst of frames back to back.
    */
   private static final long GRID_RESYNC_NANOS = 100000000L;
   /**
    * How much of the wait stays in FRONT of the present when the low-latency
    * split is on, to absorb ordinary frame-to-frame variation in W. Everything
    * beyond it moves behind the present and stops being input lag.
    *
    * <p>2 ms is a little over one standard deviation of frame time on a machine
    * that is not hitching, and it is small next to the slot it is protecting
    * (6.1 ms at 165 Hz). Larger would smooth more and save less; there is no
    * measurement behind the exact value yet, only the two bounds.
    */
   private static final long LATENCY_GUARD_NANOS = 2000000L;
   /**
    * THE CUSHION -- 2026-09-23. The guard above, grown to fit how much this
    * machine's frames actually overshoot their own average.
    *
    * <p>The request was "make the GPU do one real frame more than Hz/M, so small
    * dips do not show". Taken literally that does not work on a fixed refresh
    * grid, and the arithmetic says why: at 165 Hz, x2, one extra real frame a
    * second is 12.12 ms against 11.98 ms of cycle -- 0.15 ms of headroom -- and
    * the price is that ONE REFRESH A SECOND receives two images (the cycle no
    * longer divides the grid), which is precisely a visible hitch once a second.
    * The intent is right and the mechanism for it already exists: the real frame
    * is STARTED a guard ahead of its present, and a frame that runs long by less
    * than the guard still lands on time. So the guard is what grows.
    *
    * <p>It follows a decaying PEAK of the overshoot rather than an average,
    * because what hides a dip is room for the worst recent frame, not the
    * typical one: a decaying peak holds the largest overshoot of the last couple
    * of seconds and lets go of it after that. Floored at the old fixed 2 ms,
    * capped at one refresh interval so the latency it adds stays bounded, and
    * naturally capped again by the idle time the cycle has -- see
    * {@link #awaitNextCycle}, which simply stops waiting if there is none.
    *
    * <p>WHAT IT COSTS: every millisecond of cushion is a millisecond the
    * finished frame waits before it is shown, i.e. input latency. On a machine
    * with steady frames the peak stays near the floor and nothing changes.
    */
   private static final long CUSHION_MARGIN_NANOS = 500000L;
   /** Half-life of the cushion's peak, in nanoseconds of wall time. */
   private static final double CUSHION_HALF_LIFE_NANOS = 2.0e9;
   /** Decaying peak of (work - average work), nanoseconds. See {@link #cushionNanos}. */
   private static double overshootPeakNanos;
   private static long overshootPeakAtNanos;
   /**
    * Below this much measured slack per cycle the below-grid pacing does not
    * even try. Two milliseconds is around the noise floor of a swap that did not
    * block at all, and a budget that small could not place an image anywhere
    * useful.
    */
   private static final long MIN_SLACK_NANOS = 2000000L;
   /**
    * How much of the measured slack the below-grid pacing is allowed to spend.
    * The rest is the margin against the slack shrinking between the cycle it was
    * measured on and the cycle it is spent on -- overspending it would push the
    * next frame out and cost a real frame, which is the one outcome this
    * mechanism must never have.
    *
    * <p>=====================================================================
    * 0.7 WAS ONE MID SHORT, AND THE LOG SAYS SO IN ONE NUMBER -- 2026-09-05
    * =====================================================================
    *
    * <p>The first below-grid run did exactly what it was built to do and then
    * stopped a third of the way: even 26-42 % (was 0-7), clumped 10-27/s (was
    * 32-68), measured slack 36-40 ms. But "even" sat on 30 % and would not move,
    * and 30 % is not "a third better" -- at 3x it is ONE OF THE THREE GAPS,
    * which is a structural answer rather than a noisy one.
    *
    * <p>The arithmetic, at the run's own numbers (22 real fps, so W = 45.5 ms,
    * mids owed at W/3 = 15.2 ms and 2W/3 = 30.3 ms):
    *
    * <pre>
    *   budget = 0.70 * 38 ms = 26.6 ms   >  15.2  -> first mid placed
    *                                     &lt;  30.3  -> second mid NEVER placed
    * </pre>
    *
    * The second mid then fell through to {@link FramePresenter#flushPending} at
    * the top of the next cycle, i.e. right on top of the present after it: one
    * even gap out of three, plus a clump, every single cycle. The budget missed
    * by 3.7 ms while 11.4 ms of measured slack went unspent.
    *
    * <p>WHY THE MARGIN CAN BE THIS THIN. The fraction is protection against
    * spending slack that the next cycle turns out not to have, and the same run
    * bounds how much protection that needs: 38 ms of a 45 ms cycle is the driver
    * blocking, so the render thread's ENTIRE remaining work is about 5 ms, and
    * the GPU is a full frame's worth of queue ahead. Parking 34 ms of that in
    * front of the frame instead of inside the swap cannot starve a queue that
    * deep, and cannot push out a frame whose CPU side needs a seventh of what is
    * left. Above the grid none of this runs at all, and on a CPU-bound machine
    * the slack is near zero and the mechanism still does nothing -- both bounds
    * are unchanged.
    *
    * <p>Paired with {@link #SLACK_GUARD_NANOS} so that the thin end stays thin in
    * absolute terms too: a fraction alone would leave 0.5 ms of margin on a 5 ms
    * slack, which is inside the noise of the measurement it is protecting.
    */
   private static final double SLACK_USE = 0.9;
   /**
    * Absolute floor on the margin left unspent, whatever {@link #SLACK_USE} would
    * allow. At the large slacks this mechanism was built for the fraction is the
    * binding limit (4 ms of margin at 38 ms); this one binds only near
    * {@link #MIN_SLACK_NANOS}, where a percentage of a small number is not a
    * margin at all.
    */
   private static final long SLACK_GUARD_NANOS = 2000000L;


   /**
    * How much of a slot {@link #awaitLastGapBelowGrid} may hold the cycle-end
    * present back by.
    *
    * <p>=====================================================================
    * WHY 0.25, AND WHAT IT ACTUALLY COSTS -- SWEPT IN ONE RUN, 2026-09-05
    * =====================================================================
    *
    * <p>This is first of all the LOOP-BREAKER, not a tuning knob: the hold
    * lengthens the cycle, the cycle sizes the slot, and the slot sizes the hold,
    * so the fixed point is {@code C = W/(1 - k/M)}. Uncapped -- a whole slot --
    * that is 1.5W at M=3, a third of the real frames, at a flawless-looking 100 %
    * even.
    *
    * <p>THE SAME VALUE CARRIES TO x4 UNCHANGED, and that is an argument rather
    * than an omission: M sits in the denominator, so the same k costs LESS the
    * longer the cycle is -- 9 % of the real frames at M=3, 6.7 % at M=4. The
    * sweep below therefore bounds x4's price as well, and re-sweeping it would be
    * measuring a cheaper case with the same answer.
    *
    * <p>The value was then swept against a no-hold control in one run of one
    * scene, twelve x3 windows each, the mode advancing per pacing report:
    *
    * <pre>
    *                     0.25      0.08     no hold
    *   real fps          22.7      23.0      23.1
    *   [end] even        76 %      22 %      10 %
    *   [1]   even       100 %     100 %     100 %
    *   [2]   even        83 %      42 %      29 %
    * </pre>
    *
    * <p>TWO THINGS THAT LOOK LIKE MISTAKES AND ARE NOT. First, the hold costs
    * 1.6 %, not the 7 % an earlier run seemed to show -- that comparison was
    * against the "lead" mechanism rather than against nothing, and lead itself
    * cost frames. Against a true control the hold is nearly free, which is what
    * it was built to be: it is spent inside a queue that was going to make the
    * thread wait anyway. Second, a third of the cap is not a third of the
    * benefit but none of it: at 0.08 the evenness is the no-hold number. The
    * hold either reaches the next image's instant or does nothing.
    *
    * <p>Larger was not tried and should not be: the cheapness above holds only
    * while the hold fits inside the queue's own wait, and past that the fixed
    * point starts charging real frames for it.
    */
   private static final double END_HOLD_SHARE = 0.25;

   private static long refreshIntervalNanos;
   private static boolean logged;
   private static boolean loggedGrid;
   private static boolean loggedExtraImageAdvice;
   /** Start of the cycle being measured, taken before this cycle's parking. */
   private static long lastMeasureNanos;
   /** Parking done during the cycle that is now ending. */
   private static long parkedNanos;
   /**
    * Smoothed parking, for the overlay. This is the ONE place in the mod where
    * the render thread is deliberately blocked, so an audit of "what blocks"
    * that could not see it would be reading half the picture -- and the spin
    * tail below burns a core while it happens, which matters most on exactly the
    * weak machines this is meant to help.
    */
   private static double parkedMsEma;
   private static double workEma;
   /**
    * Smoothed idle time per cycle that the render thread has whether it wants it
    * or not: the driver's block inside the swaps PLUS whatever
    * {@link #placeBelowGrid} already took out of that block itself.
    *
    * <p>THE SUM IS THE POINT, AND IT IS THE 4.5.1 LESSON APPLIED. Parking before
    * the swap makes the swap block less, so a budget measured on the block alone
    * would shrink the moment it was spent, then grow again when the mechanism
    * backed off -- a decision whose act of being made changes the measured
    * quantity, which is exactly the oscillation that killed 4.5.0. The sum does
    * not care WHERE the waiting happened, only that the GPU was the thing
    * setting the pace, so it stays put while the mechanism moves the wait around
    * inside it.
    */
   private static double slackEma;
   /**
    * Below-grid parking done during the cycle that is now ending.
    *
    * <p>SEPARATE FROM {@link #parkedNanos} ON PURPOSE, and not for bookkeeping:
    * {@code parkedNanos} is SUBTRACTED from the measured work, because grid
    * parking is time the machine could have spent rendering. Below-grid parking
    * is the opposite -- it is time the DRIVER was going to take anyway, so
    * subtracting it would shrink {@code workEma} by however much this mechanism
    * parked, which would shrink the slot, which would make the mechanism park
    * more. Left in the work, and the estimate stays the cycle period it claims
    * to be.
    */
   private static long slackParkedNanos;
   /** Ideal instant of the synthetic present that ends this cycle. */
   private static long presentTargetNanos;
   private static long slotNanos;
   /**
    * Whether the refresh grid is the thing actually setting the cycle length,
    * i.e. whether one real frame fits inside M refresh intervals. Below that it
    * does not, and then NOTHING is parked -- see {@link #awaitPresentSlot}.
    */
   private static boolean gridBinding;
   /**
    * Images on the display per real frame: 2, 3 or 4. Taken from the setting and
    * possibly reduced by the coverage check, once per cycle in
    * {@link #onFrameBoundary}, then held for the whole cycle -- the generator,
    * the arming and the stats all have to agree about how many synthetic frames
    * this cycle has.
    */
   private static int multiplier = 2;
   private static int loggedMultiplier;
   /** The largest multiplier the setting offers, i.e. the size of everything below. */
   static final int MAX_MULTIPLIER = 4;
   /**
    * Deadlines of this cycle's mid-frame presents, earliest first: one at M=2
    * (the held real frame), two at M=3 (the second synthetic, then the real
    * frame), three at M=4. Index {@link #midFired} is the next one owed.
    *
    * <p>SIZED M-1, and that length is load-bearing rather than generous:
    * {@link #armMidPresents} clamps the count to it, so a short array would
    * silently drop the last image of the cycle -- it would still be generated,
    * still cost its passes, and never be shown.
    */
   private static final long[] midTargetNanos = new long[MAX_MULTIPLIER - 1];
   private static int midCount;
   private static int midFired;
   /**
    * The framerate limiter's sleep: when this cycle's entered it, and how long the
    * phase lasts on average. The average is the budget the placement may spend --
    * see {@link #onLimiterEnter}.
    */
   private static long limiterEnterNanos;
   private static double limiterSpanEma;
   /**
    * Kept back from the limiter's sleep so that parking through the images can
    * never make the frame longer than it was going to be. One millisecond: the
    * measured sleep is twenty, the images sit inside two thirds of it, and the
    * guard only has to cover the smoothing's lag when a scene gets heavier.
    */
   private static final long LIMITER_GUARD_NANOS = 1000000L;
   private static boolean bypassing;
   private static int cooldown;
   /**
    * A generation cycle has been armed since the last reset, i.e. frame
    * generation is actually running. What {@link #wantsThrottle} keys off, so
    * the throttle lets go the moment generation is switched off.
    */
   private static boolean generating;
   /**
    * THE THROTTLED TIMELINE: when, after the cycle-end present, each marked pass
    * boundary of this cycle and of the previous one was reached -- recorded
    * after {@link FrameThrottle}'s wait, so each is the instant the GPU finished
    * the pass before it. What {@link #isMidDueOnTimeline} reads.
    */
   private static final int MAX_BOUNDARIES = 512;
   private static final long[] boundaryAt = new long[MAX_BOUNDARIES];
   private static final long[] prevBoundaryAt = new long[MAX_BOUNDARIES];
   private static int boundaryCount;
   private static int prevBoundaryCount;
   /** Frames measured since the last arming; 1 means the cycle was one frame. */
   private static int framesSinceArm;
   /** Smoothed delay from a cycle-end image's blit to its moment on screen. See {@link #onDisplayed}. */
   private static double endShownDelayNanos;
   private static long cycleAnchorNanos;
   private static long prevCycleNanos;
   /** Below this much progress a speed ratio is noise, not a measurement. */
   private static final double MIN_PROGRESS_NANOS = 1_000_000.0;
   /**
    * How far one frame's speed may be read as differing from the last one's. A
    * single boundary that came in late for a reason of its own -- a GC pause --
    * must not stretch the predicted cycle without limit.
    */
   private static final double SPEED_MIN = 0.6;
   private static final double SPEED_MAX = 1.8;
   /** AUTO: the multiplier it is on, and how many frames in a row asked to move (+ up, - down). */
   private static int autoCurrent = 2;
   private static int autoFrames;
   /**
    * Narrow on purpose (harness, 2026-09-26): with 0.92 a GPU load that x3 fits
    * with 7 % to spare stayed on x4 and gave up 17 real frames a second. The
    * sustained-for-a-second counters are what stops flapping, not the band.
    */
   private static final double AUTO_UP_MARGIN = 1.03;
   private static final double AUTO_DOWN_MARGIN = 0.96;
   private static final double AUTO_UP_SECONDS = 0.5;
   private static final double AUTO_DOWN_SECONDS = 1.0;
   /**
    * ANTI-FLAP -- 2026-09-27. The log of the 26th flipped x2 -> x3 -> x2 every
    * three seconds for as long as the world cost 11-15 ms, i.e. while it sat on
    * the x2 boundary (2 refreshes = 12.1 ms at 165 Hz). The margins above did
    * not stop it because the COST ITSELF DEPENDS ON THE MODE: held to 3
    * refreshes, a frame read 8.7-11.0 ms (below the step-down line, 11.6); back
    * on x2 the same scene read 12.7-15.2 (above the step-up line, 12.5). No band
    * narrow enough to keep the harness result can cover that.
    *
    * So the decision learns from its own bounce: a step DOWN into a mode that
    * had to be undone within FLAP_WINDOW blocks that step for a while, doubling
    * on every repeat. A step down that holds past the window clears it. Steady
    * state on the boundary is then one probe every two minutes at most.
    */
   private static final double AUTO_FLAP_WINDOW_SECONDS = 10.0;
   private static final double AUTO_BACKOFF_FIRST_SECONDS = 30.0;
   private static final double AUTO_BACKOFF_MAX_SECONDS = 120.0;
   /** Per mode: when AUTO last stepped down INTO it, the current back-off, and until when stepping down into it is refused. */
   private static final long[] autoDownIntoAt = new long[MAX_MULTIPLIER + 1];
   private static final double[] autoBackoffSeconds = new double[MAX_MULTIPLIER + 1];
   private static final long[] autoDownBlockedUntil = new long[MAX_MULTIPLIER + 1];
   /** See {@link #noteGpuBusy}: frame starts, the last cycle-end image, and the GPU's busy time per cycle. */
   private static final int CYCLE_STARTS = 16;
   private static final long[] cycleStartAt = new long[CYCLE_STARTS];
   private static int cycleStarts;
   private static long lastEndShownNanos;
   private static long lastEndIssuedNanos;
   private static double gpuBusyEma;
   private static long generatedAtNanos;
   private static long generatingAtNanos;
   /** What one synthetic image costs the GPU to build; AUTO subtracts it when judging one mode lower. */
   private static double genPerImageEma;

   private FramePacer() {
   }

   public static void reset() {
      generating = false;
      gpuBusyEma = 0.0;
      genPerImageEma = 0.0;
      generatingAtNanos = 0L;
      lastEndShownNanos = 0L;
      lastEndIssuedNanos = 0L;
      FrameThrottle.release();
      PassTimeline.reset();
      boundaryCount = 0;
      prevBoundaryCount = 0;
      framesSinceArm = 0;
      cycleAnchorNanos = 0L;
      prevCycleNanos = 0L;
      endShownDelayNanos = 0.0;
      lastMeasureNanos = 0L;
      parkedNanos = 0L;
      parkedMsEma = 0.0;
      workEma = 0.0;
      slackEma = 0.0;
      slackParkedNanos = 0L;
      presentTargetNanos = 0L;
      slotNanos = 0L;
      gridBinding = false;
      midCount = 0;
      midFired = 0;
      limiterEnterNanos = 0L;
      // The limiter's sleep is a property of the settings and the scene, so a
      // reset -- a resize, a settings change, generation switched off and on --
      // has to measure it again rather than spend a budget from before.
      limiterSpanEma = 0.0;
      overshootPeakNanos = 0.0;
      overshootPeakAtNanos = 0L;

      multiplier = 2;
      loggedMultiplier = 0;
      bypassing = false;
      cooldown = 0;
      loggedGrid = false;
      loggedExtraImageAdvice = false;
      PresentPacing.reset();
   }

   /**
    * Called once per render loop, at the start of the end-of-frame present.
    * Measures the cycle that is ending and sizes the slot for the next one.
    */
   public static void onFrameBoundary() {
      // First, before anything is measured: the GPU's report of when the last
      // few images really reached the screen, for the meter and for the
      // timeline. Cheap when nothing is ready -- one query poll.
      PresentClock.collect();
      long now = System.nanoTime();
      if (lastMeasureNanos != 0L) {
         long work = now - lastMeasureNanos - parkedNanos;
         if (work > 0L && work < MAX_PLAUSIBLE_PERIOD_NANOS) {
            // Overshoot against the average as it stood BEFORE this frame, so a
            // long frame is measured against what was expected of it.
            if (workEma > 0.0) {
               noteOvershoot(work - workEma, now);
            }

            workEma = workEma == 0.0 ? work : workEma + WORK_EMA_ALPHA * (work - workEma);
         }
      }

      // The slack of the cycle that is ending, taken as one number so that
      // moving the wait between the driver and this class cannot move it -- see
      // the field's own note. Read unconditionally, including in grid mode,
      // because leaving the presenter's counter unread would let it accumulate
      // across cycles and report a slack that never existed.
      double slackSample = FramePresenter.takeSwapBlockedNanos() + slackParkedNanos;
      slackEma = slackEma == 0.0 ? slackSample : slackEma + WORK_EMA_ALPHA * (slackSample - slackEma);
      // The overlay's "parked" line counts BOTH kinds: from the player's side it
      // is all the same thing, time the render thread spent not rendering.
      double parkedMs = (parkedNanos + slackParkedNanos) / 1.0e6;
      parkedMsEma = parkedMsEma + WORK_EMA_ALPHA * (parkedMs - parkedMsEma);
      lastMeasureNanos = now;
      parkedNanos = 0L;
      slackParkedNanos = 0L;
      framesSinceArm++;
      PassTimeline.onFrame();
      FrameThrottle.onCycle();
      updateRefreshInterval();
      // ORDER MATTERS: the multiplier sizes the slot, so it is resolved first and
      // then left alone for the whole cycle. Everything downstream -- how many
      // synthetic frames the generator builds, how many mid presents are armed,
      // what the counter records -- reads this one number.
      multiplier = effectiveMultiplier();
      slotNanos = computeSlot();
      if (multiplier != loggedMultiplier) {
         loggedMultiplier = multiplier;
         ResolutionScaler.LOGGER.info("ResolutionScaler: генерация кадров работает как x{}", multiplier);
      }

      // Said once, and only said -- never acted on. Above Hz/(M-1) the grid hands
      // M and M-1 the same one image per refresh, so the last image buys nothing
      // there and costs a share of the real frames plus a slot of latency. That is
      // worth telling the player; it is not worth overriding the switch they just
      // moved.
      if (!loggedExtraImageAdvice && isExtraImagePointless()) {
         loggedExtraImageAdvice = true;
         ResolutionScaler.LOGGER
            .info(
               "ResolutionScaler: генерация x{} включена, но машина быстрее 1/{} герцовки ({} мкс на настоящий кадр против {} мкс на обновление экрана). Картинки будут разнесены ровно, однако экран и на x{} получает новую картинку каждое обновление — x{} здесь только убавляет настоящие кадры и добавляет задержку. Смысл x{} появляется ниже 1/{} герцовки",
               new Object[]{
                  multiplier,
                  multiplier,
                  (long)(workEma / 1000.0),
                  refreshIntervalNanos / 1000L,
                  multiplier - 1,
                  multiplier,
                  multiplier,
                  multiplier
               }
            );
      }
   }

   /** Images on the display per real frame this cycle: 2, 3 or 4. */
   public static int multiplier() {
      return multiplier;
   }

   /**
    * Whether the render thread should be held to within one pass of the GPU --
    * see {@link FrameThrottle} for the measurement behind it. Below the grid
    * only: that is where images are placed by the CPU's clock in the middle of
    * a frame the GPU has not reached yet. On the grid the park lets the GPU
    * catch up every cycle, and that cadence was measured and seen to be even.
    */
   static boolean wantsThrottle() {
      return generating && slotNanos > 0L && !gridBinding && ResolutionScalerConfig.get().isFrameGenQueueLimit();
   }

   /**
    * Whether the mid images are placed by the GPU's own clock -- see
    * {@link PassTimeline}. The same regime as the throttle but not tied to it:
    * the plan keys on pass ORDINALS, which do not depend on how far ahead of
    * the GPU the render thread runs, so either switch can be A/B'd alone.
    */
   static boolean wantsTimeline() {
      // Not while the present thread shows the images (release pass, 2026-09-30):
      // the map only ever places images the render thread shows itself, and
      // every reader of it already stands aside for AsyncPresenter -- recording
      // it anyway was up to MAX_STAMPS timestamp queries and their readback a
      // frame for a log line. If that thread drops out, recording starts again
      // on the next cycle and the plan is back within a few.
      return generating && slotNanos > 0L && !gridBinding && ResolutionScalerConfig.get().isFrameGenGpuTimeline() && !AsyncPresenter.isActive();
   }


   /**
    * The gap this cycle is aiming for between consecutive images, in nanoseconds,
    * or 0 before the first measurement. This is the number {@link PresentPacing}
    * judges the real gaps against -- the pacer's own claim, so that the meter
    * tests what the pacer intended rather than an ideal the pacer never promised.
    */
   public static long slotNanos() {
      return slotNanos;
   }

   /**
    * Whether the LAST image of the current mode is buying this machine nothing
    * right now: the grid can only put M images on M different refreshes while one
    * real frame lasts M refresh intervals, so above Hz/(M-1) the mode below this
    * one already gives the screen a new image every refresh and the extra image
    * only costs a share of the real frames and a slot of latency.
    *
    * <p>The threshold is {@code workEma < R * (M - 1)}: at M=3 that is the old
    * "faster than half the refresh rate", at M=4 it becomes "faster than a third"
    * -- i.e. x4 needs a real frame rate below a QUARTER of the refresh rate to be
    * worth anything, which is a much narrower window than x3's and is the honest
    * reason x4 is not a default.
    *
    * <p>Said in the log since 5.0.0 and never seen, because nobody reads a log to
    * find out why a setting did not help. It goes on the overlay as well now --
    * the mod still does not override the switch, it just stops whispering.
    */
   public static boolean isExtraImagePointless() {
      // AUTO steps down by itself; advising the player to do it would be noise.
      return ResolutionScalerConfig.get().getFrameGenMode() != ResolutionScalerConfig.FrameGenMode.AUTO
         && multiplier >= 3
         && gridBinding
         && workEma > 0.0
         && refreshIntervalNanos > 0L
         && workEma < (double)refreshIntervalNanos * (multiplier - 1);
   }

   /**
    * The mode that WOULD be enough here, for the advice line -- not simply one
    * step down. Every image needs a refresh of its own, so a real frame lasting
    * {@code n} refresh intervals can fill {@code n + 1} of them; at x4 on a
    * machine that is only just above the x3 threshold the honest advice is x3,
    * and on a much faster one it is x2.
    */
   public static int enoughMultiplier() {
      if (refreshIntervalNanos <= 0L || workEma <= 0.0) {
         return Math.max(2, multiplier - 1);
      }

      int fits = (int)(workEma / refreshIntervalNanos) + 1;
      return Math.max(2, Math.min(multiplier - 1, fits));
   }

   /** Synthetic frames this cycle owes: one fewer than the multiplier. */
   public static int syntheticCount() {
      return multiplier - 1;
   }

   /** Smoothed milliseconds per frame spent parked and spinning. */
   public static double parkedMillis() {
      return parkedMsEma;
   }

   /**
    * Smoothed milliseconds per cycle the render thread stands idle whether it
    * wants to or not -- the driver's block inside the swaps, plus whatever
    * {@link #placeBelowGrid} has already claimed out of it.
    *
    * <p>This is the number that says whether below-grid pacing can work at all
    * on this machine. Large means the GPU sets the pace and the wait is there to
    * be spent; near zero means the CPU is the bottleneck, there is nothing to
    * spend, and the mechanism correctly does nothing.
    */
   public static double slackMillis() {
      return slackEma / 1.0e6;
   }

   /**
    * The player's choice, and nothing else. It was a measurement until the wait
    * learned to present (see the header): the third image could only be placed
    * where the frame was still working, so 3x had to be refused above Hz/2. Now
    * the park places it, and there is nothing left to decide here.
    */
   private static int effectiveMultiplier() {
      if (ResolutionScalerConfig.get().getFrameGenMode() == ResolutionScalerConfig.FrameGenMode.AUTO) {
         return avoidHeavyPass(autoMultiplier());
      }

      autoFrames = 0;
      // Clamped at both ends rather than trusted: the setting is an enum today,
      // but everything downstream -- the deadline array, the generator's phase
      // resources, the pacing meter's columns -- is sized MAX_MULTIPLIER, and a
      // value past it would be silently truncated in three different places.
      return Math.max(2, Math.min(MAX_MULTIPLIER, ResolutionScalerConfig.get().getFrameGenMultiplier()));
   }

   /**
    * =====================================================================
    * AUTO -- THE SMALLEST MULTIPLIER THAT STILL FILLS EVERY REFRESH (2026-09-26)
    * =====================================================================
    *
    * <p>Every image needs a refresh of its own, so M images per real frame are
    * all useful only while one real frame lasts at least M-1 refresh intervals,
    * and they are ENOUGH once it lasts at most M. So the multiplier the machine
    * needs right now is {@code ceil(work / refresh)}: above the refresh rate
    * x2, below half of it x3, below a third x4. Anything higher only takes real
    * frames away -- on the grid a real frame is held to M refreshes, so x4 on a
    * machine good for 55 real frames a second pins it at 41 (the log of
    * 2026-09-26 shows exactly that: "настоящих 41" at 165 Hz, x4).
    *
    * <p>{@code work} is the frame's own time with every park taken out, i.e.
    * what the machine could do unpaced -- which is why it can be trusted while
    * the grid is holding the frame back.
    *
    * <p>HYSTERESIS, and asymmetric on purpose. Up as soon as the frame has been
    * clearly too slow for half a second: a missing image is judder the player
    * sees at once. Down only after a full second clearly fast enough: an extra
    * image only costs some real frames, and flapping between two modes would
    * cost the pacing its measurements every time.
    */
   /** The multiplier the heavy-pass window allows, once it has held for {@link #WINDOW_HOLD_CYCLES}; MAX = no limit. */
   private static int windowLimit = MAX_MULTIPLIER;
   private static int windowCandidate = MAX_MULTIPLIER;
   private static int windowHeld;
   /** About a second at the frame rates this matters at -- the limit must not flap with every probe. */
   private static final int WINDOW_HOLD_CYCLES = 30;

   /**
    * AUTO's choice, lowered when the images of that many would fall into the
    * shaderpack's long uninterruptible pass -- see AsyncPresenter#PROBE_BINS.
    * Fewer generated frames, evenly spaced, instead of more arriving in bunches.
    */
   private static int avoidHeavyPass(int auto) {
      if (!ResolutionScalerConfig.get().isFrameGenAvoidHeavyPass() || !AsyncPresenter.isActive()) {
         windowLimit = MAX_MULTIPLIER;
         windowCandidate = MAX_MULTIPLIER;
         windowHeld = 0;
         return auto;
      }

      int safe = AsyncPresenter.windowSafeMultiplier(MAX_MULTIPLIER);
      if (safe != windowCandidate) {
         windowCandidate = safe;
         windowHeld = 0;
      } else if (++windowHeld >= WINDOW_HOLD_CYCLES && safe != windowLimit) {
         ResolutionScaler.LOGGER.info(
            "ResolutionScaler: генерация «авто»: окно тяжёлого прохода [{}] — {}",
            AsyncPresenter.windowProfile(),
            safe < MAX_MULTIPLIER ? "не больше x" + safe + ", чтобы картинки не слипались" : "ограничение снято"
         );
         windowLimit = safe;
      }

      return Math.min(auto, windowLimit);
   }

   private static int autoMultiplier() {
      if (refreshIntervalNanos <= 0L || workEma <= 0.0) {
         return Math.max(2, Math.min(MAX_MULTIPLIER, autoCurrent));
      }

      // What one real frame costs: the CPU's side or the GPU's, whichever is
      // longer -- see noteGpuBusy for why work alone reads low on the grid.
      double cost = Math.max(workEma, gpuBusyEma);
      // One mode lower builds one image fewer, so it costs that much less --
      // judged without it, x4 at a GPU load that x3 fits would never step down.
      int need = (int)Math.ceil((cost - genPerImageEma) / refreshIntervalNanos);
      if (need >= autoCurrent) {
         need = (int)Math.ceil(cost / refreshIntervalNanos);
      }
      need = Math.max(2, Math.min(MAX_MULTIPLIER, need));
      long now = System.nanoTime();
      if (need > autoCurrent && cost > refreshIntervalNanos * autoCurrent * AUTO_UP_MARGIN) {
         autoFrames = autoFrames > 0 ? autoFrames + 1 : 1;
      } else if (need < autoCurrent
         && now - autoDownBlockedUntil[autoCurrent - 1] >= 0L
         && cost - genPerImageEma < refreshIntervalNanos * (autoCurrent - 1) * AUTO_DOWN_MARGIN) {
         autoFrames = autoFrames < 0 ? autoFrames - 1 : -1;
      } else {
         autoFrames = 0;
      }

      // Counted in real frames, measured against their own rate -- on the grid
      // that is Hz/M, below it the cost itself -- so "half a second" means half
      // a second at 20 fps and at 80 alike.
      double framesPerSecond = 1.0e9 / Math.max(cost, (double)refreshIntervalNanos * autoCurrent);
      if (autoFrames >= Math.max(3, framesPerSecond * AUTO_UP_SECONDS) || autoFrames <= -Math.max(6, framesPerSecond * AUTO_DOWN_SECONDS)) {
         int from = autoCurrent;
         boolean up = autoFrames > 0;
         autoCurrent = up ? autoCurrent + 1 : autoCurrent - 1;
         autoFrames = 0;
         String blocked = "";
         if (up) {
            // Leaving a mode it stepped down into: a bounce if that was recent.
            long since = now - autoDownIntoAt[from];
            if (autoDownIntoAt[from] != 0L && since < (long)(AUTO_FLAP_WINDOW_SECONDS * 1.0e9)) {
               autoBackoffSeconds[from] = autoBackoffSeconds[from] == 0.0
                  ? AUTO_BACKOFF_FIRST_SECONDS
                  : Math.min(AUTO_BACKOFF_MAX_SECONDS, autoBackoffSeconds[from] * 2.0);
               autoDownBlockedUntil[from] = now + (long)(autoBackoffSeconds[from] * 1.0e9);
               blocked = String.format("; спуск в x%d отложен на %.0f с — отскок через %.1f с", from, autoBackoffSeconds[from], since / 1.0e9);
            } else {
               autoBackoffSeconds[from] = 0.0;
            }
         } else {
            autoDownIntoAt[autoCurrent] = now;
         }

         ResolutionScaler.LOGGER
            .info(
               "ResolutionScaler: генерация «авто»: x{} → x{} (настоящий кадр {} мс, обновление экрана {} мс){}",
               new Object[]{from, autoCurrent, String.format("%.1f", cost / 1.0e6), String.format("%.1f", refreshIntervalNanos / 1.0e6), blocked}
            );
      }

      return autoCurrent;
   }

   /**
    * Hold the end-of-frame present back until the cycle reaches its target
    * length, so that every display gap comes out equal to one slot. Called
    * immediately before the synthetic frame is blitted.
    *
    * <p>Does nothing at all unless the grid is BINDING -- unless one real frame
    * fits inside M refresh intervals. {@link #armMidPresents} aims off whichever
    * is later, the grid anchor this leaves behind or the real clock, so the mid
    * presents stay correct in both modes.
    *
    * <p>WITH THE LOW-LATENCY SPLIT ON this is only the GUARD, a couple of
    * milliseconds kept in front of the present to absorb frame-time variation;
    * {@link #awaitNextCycle} has already spent the bulk of the wait behind the
    * previous present, where it is not input lag. With it off, the whole wait
    * happens here, exactly as it did before 5.0.0.
    */
   public static void awaitPresentSlot() {
      // BELOW THE GRID THE GRID IS NOT FOLLOWED AT ALL, and this early return is
      // what makes that true rather than merely documented.
      //
      // The header says "W > M*R: nothing is parked", and the slot arithmetic
      // agrees -- but the code underneath used to run the grid anyway, with a
      // cycle of workEma. That parks every frame that comes in faster than the
      // average and lets every slower one overrun, so the anchor performs a
      // random walk away from the real present instants (a reflected walk, since
      // parking can only push a present later). Within a few seconds it sits tens
      // of milliseconds in the past, and the mid presents -- derived FROM that
      // anchor -- then aim at a moment that has already gone. The held real frame
      // therefore went out at the very first render-pass boundary of the next
      // frame, microseconds after the synthetic one, so the synthetic frame was
      // overwritten before the display ever scanned it: generation ran, cost its
      // passes, and showed nothing. That is exactly the "below Hz/2 the generated
      // frames do not appear" case.
      if (slotNanos <= 0L || !gridBinding) {
         awaitLastGapBelowGrid();
         presentTargetNanos = System.nanoTime();
         return;
      }

      long now = System.nanoTime();
      if (presentTargetNanos == 0L || now - presentTargetNanos > GRID_RESYNC_NANOS) {
         // First cycle, or a hitch long enough that catching up would mean
         // presenting several frames back to back. Start the grid again here.
         presentTargetNanos = now;
         return;
      }

      // NOT ADVANCED HERE. The target already points at THIS present -- awaitNextCycle
      // moved it forward a cycle right after the previous one. Advancing in both
      // places would double the cycle, which is the kind of arithmetic slip that
      // reads as "generation halved my frame rate".
      if (presentTargetNanos - now <= 0L) {
         // The frame overran its slot: nothing to wait for.
         return;
      }

      if (!loggedGrid) {
         loggedGrid = true;
         ResolutionScaler.LOGGER
            .info(
               "ResolutionScaler: генерация кадров привязана к частоте монитора — настоящих кадров {} в секунду, по {} картинки на каждый, показ каждые {} мкс. F3 показывает только настоящие",
               new Object[]{1000000000L / (slotNanos * multiplier), multiplier, slotNanos / 1000L}
            );
      }

      parkThroughMids(presentTargetNanos);
      parkedNanos += System.nanoTime() - now;
   }

   /**
    * Everything this cycle still owes, given its instants back. Called at the top
    * of the next present, BEFORE the generator overwrites the textures those
    * images live in -- which is the whole reason it cannot simply be left to the
    * wait below.
    *
    * <p>With the low-latency split on this finds an empty queue, because
    * {@link #awaitNextCycle} already served it. With the split OFF the wait sits
    * at the END of the frame instead, i.e. after this point, so this is where the
    * images owed to a cycle that finished early get spaced out. Whatever is still
    * pending past the next present target goes out immediately and adjacent, as
    * it always did -- a lost opportunity for one cycle, never a dropped frame.
    */
   public static void drainMidPresents() {
      if (!isMidPending()) {
         return;
      }

      long now = System.nanoTime();
      // Never park a nanosecond longer than the last image owed needs: this sits
      // in FRONT of the frame's work, so anything spent here is spent twice --
      // once as this delay and again as the wait before the next present.
      long lastOwed = midTargetNanos[midCount - 1];
      long until = Math.min(presentTargetNanos, lastOwed);
      // The second test is what keeps this from waiting for nothing: an image
      // armed before the first measurement carries no instant at all (MAX_VALUE),
      // and there is no reason to hold the frame back for one.
      if (slotNanos > 0L && gridBinding && until > now && midTargetNanos[midFired] <= until) {
         parkThroughMids(until);
         parkedNanos += System.nanoTime() - now;
      }

      FramePresenter.flushPending();
   }

   /**
    * Park until {@code deadlineNanos}, WAKING at every mid present that is owed
    * before it and putting that image on the display at its own instant.
    *
    * <p>This is the 3x fix, and it is three lines because the situation was
    * already right there: the render thread is idle at exactly the moments an
    * image is due, and a present is a blit plus a swap -- no render pass, no
    * frame in progress, nothing that needs the loop to be running. Before this,
    * an image whose slot fell in the dead time simply waited for the next pass
    * boundary and arrived on top of the following one.
    *
    * <p>STARTING A PRESENT EARLY TO PAY FOR ITS OWN SWAP WAS TRIED HERE AND DOES
    * NOT WORK -- the swap of the last mid is not a cost, it is a pin the driver
    * sets. The measurement is in {@link FramePresenter}'s header, and what to do
    * about it instead is in {@link #awaitPresentSlot}.
    */
   private static void parkThroughMids(long deadlineNanos) {
      while (midFired < midCount) {
         long due = midTargetNanos[midFired];
         // Inclusive: an image due exactly at the deadline is older scene time
         // than whatever the deadline belongs to, so it goes first.
         if (due > deadlineNanos) {
            break;
         }

         park(due);
         // Advances midFired even if the image cannot be shown, so this cannot
         // spin on a null target. The instant it actually reached the display is
         // recorded by the presenter, on every path rather than only this one --
         // see FramePresenter#lastMidPresentNanos.
         FramePresenter.presentOne();
      }

      park(deadlineNanos);
   }

   /**
    * Advance the grid to the next cycle and spend the bulk of its wait HERE,
    * right after the present, where it precedes the next frame's input poll
    * instead of following it. See the header for why that is the whole of the
    * latency mechanism, and for what it costs.
    *
    * <p>Must be called after {@link #armMidPresents}, which still needs the
    * target pointing at the present that just happened.
    */
   public static void awaitNextCycle() {
      if (slotNanos <= 0L) {
         return;
      }

      if (!gridBinding) {
         placeBelowGrid();
         return;
      }

      if (presentTargetNanos == 0L) {
         return;
      }

      presentTargetNanos += slotNanos * multiplier;
      if (!ResolutionScalerConfig.get().isFrameGenLowLatency()) {
         // The whole wait stays in front of the next present, i.e. inside the
         // input-to-photon path. Pre-5.0.0 behaviour, kept as the A/B control.
         return;
      }

      // Stop early enough that a frame of average length still lands on the
      // target with the guard to spare, and let awaitPresentSlot spend whatever
      // of the guard the frame did not need.
      long earlyUntil = presentTargetNanos - (long)workEma - cushionNanos();
      long now = System.nanoTime();
      if (earlyUntil <= now) {
         return;
      }

      // THE 3x PATH. Everything this wait covers is dead time in which a mid
      // present may be due, and those are exactly the ones no render pass
      // boundary can reach -- the frame has not started working yet. What is due
      // after earlyUntil falls inside the working span and is served there.
      parkThroughMids(earlyUntil);
      parkedNanos += System.nanoTime() - now;
   }

   /**
    * Space this cycle's held images out BELOW THE GRID, by taking the wait the
    * driver was going to impose anyway and spending it here instead.
    *
    * <p>=====================================================================
    * WHY BELOW THE GRID THERE WAS NO MECHANISM AT ALL -- MEASURED 2026-09-04
    * =====================================================================
    *
    * <p>Every wait in this class used to sit behind {@link #gridBinding}, and so
    * did the only thing that can put an image out at an arbitrary instant,
    * {@link #parkThroughMids}. Below the grid, then, a held image could reach the
    * display in exactly two ways: a render pass boundary
    * ({@link FramePresenter#onRenderPassFinished}), or the flush at the top of
    * the next cycle. Neither is a placement.
    *
    * <p>AND THE PASS BOUNDARIES CANNOT SERVE IT, WHICH IS NOT BAD LUCK. Below the
    * grid the GPU is the bottleneck: the render thread issues the whole frame in
    * a few milliseconds and then stands still inside the driver waiting for the
    * queue. So every boundary of the cycle is bunched into its first few
    * milliseconds, while the deadlines this class sets -- a slot and two slots
    * in, i.e. 14 ms and 29 ms of a 43 ms cycle -- fall where the render thread is
    * asleep inside a driver call and none of this code runs at all. The images
    * then went out back to back at the top of the next cycle.
    *
    * <p>THE NUMBERS, from three runs at 165 Hz on 2026-09-04 (the pacing meter's
    * first sight of 3x):
    *
    * <pre>
    *   3x, 55 real fps, grid binding    even 90-99 %   clumped 0-8/s    shadows 9-17/s
    *   2x, 82 real fps, grid binding    even 89-98 %   clumped 0-1/s    shadows 3-38/s
    *   3x, 20-39 real fps, BELOW GRID   even 0-7 %     clumped 32-68/s  shadows 0/s
    * </pre>
    *
    * <p>AND THE SAME RUN AFTER THIS METHOD EXISTED (2026-09-05, 22-25 real fps):
    * even 26-42 %, clumped 10-27/s, shadows 1-10/s, measured slack 36-40 ms. The
    * slack column is the confirmation that mattered -- the driver really does
    * block in the swap, so there was a wait here to take. The even column stuck
    * at 30 % because the budget was one mid short; see {@link #SLACK_USE}.
    *
    * At 23 real frames a second that is 40 of 69 presents arriving on top of the
    * one before, so the display saw about 23 distinguishable images instead of
    * 69: "the frames stop being shown", exactly as reported. The shadow column is
    * the independent check -- below the grid every image is already more than
    * half a slot late, so {@link #isMidBadlyLate} is always true and the shadow
    * guard never even fires.
    *
    * <p>WHAT MAKES THIS SAFE. The budget is the MEASURED slack and nothing else,
    * so the mechanism can only spend time that was already being lost. On a
    * machine bound by its CPU the swap does not block, the slack is near zero,
    * and this returns without parking a nanosecond -- the behaviour is then
    * bit-for-bit what it was before. Only part of the measured slack is spent
    * ({@link #SLACK_USE}, {@link #SLACK_GUARD_NANOS}), and never past the last
    * image owed: once the queue is empty of images there is nothing left to buy
    * and the frame should get on with it.
    *
    * <p>NOT GATED ON THE LOW-LATENCY SETTING, unlike the grid branch above. That
    * switch decides WHERE the grid's wait sits -- in front of the present or
    * behind it -- and below the grid there is no such wait to move: this is a
    * placement mechanism, not a latency one, and switching it off would only
    * bring back images the display cannot tell apart.
    *
    * <p>THE JAVADOC ABOVE BELONGS TO {@link #placeBelowGrid}, which this method
    * now wraps in order to count what it could not place.
    */
   /**
    * Hold the cycle-end present back until one slot after the last mid image
    * actually appeared, BUT NEVER BY MORE THAN {@link #holdShare} of a slot.
    * This is the below-grid placement that the two failed builds pointed at, and
    * it moves the one instant in the cycle that is still free.
    *
    * <p>=====================================================================
    * THE LAST MID IS PINNED, SO MOVE WHAT IS NOT -- MEASURED 2026-09-05
    * =====================================================================
    *
    * <p>Two builds went at the third image of a 3x cycle directly -- a bigger
    * budget ({@link #SLACK_USE} 0.7 to 0.9), then a head start sized to its own
    * swap block -- and the per-position breakdown says both were aimed at
    * something that does not move. Asked for at 0.50 of the cycle and asked for
    * at 0.67, that image RETURNED at 0.80 and at 0.83; the head start went
    * straight into a longer block. The driver decides when that swap comes back,
    * and neither the budget nor the deadline is what sets it.
    *
    * <p>WHICH LEAVES THE OTHER END OF THE CYCLE. The images land at 0, 0.33 and
    * 0.80 of the cycle, so the gaps are 0.33 / 0.47 / 0.20 -- 16, 23 and 8 ms at
    * 21 real fps. The first two instants are the mod's own and the third is the
    * driver's; the CYCLE BOUNDARY, however, is the mod's again, because the
    * present that ends the cycle happens when this method lets it. Delay it by
    * 0.13 of a cycle and the whole thing squares up:
    *
    * <pre>
    *   before   [end] 8.3   [1] 16.0   [2] 23.3      slot 15.6, cycle 47.6
    *   after    [end] 14.6  [1] 15.6   [2] 17.0      every gap inside tolerance
    * </pre>
    *
    * <p>AND THE MEASURED RESULT WAS BETTER THAN THE ARITHMETIC, because the pin
    * turned out not to be a pin at all. Same scene, same 21 real fps:
    *
    * <pre>
    *   even 34 % -> 44 % -> 75 %          across the budget, head-start and hold builds
    *   [2] gap 20.8 -> 23.3 -> 18.5 ms    slot ~15.6 throughout
    *   [2] swap block 6.1 -> 15.3 -> 2.9 ms
    *   real fps 22 -> 21 -> 21.2          unchanged, which is the point
    * </pre>
    *
    * The block did not move the image; it was the DRIVER'S QUEUE being full, and
    * the hold gives that queue the time to drain, so the swap stops blocking and
    * the image lands where it was asked for. That also settles why the head start
    * failed: it asked earlier of a queue that was not ready either way.
    *
    * <p>AND IT IS FREE, WHICH IS THE PART THAT MATTERS. Below the grid the render
    * thread spends the whole cycle waiting on the GPU: the run measures 50 ms of
    * slack in a 47 ms cycle, 15 of it inside that one blocked swap. A delay taken
    * out of that queue does not slow the GPU down, so the cycle length -- and the
    * real frame rate with it -- is unchanged. The delay is capped by the same
    * measured budget the mid placement spends from, minus whatever that has
    * already taken this cycle, so on a CPU-bound machine there is no slack, the
    * cap is zero and this does nothing at all.
    *
    * <p>WHAT IT COSTS: this wait sits in FRONT of the present, so unlike
    * {@link #awaitNextCycle} it is input latency -- about 6 ms at 21 fps, a
    * third of a slot. That is the trade the below-grid cadence is worth; above
    * the grid this branch never runs.
    *
    * <p>=====================================================================
    * IT IS A FEEDBACK LOOP, AND THE CAP IS WHAT MAKES IT CONVERGE -- 2026-09-05
    * =====================================================================
    *
    * <p>The first build of this hold aimed at "last mid + one slot" with no cap
    * of its own, on the reasoning that the shared slack budget bounded it. The
    * budget was then separated from the mid placement's -- and that budget WAS
    * the bound. What came back was a perfect cadence at a third fewer frames:
    * even 100 %, worst deviation 0.4 ms, 10 real fps against the 21 of the run
    * before, which is a pacer keeping a grid it stretched itself.
    *
    * <p>THE ARITHMETIC, which should have been done before the build. The last
    * mid lands at 0.8 of the cycle, so the target is 0.8C + C/3 = 1.13C -- past
    * the end of the cycle it is trying to place. The cycle grows, the slot is a
    * third of the cycle, so the slot grows, so the hold grows. With a hold of a
    * whole slot the fixed point is
    *
    * <pre>   C = W + C/3   =>   C = 1.5 W   -- a third of the real frames, gone
    * </pre>
    *
    * and with the hold capped at {@code k} slots it is {@code C = W/(1 - k/3)}:
    * convergent for any k, and priced in advance. k = 0.25 costs 8 % of the real
    * frame rate at the very most, and in practice much less, because a hold this
    * short is mostly absorbed by the queue drain it causes -- the build that had
    * this size by accident (its budget left it 2-4 ms of a 15.7 ms slot) paid
    * nothing measurable: 21.2 real fps against 21, at even 75 %.
    *
    * <p>AND THE SAME ARITHMETIC BOUNDS WHAT THIS CAN EVER BUY. Three images even
    * in a cycle whose third image is pinned at 0.8 needs the boundary moved by
    * 0.2C, i.e. 20 % of the real frame rate. That is not a bug to be fixed by a
    * better cap, it is the price of the last 25 % of evenness, and it is not
    * worth paying: a fifth of the frames buys a quarter of one image's placement.
    * If the cadence has to be perfect below the grid, the answer is TWO images
    * per cycle there rather than three -- x3 degrading to x2 the way it already
    * degrades above Hz/2 -- and that is a decision for the player's switch, not
    * for this method.
    */
   private static void awaitLastGapBelowGrid() {
      // Nothing to measure a gap from: no images were placed this cycle, so the
      // display is being fed by the loop alone and the boundary is already the
      // only instant there is.
      long lastMid = FramePresenter.lastMidPresentNanos();
      if (lastMid == 0L || midFired == 0 || slotNanos <= 0L) {
         return;
      }

      long now = System.nanoTime();
      // Capped so the loop converges: the hold lengthens the cycle, the cycle
      // sizes the slot, and the slot sizes the hold. See END_HOLD_SHARE for the
      // fixed point, the measured price, and what an uncapped one cost.
      long until = Math.min(lastMid + slotNanos, now + (long)(slotNanos * END_HOLD_SHARE));
      if (until <= now) {
         // The frame's own work already outlasted the slot. Nothing to hold back,
         // and holding it anyway would cost a real frame for no placement.
         return;
      }

      long budget = belowGridBudgetNanos();
      if (budget <= 0L) {
         return;
      }

      long deadline = Math.min(until, now + budget);
      park(deadline);
      long held = System.nanoTime() - now;
      // The SLACK counter, like every other below-grid wait: this is time the
      // driver was going to hold the thread for anyway, and subtracting it from
      // the work estimate would shrink the slot that sizes it.
      slackParkedNanos += held;
      PresentPacing.noteEndHold(held);
   }

   /**
    * How much of the measured slack the below-grid placement may spend this
    * cycle, shared by the mid placement and the cycle boundary -- they come out
    * of the same idle time and must not each claim all of it.
    */
   private static long belowGridBudgetNanos() {
      // NOTHING TO SPEND WHILE THE THROTTLE HOLDS THE QUEUE SHORT -- 2026-09-25.
      // This budget is "time the driver was going to take anyway", and that was
      // true only while the render thread ran a frame ahead of the GPU and sat
      // in the swap waiting for it. With FrameThrottle on, the GPU has one pass
      // queued and no more, so every microsecond parked here is a microsecond
      // the GPU stands idle -- the offline harness measured it as x3 losing a
      // fifth of its real frames (20.7 -> 16.5) to parks that were feeding
      // their own slack counter. The waiting now happens at the pass boundaries,
      // where it places images instead of costing frames.
      if (FrameThrottle.isActive()) {
         return 0L;
      }

      // Nor while the pass map places the images (2026-09-26). A park presents
      // on the CPU's clock, and with the render thread running ahead that puts
      // the image at the END of whatever the GPU has queued -- the very
      // placement the map exists to replace. Measured with the throttle off:
      // the parks took every image before the plan could (0 planned a second).
      if (PassTimeline.isRecording() || AsyncPresenter.isActive()) {
         return 0L;
      }

      long slack = (long)slackEma;
      if (slack < MIN_SLACK_NANOS) {
         return 0L;
      }

      return Math.min((long)(slack * SLACK_USE), slack - SLACK_GUARD_NANOS);
   }

   private static void placeBelowGrid() {
      if (midFired >= midCount) {
         return;
      }

      long now = System.nanoTime();
      // The fraction binds at the large slacks this is for, the absolute guard at
      // the small ones -- see SLACK_USE.
      //
      // NOT REDUCED BY WHAT awaitLastGapBelowGrid ALREADY SPENT, though the two
      // waits do come out of one pot. Sharing the budget was tried in the build
      // that introduced the hold and it cost more than it protected: the mids
      // need two slots of reach (31 ms of a 46 ms cycle) and the hold's few
      // milliseconds took the remainder below that often enough to leave 7-11
      // images a second unplaced, each one an image going out adjacent to
      // another. The hold is bounded by a slot on its own and comes out of a
      // queue with 15 ms of headroom -- the swap block collapsing from 15.3 ms
      // to 2.9 ms when the hold appeared is that headroom, measured.
      long budget = belowGridBudgetNanos();
      if (budget <= 0L) {
         return;
      }

      // Never past the last image owed: parking beyond it would be pure delay,
      // and delay below the grid is a real frame the machine did not render.
      long until = Math.min(midTargetNanos[midCount - 1], now + budget);
      // And never for nothing: a budget that does not reach even the first image
      // buys no placement, so spending it here would only move the driver's wait
      // without gaining anything for it.
      if (until <= now || midTargetNanos[midFired] > until) {
         return;
      }

      parkThroughMids(until);
      // Into the SLACK counter, not the work one -- see the field's note for why
      // subtracting this from the work estimate would make the mechanism chase
      // its own tail.
      slackParkedNanos += System.nanoTime() - now;
   }

   private static void park(long deadlineNanos) {
      long spinFrom = deadlineNanos - SPIN.margin();
      long now = System.nanoTime();
      if (now < spinFrom) {
         SLEEP.sleep(spinFrom - now);
         now = System.nanoTime();
         SPIN.recordPark(spinFrom, now, deadlineNanos);
      }

      long spinStart = now;
      while (now < deadlineNanos) {
         Thread.onSpinWait();
         now = System.nanoTime();
      }

      SPIN.recordSpin(now - spinStart);
      logSpinIfDue(now);
   }

   /**
    * Every ten seconds: the learned margin and what it cost. The acceptance line
    * for SpinMargin -- "late" must stay near zero (pacing unchanged) while the
    * spin per second drops below the old 1.5 ms per wait.
    */
   private static void logSpinIfDue(long now) {
      if (spinLogNanos == 0L) {
         spinLogNanos = now;
         return;
      }

      long span = now - spinLogNanos;
      if (span < SPIN_LOG_INTERVAL_NANOS) {
         return;
      }

      spinLogNanos = now;
      long parks = SPIN.takeSamples();
      long spun = SPIN.takeSpunNanos();
      long late = SPIN.takeLateWakes();
      if (parks > 0L && ResolutionScalerConfig.get().isPerformanceOverlayEnabled()) {
         ResolutionScaler.LOGGER.info(
            "ResolutionScaler: ожидание кадра — запас вращения {} мкс (было {}), вращение {} мс/с, засыпаний {}/с, проспали срок {}",
            new Object[]{SPIN.margin() / 1000L, SPIN_MARGIN_NANOS / 1000L, String.format(java.util.Locale.ROOT, "%.1f", spun / 1.0E6 / (span / 1.0E9)),
               parks * 1000000000L / span, late}
         );
      }
   }

   /**
    * Everything held back at this boundary gets its instant here: at M=2 that is
    * one image (the real frame, a slot later), at M=3 two (the second synthetic
    * a slot later, the real frame two slots later), at M=4 three. Image k is due
    * k slots after the anchor whatever M is -- the only thing M changes is how
    * many there are and how long a slot lasts. Called immediately after the
    * end-of-loop blit.
    */
   public static void armMidPresents(int count) {
      generating = true;
      rotateTimeline();
      midFired = 0;
      midCount = Math.max(0, Math.min(midTargetNanos.length, count));
      if (midCount == 0) {
         return;
      }

      if (slotNanos <= 0L) {
         // First cycle after a reset: no measurement yet, so there is nothing to
         // aim at. The frames are still held and still presented -- see
         // FramePresenter#flushPending -- they just go out at the end of the
         // frame like they used to.
         for (int i = 0; i < midCount; i++) {
            midTargetNanos[i] = Long.MAX_VALUE;
         }

         return;
      }

      // ANCHORED ON THE ACTUAL PRESENT, NOT ON THE GRID TARGET. This method runs
      // immediately after the blit, so `now` is the instant that present really
      // happened; `presentTargetNanos` is only where it was supposed to happen.
      // In grid mode the wait above makes the two equal and this changes nothing.
      // Outside it -- and after an overrun inside it -- the target lags reality,
      // and a slot past a stale target can already be in the past, which fires
      // the mid present at the very first pass boundary of the next frame and
      // puts two images back-to-back. Taking the later of the two keeps the ideal
      // grid where it is honoured and falls back to the real clock where it is
      // not.
      long anchor = Math.max(System.nanoTime(), presentTargetNanos);
      for (int i = 0; i < midCount; i++) {
         midTargetNanos[i] = anchor + slotNanos * (i + 1L);
      }
   }

   /**
    * The cycle-end present has just happened: this cycle's boundaries become
    * the previous cycle's, and the clock restarts here.
    *
    * <p>Kept only if the cycle was ONE frame. A frame that produced no synthetic
    * image (the camera stood still, a resize) never arms, so the cycle that
    * ends here would be two frames long and would teach the next one a shape it
    * does not have.
    */
   private static void rotateTimeline() {
      long now = System.nanoTime();
      if (cycleAnchorNanos != 0L && boundaryCount >= 2 && framesSinceArm == 1) {
         long cycle = now - cycleAnchorNanos;
         if (cycle > 0L && cycle < MAX_PLAUSIBLE_PERIOD_NANOS) {
            System.arraycopy(boundaryAt, 0, prevBoundaryAt, 0, boundaryCount);
            prevBoundaryCount = boundaryCount;
            prevCycleNanos = cycle;
         } else {
            prevBoundaryCount = 0;
         }
      } else {
         prevBoundaryCount = 0;
      }

      framesSinceArm = 0;
      boundaryCount = 0;
      cycleAnchorNanos = now;
   }

   /** Cheap enough to sit at the end of every render pass in the frame. */
   public static boolean isMidDue() {
      return midFired < midCount && System.nanoTime() >= midTargetNanos[midFired];
   }

   /**
    * One marked pass boundary on the throttled timeline, recorded AFTER the
    * throttle's wait -- i.e. at the instant the GPU finished the pass before
    * this one. See {@link #isMidDueOnTimeline}.
    */
   /**
    * An image reached the screen -- the GPU's own instant, from
    * {@link PresentClock}. The pacer keeps one number from it: how long after
    * its blit the cycle-end image actually appears, which is the generation
    * passes plus whatever of the frame the GPU was still finishing. The
    * timeline measures every other instant from the same kind of moment, so
    * this is what puts the cycle's first gap on the same clock as the rest.
    */
   static void onDisplayed(int slotId, long shownNanos, long issuedNanos) {
      if (slotId != PresentPacing.SLOT_CYCLE_END) {
         return;
      }

      // Clamped at zero, not dropped: the two clocks are matched to within the
      // few microseconds a GPU clock read takes, and a stamp a hair "before" its
      // blit is that noise, not a measurement.
      long delay = Math.max(0L, shownNanos - issuedNanos);
      if (delay < MAX_PLAUSIBLE_PERIOD_NANOS) {
         endShownDelayNanos = endShownDelayNanos == 0.0 ? delay : endShownDelayNanos + WORK_EMA_ALPHA * (delay - endShownDelayNanos);
      }

      noteGpuBusy(shownNanos, issuedNanos);
   }

   /**
    * =====================================================================
    * HOW MUCH OF THE CYCLE THE GPU ACTUALLY WORKS -- FOR AUTO (2026-09-26)
    * =====================================================================
    *
    * <p>{@link #workEma} is the render thread's time with the parks taken out,
    * and on the grid that is NOT what the machine can do: the thread parks
    * after the present, the GPU finishes the frame during that park, and the
    * next frame's CPU time no longer contains any of it. The harness showed it
    * plainly -- a frame costing the GPU 9 ms measured 5.6 ms of work at x4 --
    * and AUTO, reading work alone, could step up but never back down.
    *
    * <p>So the GPU's side is measured directly, from stamps that already
    * exist. Cycle c on the screen runs from cycle-end image c-1 to image c. The
    * GPU can only be idle in it between image c-1 reaching the screen and the
    * render thread starting frame c ({@link #noteCycleStart}); everything else
    * of the cycle it was working or waiting on commands the CPU had not sent,
    * i.e. the frame was costing it that time either way. Busy = cycle - idle,
    * and max(work, busy) is what one real frame costs this machine.
    */
   private static void noteGpuBusy(long shownNanos, long issuedNanos) {
      if (lastEndShownNanos != 0L && lastEndIssuedNanos != 0L) {
         long cycle = shownNanos - lastEndShownNanos;
         // The first frame start after the previous image was sent.
         long start = 0L;
         for (int i = 0; i < Math.min(cycleStarts, CYCLE_STARTS); i++) {
            long s = cycleStartAt[i];
            if (s > lastEndIssuedNanos && (start == 0L || s < start)) {
               start = s;
            }
         }

         if (cycle > 0L && cycle < MAX_PLAUSIBLE_PERIOD_NANOS && start != 0L && start - lastEndIssuedNanos < MAX_PLAUSIBLE_PERIOD_NANOS) {
            // Idle at the head of the cycle: image c-1 on screen, next frame
            // not started yet. And at its TAIL, the one the harness caught
            // hiding: generation done, but the image held back to its grid
            // instant -- the GPU waits for a blit the pacer has not sent.
            long idle = Math.max(0L, start - lastEndShownNanos);
            if (generatedAtNanos != 0L && generatedAtNanos > lastEndShownNanos && generatedAtNanos < shownNanos) {
               idle += Math.max(0L, issuedNanos - generatedAtNanos);
            }

            long busy = Math.max(0L, cycle - idle);
            gpuBusyEma = gpuBusyEma == 0.0 ? busy : gpuBusyEma + WORK_EMA_ALPHA * (busy - gpuBusyEma);
         }
      }

      lastEndShownNanos = shownNanos;
      lastEndIssuedNanos = issuedNanos;
   }

   /** For the harness and the log: {work, GPU busy} per real frame, in milliseconds. */
   static double[] autoInputsMillis() {
      return new double[]{workEma / 1.0e6, gpuBusyEma / 1.0e6};
   }

   /** The GPU finished this cycle's generation at {@code shownNanos} (CPU clock), from PresentClock#MARK_GENERATED. */
   static void onGenerated(long shownNanos) {
      generatedAtNanos = shownNanos;
      if (generatingAtNanos != 0L && shownNanos > generatingAtNanos && shownNanos - generatingAtNanos < MAX_PLAUSIBLE_PERIOD_NANOS && multiplier > 1) {
         // Per synthetic image, so a change of mode does not read as a change of cost.
         double perImage = (shownNanos - generatingAtNanos) / (double)(multiplier - 1);
         genPerImageEma = genPerImageEma == 0.0 ? perImage : genPerImageEma + WORK_EMA_ALPHA * (perImage - genPerImageEma);
      }

      generatingAtNanos = 0L;
   }

   /** Where this cycle's generation began on the GPU, from PresentClock#MARK_GENERATING. */
   static void onGenerating(long shownNanos) {
      generatingAtNanos = shownNanos;
   }

   /** The render thread is starting a new frame -- right after the wait that follows a cycle-end present. */
   public static void noteCycleStart() {
      cycleStartAt[cycleStarts % CYCLE_STARTS] = System.nanoTime();
      cycleStarts++;
   }

   /** The previous cycle's boundary {@code k}, or the cycle's end past the last one. */
   private static double timelineAt(int k) {
      return k < prevBoundaryCount ? prevBoundaryAt[k] : prevCycleNanos;
   }

   static void noteTimelineBoundary() {
      if (cycleAnchorNanos != 0L && boundaryCount < MAX_BOUNDARIES) {
         boundaryAt[boundaryCount++] = System.nanoTime() - cycleAnchorNanos;
      }
   }

   /**
    * THE FALLBACK SINCE 2026-09-26, used only while {@link PassTimeline} has no
    * measured cycle or is switched off. Its premise -- that the instant the
    * throttle releases boundary k is when the GPU finished pass k -- holds only
    * at a lead of one, and in a shaderpack frame not even then: most of the
    * GPU's work there has no blaze3d boundary around it. In game it put the
    * mid image at 18 ms of a 23 ms cycle. See PassTimeline's header.
    *
    * <p>Whether the next image should go out at THIS pass boundary, judged on the
    * screen's clock rather than the CPU's. Only called while
    * {@link FrameThrottle} holds the render thread to within one pass of the
    * GPU, which is what makes the arithmetic below mean anything.
    *
    * <p>=====================================================================
    * NEAREST BOUNDARY, NOT FIRST BOUNDARY AFTER -- 2026-09-25
    * =====================================================================
    *
    * <p>The CPU-clock rule presents at the first boundary at or after the
    * deadline. With the GPU a pass behind, that image reaches the screen only
    * when the pass now in flight is done -- and a shaderpack frame has passes
    * of ten milliseconds and more (shadows, terrain, the composite chain) with
    * no boundary inside them. So the image landed up to a whole heavy pass late,
    * every cycle, and at x3 that was the difference between even and not: the
    * offline harness put the first mid 7 ms behind a 16 ms slot.
    *
    * <p>The previous cycle's boundaries say how long each pass took, so both
    * options are known here: present NOW, and the image appears when the pass
    * in flight ends; wait for the next boundary, and it appears a pass later.
    * The image goes out now if now is the nearer of the two to its target.
    *
    * <p>=====================================================================
    * AND THE TARGET MOVES WITH THE FRAME -- WHY UNSTEADY FRAME RATES WERE WORSE
    * =====================================================================
    *
    * <p>The deadline used to be {@code anchor + i * slot} with the slot taken
    * from a SMOOTHED cycle. A frame 30 % longer than the average then got its
    * mid at the average's midpoint, and the whole 30 % landed in the last gap --
    * which is exactly "the pacing falls to 30-40 % when the frame rate is low
    * and unsteady": at 20 fps the frames swing by tens of milliseconds, and the
    * last gap swung with them.
    *
    * <p>Here the cycle is re-predicted at every boundary from how far this frame
    * has got compared with the last one at the same boundary: running 30 %
    * slow so far, it is predicted 30 % long, and the images are spread over
    * that. A frame that is uniformly slower is then divided evenly, which is the
    * best any pacing can do -- the frame rate itself is not the pacer's to fix.
    */
   static boolean isMidDueOnTimeline(int trailing) {
      if (midFired >= midCount) {
         return false;
      }

      long now = System.nanoTime();
      if (cycleAnchorNanos == 0L || boundaryCount == 0 || prevBoundaryCount < 2 || prevCycleNanos <= 0L) {
         // No timeline yet -- the first cycles after a reset. The CPU clock is
         // what there is.
         return now >= midTargetNanos[midFired];
      }

      int k = boundaryCount - 1;
      double elapsed = boundaryAt[k];
      int kk = Math.min(k, prevBoundaryCount - 1);
      double before = prevBoundaryAt[kk];
      double speed = before > MIN_PROGRESS_NANOS ? Math.max(SPEED_MIN, Math.min(SPEED_MAX, elapsed / before)) : 1.0;
      double cycle = Math.max(elapsed, speed * prevCycleNanos);
      // Counted from when the cycle-end image was ON SCREEN, not from when it
      // was sent: the generation passes run in between, and at x3 that alone put
      // the first mid a fifth of a slot early in the offline harness.
      double target = endShownDelayNanos + (midFired + 1) * cycle / multiplier;
      if (elapsed >= target) {
         return true;
      }

      // When a present reaches the screen if made now, and if made at the next
      // boundary instead. It waits behind whatever the GPU has not finished --
      // `trailing` marked passes, as asked of the markers themselves -- and the
      // previous cycle says how long that many passes take from here. With
      // nothing trailing it is on screen at once.
      int ahead = Math.max(0, trailing);
      double shownNow = elapsed + speed * Math.max(0.0, timelineAt(kk + ahead) - before);
      double shownNext = elapsed + speed * Math.max(0.0, timelineAt(kk + ahead + 1) - before);
      return target <= (shownNow + shownNext) * 0.5;
   }

   /**
    * THE FRAMERATE LIMITER IS ABOUT TO SLEEP -- put this cycle's images into that
    * sleep, at their own instants, before it does.
    *
    * <p>=====================================================================
    * WHERE MOST OF A BELOW-GRID CYCLE ACTUALLY GOES -- MEASURED 2026-09-07
    * =====================================================================
    *
    * <p>Twenty of every twenty-five milliseconds, in the measured scene, and not
    * one of them inside a frame. It is the last thing
    * {@code Minecraft#renderFrame} does, read off the 26.2 bytecode at offset 752:
    *
    * <pre>
    *   if (gameRenderState.framerateLimit &lt; 260)
    *       FramerateLimiter.limitDisplayFPS(framerateLimit);
    * </pre>
    *
    * <p>{@code limitDisplayFPS} sleeps until {@code lastFrameTime + 1e9/limit}. So
    * with a framerate limit set the render thread SLEEPS for most of the cycle,
    * starting right after the cycle's last image has been published and covering
    * exactly the instants at which the next cycle's images come due.
    *
    * <p>THE TRAP THIS SETS FOR ANYONE MEASURING, and it caught this project for
    * five builds: the swap does not block ({@code запас обмена} reads 0.4 ms) and
    * the GPU has caught up on every frame ({@link PipelineProbe} reads 100 %), so
    * every instrument the mod had said "the render thread is busy". It is not
    * busy, it is ASLEEP, and none of those numbers can tell the two apart. A sleep
    * costs nothing to spend.
    *
    * <p>So the images are placed HERE, and the limiter then sleeps whatever is
    * left. The frame is exactly as long as it was going to be.
    *
    * <p>HOW FAR IT MAY PARK IS MEASURED, not derived from the limit: the span this
    * method brackets is smoothed across cycles and used as the budget for the next
    * one, so a scene that grows heavier and shortens the sleep shrinks the budget
    * with it. The first cycles park nothing and only measure.
    *
    * <p>ALL THREE VERSIONS HAVE THIS PHASE, in the same place in the cycle -- the
    * statement right after the frame's own swap. What moved is the method: it is
    * {@code RenderSystem#limitDisplayFPS} called from {@code Minecraft#runTick} on
    * 1.21.11, and {@code FramerateLimiter#limitDisplayFPS} called from
    * {@code Minecraft#renderFrame} on 26.1.2 and 26.2. That is why
    * {@code FramerateLimiterMixin} has a copy per source set; the bytecode offsets
    * are in each of them.
    *
    * <p>The {@code setPastFramePresent} call below only means anything on 26.2,
    * where a present has to decide whether to take another image from the window
    * surface. The older versions swap a back buffer that always exists and never
    * ask; the flag is set there and never read.
    *
    * <p>And nothing is added to {@code parkedNanos}: the cycle's length is set by
    * the limiter rather than by this mod, so time spent inside its sleep must not
    * be subtracted from the work estimate -- doing so would shrink the slot that
    * sizes these very deadlines, and the whole schedule would collapse towards
    * zero.
    */
   public static void onLimiterEnter() {
      limiterEnterNanos = System.nanoTime();
      // The frame has published already; a present here must not take another
      // image, because nothing left in this frame would give it back.
      FramePresentHook.setPastFramePresent(true);
      if (midFired >= midCount || slotNanos <= 0L || limiterSpanEma <= 0.0) {
         return;
      }

      long budget = (long)limiterSpanEma - LIMITER_GUARD_NANOS;
      if (budget <= 0L) {
         return;
      }

      long until = Math.min(midTargetNanos[midCount - 1], limiterEnterNanos + budget);
      if (until <= limiterEnterNanos || midTargetNanos[midFired] > until) {
         return;
      }

      parkThroughMids(until);
   }

   /** Close the span opened by {@link #onLimiterEnter} and remember how long it was. */
   public static void onLimiterExit() {
      if (limiterEnterNanos == 0L) {
         return;
      }

      long span = System.nanoTime() - limiterEnterNanos;
      limiterEnterNanos = 0L;
      if (span > 0L && span < MAX_PLAUSIBLE_PERIOD_NANOS) {
         // The whole span, ours and vanilla's together: what is being measured is
         // how much sleep this phase is worth, and our parking only moves time
         // from one half of it to the other.
         limiterSpanEma = limiterSpanEma == 0.0 ? span : limiterSpanEma + WORK_EMA_ALPHA * (span - limiterSpanEma);
      }
   }

   /** Smoothed milliseconds the framerate limiter phase lasts, 0 when it never runs. */
   public static double limiterSleepMillis() {
      return limiterSpanEma / 1.0e6;
   }

   /**
    * Whether the image now owed is late enough that holding it any longer costs
    * the cadence rather than a fraction of it. Half a slot: past that the gap in
    * front of it and the gap behind it differ by more than the tolerance
    * {@link PresentPacing} calls even, so the unevenness is visible rather than
    * theoretical.
    *
    * <p>Read by the shadow-pass guard in {@link FramePresenter}, which is the
    * only place where an image can be held back for a reason unrelated to time.
    */
   public static boolean isMidBadlyLate() {
      if (midFired >= midCount || slotNanos <= 0L) {
         return false;
      }

      return System.nanoTime() - midTargetNanos[midFired] > slotNanos / 2L;
   }

   public static boolean isMidPending() {
      return midFired < midCount;
   }

   /** How many of this cycle's images are still owed. */
   public static int pendingMidCount() {
      return Math.max(0, midCount - midFired);
   }

   /** Which image the next mid present owes: 0-based, in display order. */
   public static int midIndex() {
      return midFired;
   }

   public static void clearMidPending() {
      if (midFired < midCount) {
         midFired++;
      }
   }

   /**
    * Every image of this cycle has been handed to {@link AsyncPresenter}: none is
    * owed on the render thread any more, so no boundary, park or flush here
    * shows one. The grid's own waits for the cycle-end image are untouched.
    */
   public static void handOffMids() {
      midFired = midCount;
   }

   /** Time the render thread spent waiting outside this class that is not frame work -- see AsyncPresenter#drain. */
   public static void noteParked(long nanos) {
      if (nanos > 0L) {
         parkedNanos += nanos;
      }
   }

   /**
    * One M-th of the target cycle: one refresh interval when the machine can
    * keep the grid, one M-th of a real frame when it cannot.
    */
   private static long computeSlot() {
      boolean wasBinding = gridBinding;
      gridBinding = false;
      if (workEma <= 0.0) {
         return 0L;
      }

      long share = (long)(workEma / multiplier);
      if (!ResolutionScalerConfig.get().isFrameGenLockToRefresh() || refreshIntervalNanos <= 0L) {
         return share;
      }

      // The grid can only be honoured while one real frame fits inside M refresh
      // intervals. When it cannot, the slot is still one M-th of a real frame --
      // that is where the mid presents go -- but nothing waits for them.
      //
      // ENTERED WITH A MARGIN, LEFT WITHOUT ONE -- 2026-09-23. A machine whose
      // average frame is exactly M refresh intervals used to lock, and then
      // every frame even slightly over the average was late: the lock at its
      // very edge is where dips show most. So the grid now waits until the
      // machine has the cushion to spare -- the honest form of "one real frame
      // more than Hz/M" -- and, once locked, stays locked while it still fits,
      // so the two thresholds cannot flap against each other.
      double budget = (double)refreshIntervalNanos * multiplier;
      gridBinding = wasBinding ? workEma <= budget : workEma + cushionNanos() <= budget;
      return Math.max(refreshIntervalNanos, share);
   }


   /** Records one frame's overshoot into the decaying peak. */
   private static void noteOvershoot(double overshoot, long now) {
      if (overshootPeakAtNanos != 0L) {
         double age = now - overshootPeakAtNanos;
         overshootPeakNanos *= Math.pow(0.5, age / CUSHION_HALF_LIFE_NANOS);
      }

      overshootPeakAtNanos = now;
      if (overshoot > overshootPeakNanos) {
         overshootPeakNanos = overshoot;
      }
   }

   /**
    * How long before its present a real frame is started: the recent worst
    * overshoot plus a margin, between the old fixed guard and one refresh
    * interval. See {@link #CUSHION_MARGIN_NANOS}.
    */
   private static long cushionNanos() {
      long cushion = Math.max(LATENCY_GUARD_NANOS, (long)overshootPeakNanos + CUSHION_MARGIN_NANOS);
      return refreshIntervalNanos > 0L ? Math.min(cushion, refreshIntervalNanos) : cushion;
   }

   /** The cushion in milliseconds, for the overlay. */
   public static double cushionMillis() {
      return cushionNanos() / 1.0e6;
   }

   /**
    * Whether inserting a synthetic frame is worth anything on this machine right
    * now. Call once per presented frame.
    *
    * <p>WHAT THIS TESTS. Generation is a way to fill a display the renderer
    * cannot keep up with, so the test is "is one real frame shorter than one
    * refresh interval", measured on the work estimate -- which excludes parking
    * by construction.
    *
    * <p>IT IS SKIPPED ENTIRELY IN GRID MODE, and that is the point rather than an
    * oversight: a machine faster than the refresh rate is exactly the machine the
    * grid can lock, and there generation buys even pacing and half the render
    * work. Switching it off there would remove the feature precisely where it
    * works best.
    */
   public static boolean generationWorthwhile() {
      updateRefreshInterval();
      if (ResolutionScalerConfig.get().isFrameGenLockToRefresh()) {
         bypassing = false;
         return true;
      }

      if (cooldown > 0) {
         cooldown--;
         return !bypassing;
      }

      if (workEma <= 0.0 || refreshIntervalNanos <= 0L) {
         return !bypassing;
      }

      boolean wasBypassing = bypassing;
      if (bypassing) {
         if (workEma > refreshIntervalNanos * BYPASS_LEAVE) {
            bypassing = false;
         }
      } else if (workEma < refreshIntervalNanos * BYPASS_ENTER) {
         bypassing = true;
      }

      if (bypassing != wasBypassing) {
         cooldown = FLIP_COOLDOWN_FRAMES;
         ResolutionScaler.LOGGER
            .info(
               bypassing
                  ? "ResolutionScaler: генерация кадров приостановлена — настоящих кадров и так хватает на весь монитор ({} мкс на кадр против {} мкс на обновление экрана)"
                  : "ResolutionScaler: генерация кадров возобновлена — настоящих кадров не хватает на весь монитор ({} мкс на кадр против {} мкс на обновление экрана)",
               new Object[]{(long)(workEma / 1000.0), refreshIntervalNanos / 1000L}
            );
      }

      return !bypassing;
   }

   /**
    * Last decision, without touching the clock. Used by the capture path, which
    * runs earlier in the frame than the decision itself.
    *
    * <p>Reports "active" whenever the auto-disable is switched off, so the
    * previous frame keeps being captured and generation stays seamless.
    */
   public static boolean isGenerationActive() {
      return !bypassing || !ResolutionScalerConfig.get().isFrameGenAutoDisable();
   }

   private static void updateRefreshInterval() {
      if (refreshIntervalNanos <= 0L) {
         int hz = Math.max(MIN_REFRESH_HZ, DisplayResolutionDetector.getRefreshRateHz());
         refreshIntervalNanos = 1000000000L / hz;
         if (!logged) {
            logged = true;
            ResolutionScaler.LOGGER
               .info(
                  "ResolutionScaler: генерация кадров показывает настоящий кадр в середине работы следующего (монитор {} Гц, обновление {} мкс)",
                  new Object[]{hz, refreshIntervalNanos / 1000L}
               );
         }
      }
   }
}
