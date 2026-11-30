package neoggtu.resolutionscaler;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import neoggtu.resolutionscaler.compat.IrisCompat;
import neoggtu.resolutionscaler.compat.VersionCompat;
import neoggtu.resolutionscaler.hardware.DisplayResolutionDetector;
import neoggtu.resolutionscaler.render.FxaaTuning;
import neoggtu.resolutionscaler.render.McasTuning;
import neoggtu.resolutionscaler.render.TaauTuning;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ResolutionScalerConfig {
   private static final Logger LOGGER = LoggerFactory.getLogger("resolutionscaler/config");
   private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
   private static final Path CONFIG_PATH = VersionCompat.configDir().resolve("resolutionscaler.json");
   private static ResolutionScalerConfig INSTANCE;
   private static boolean freshlyCreated;
   /** A reset from an older version happened this launch; see takeResetNotice. */
   private static boolean resetNoticePending;
   /**
    * Raise in a release to reset every player's settings to the defaults once --
    * see resetFromOlderVersion. 1 = the 2026-09-30 release.
    */
   private static final int CURRENT_CONFIG_VERSION = 1;
   /**
    * Base length of the Halton jitter sequence, scaled by the render scale in
    * {@link #getJitterPoints()}.
    *
    * <p>A fixed 16 was wrong: the sequence has to cover the OUTPUT grid, and how
    * many render-resolution samples that takes depends on how many output pixels
    * one render pixel has to fill. FSR2 uses {@code 8 / scale^2} for exactly this
    * reason -- at a 0.5 scale each render pixel covers four output pixels, so a
    * 16-point sequence runs out of distinct sub-pixel positions long before the
    * output grid is covered and the accumulation hits a ceiling that looks like
    * "the algorithm just isn't very good".
    */
   private static final int JITTER_POINTS_BASE = 8;
   private static final int JITTER_POINTS_MIN = 8;
   private static final int JITTER_POINTS_MAX = 64;
   private static final float LOW_RES_PIXEL_BONUS = 1.2F;
   /**
    * How much lower the temporal path may render than the classic one.
    *
    * <p>Zeroed on 2026-08-17 while the two paths were being compared: a temporal
    * path rendering 13% fewer samples and then being judged for not looking
    * better than the classic one is not a comparison. RESTORED the same evening,
    * once it was: the temporal path resolves detail its own input does not
    * contain, so it genuinely can start from a smaller render and still land
    * ahead -- and this is the only place in the mod where quality that has
    * already been paid for can be turned back into frames.
    */
   private static final float TEMPORAL_SCALE_BONUS = 0.05F;
   /**
    * Which reset this file has seen. An Integer on purpose: Gson runs the
    * constructor, so a primitive with an initializer would read as current in
    * a file that never had the field. Null = written before versions existed.
    */
   private Integer configVersion;
   private boolean upscalingEnabled = false;
   private ResolutionScalerConfig.Preset preset = ResolutionScalerConfig.Preset.BALANCED;
   private ResolutionScalerConfig.ColorGradingPreset colorGrading = ResolutionScalerConfig.ColorGradingPreset.OFF;
   private int sharpnessPercent = 100;
   /**
    * How many images per real frame reach the display: OFF, X2 (one synthetic
    * frame between each pair of real ones), X3 (two) or X4 (three).
    *
    * <p>WAS CHOSEN AUTOMATICALLY for a few hours on 2026-08-30, from the measured
    * frame rate against the refresh rate. The rule was right -- see FramePacer --
    * but a mode that changes itself while you play is a mode nobody can report a
    * bug about, and the first report back was exactly that: "x2 is great, then x3
    * comes on and everything judders". So the multiplier is the player's now, and
    * the arithmetic that used to pick it survives as a SAFETY: a mode quietly
    * falls back to fewer images on any cycle where the extra ones could not be
    * placed, see FramePacer#effectiveMultiplier.
    *
    * <p>X4 ADDED 2026-09-18. Nothing in the chain had to change shape for it --
    * the generator already takes the phase as a number and the pacer already
    * divides the cycle into M slots -- but three things were sized for three
    * images and are now sized for four: the generator's extra-phase resources,
    * the pacer's deadline array and the pacing meter's per-position columns. The
    * end-of-cycle hold converges for any M (its fixed point is C = W/(1 - k/M),
    * so a longer M makes it CHEAPER, not dearer -- see FramePacer#END_HOLD_SHARE),
    * which is why the value measured for x3 is carried over unchanged rather than
    * re-swept.
    *
    * <p>WHERE X4 IS ACTUALLY WORTH IT, and the answer is narrower than x3's: one
    * real frame has to be longer than THREE refresh intervals, i.e. below a
    * quarter of the refresh rate (about 41 fps on a 165 Hz display). Above that
    * the grid hands x4 and x3 the same one image per refresh and the fourth image
    * only costs real frames and latency. The mod says so on the overlay and in
    * the log; it still does not override the switch.
    */
   private ResolutionScalerConfig.FrameGenMode frameGenMode = ResolutionScalerConfig.FrameGenMode.OFF;
   /**
    * The one-line frame counter in the corner. ON by default since 2026-09-06.
    *
    * <p>It is the only overlay that ships on, and the reason is that the F3
    * counter cannot answer the question this mod creates: generated frames never
    * reach it, so a player with x2 running sees the SAME number as before and
    * concludes the feature does nothing. This line is what makes the mod's own
    * work visible -- total, real and generated, and nothing else.
    *
    * <p>Not to be confused with {@link #performanceOverlayEnabled}, which stays
    * OFF: that one is diagnostics -- pacing, GPU spans, accumulator inputs -- and
    * it also gates the per-second log lines.
    */
   private boolean frameGenHudEnabled = true;
   /**
    * Temporal accumulation. Default OFF, and that default is a measured result,
    * not a preference.
    *
    * <p>Measured 2026-08-13 with the diagnostic modes (since removed): mode 2 confirmed
    * sub-pixel jitter does reach the world render (the image visibly vibrates
    * with compensation disabled), and mode 1 -- the temporal pass bypassed --
    * came out visibly SHARPER than the full chain.
    *
    * <p>The reason is architectural rather than a tuning miss. MEASU
    * reconstructs a full-resolution frame first, and only then does the
    * accumulator average those reconstructions. But the scene information above
    * the low-res Nyquist limit exists in the samples as ALIASING; an
    * interpolator maps it to low frequencies whose phase depends on that
    * frame's jitter. Averaging over frames adds the correctly-placed low
    * frequencies coherently and CANCELS the misplaced aliased energy -- along
    * with the detail it encoded. So the result converges to a clean,
    * well-anti-aliased image band-limited to the render resolution: no
    * staircases and no detail, which is exactly what was observed.
    *
    * <p>Averaging reconstructions can therefore never exceed native. Doing that
    * requires accumulating the LOW-RES SAMPLES themselves on the output grid,
    * weighted by each sample's known sub-pixel position, without band-limiting
    * to the render resolution first.
    *
    * <p><b>That rewrite is now done</b>, and as of 2026-08-14 the default is ON.
    * The old default was earned by a measurement and has now been overturned by
    * another one, which is the only thing that should overturn it: in one frozen
    * scene the temporal path measures a lower noise floor than NATIVE (0.057
    * against 0.112), and the magnified crop shows continuous beam edges where
    * the spatial path shows per-quad notching. The spatial path's raw
    * varLaplace is higher (177.7 against 159.2), but that number counts
    * staircases as detail -- which is exactly the artefact the crop shows it
    * has.
    *
    * <p>The trade is real and goes the other way on ENTITIES. Iris does not
    * implement motion vectors for them (IrisShaders/Iris#1446, open since 2022),
    * so mobs, dropped items and particles ghost with any temporal algorithm.
    * That is the cost of this default, it is not fixable here, and it is why the
    * switch stays.
    *
    * <p>Which upsampler runs. TEMPORAL accumulates jittered low-resolution samples
    * across frames and resolves detail the render resolution cannot hold;
    * CLASSIC is the single-frame spatial path (MEASU) and cannot exceed its
    * input, but it also has no history, so it has no ghosting and no dependence
    * on motion vectors a shaderpack may not provide.
    */
   private ResolutionScalerConfig.UpscaleMode upscaleMode = ResolutionScalerConfig.UpscaleMode.TEMPORAL;
   /**
    * TAAU resample kernel shape: {@code 0} = Gaussian, {@code 1} = Lanczos-2,
    * {@code 2} = Catmull-Rom cubic.
    *
    * <p>WAS a knob rather than a decision, on the grounds that the Gaussian's
    * loss was "recoverable with sharpening, not a wall". A measurement on
    * 2026-08-25 ({@code tools/Ratchet.java kernel}) settled it the other way and
    * the default moved to the cubic: with the history length held EQUAL across
    * shapes, detail at a period of 2.4 output pixels -- above the low-res
    * Nyquist, so it exists only because of accumulation -- goes from 0.246 to
    * 0.428 of true contrast. A thin line on flat background keeps 0.514 of its
    * height instead of 0.453, and the ghost trail behind a moving bar gets
    * SHORTER at every lag rather than longer.
    *
    * <p>The two things that used to argue against negative lobes were measured
    * rather than assumed, and neither survived. Ringing: with the anti-ringing
    * clamp that accumulate.fsh already applies, the halo beside a thin line is
    * 0.25 of an 8-bit level -- the same number the Gaussian scores.
    *
    * <p>Cost, stated carefully because it cuts both ways: the WEIGHT gets
    * cheaper -- a cubic is three multiplies and two adds against an
    * {@code exp()}, and far cheaper than Lanczos' two {@code sin()} -- but the
    * anti-ringing clamp is now paid on the default path, and it is a min/max
    * over nine taps and three channels. On the oriented-kernel path, where
    * eighteen weights are evaluated per pixel, the trade is clearly favourable;
    * on the separable path the two roughly cancel. Net effect on "upscale X ms"
    * is expected to be neutral to slightly better and has NOT been measured
    * in-game.
    *
    * <p>What DOES cost something is frame-to-frame wobble on a still camera,
    * 0.70 to 0.81 of an 8-bit level, because a kernel that resolves more detail
    * also resolves more of the single frame's aliasing. That is the honest trade
    * and it is sub-LSB.
    *
    * <p>Lanczos-2 measures within noise of the cubic and is kept only as an A/B
    * control. GAUSSIAN restores the pre-2026-08-25 picture exactly.
    *
    * @see TemporalAccumulator#shapeStrengthScale
    */
   private ResolutionScalerConfig.TaauKernelShape taauKernelShape = ResolutionScalerConfig.TaauKernelShape.CUBIC;
   /**
    * Half-width of the TAAU resample kernel, in OUTPUT pixels. THE constant that
    * decides whether this pass can beat native.
    *
    * <p>The unit is the whole point. Weight a sample by its distance measured in
    * LOW-RES pixels with a support of ~2 and you have an honest reconstruction
    * band-limited to the render resolution -- the same band-limited frame MEASU
    * already produces, so averaging those frames again yields nothing. That was
    * the architectural dead end measured on 2026-08-13.
    *
    * <p>Super-resolution requires the opposite: a kernel NARROW compared to the
    * distance between render-resolution samples, so each frame is a sparse,
    * aliased, hole-ridden estimate that only the accumulation over many jitter
    * phases fills in. FSR2 does exactly this -- {@code ffx_fsr2_upsample.h}
    * multiplies the sample offset by a kernel weight before evaluating Lanczos,
    * and higher values compress the kernel spatially.
    *
    * <p>At 1.0 the kernel spans one output pixel. Lower = sharper and noisier
    * (fewer samples qualify, alpha drops, convergence takes longer). Higher =
    * smoother, and past ~1.4 it starts approaching the honest reconstruction
    * that cannot exceed native. Sweep 0.7 / 1.0 / 1.3 before changing anything
    * else.
    *
    * <p>The shader additionally caps this at {@code 1 / renderScale} output
    * pixels, which is as far as its 4x4 sample window can reach without
    * truncating the kernel on one side. At a 0.75 scale that cap is 1.33 -- past
    * the useful range anyway, so it costs nothing.
    */
   private float taauKernelWidth = 1.13F;
   /**
    * Denominator in the stateless blend {@code alpha = wsum / (wsum + strength)}.
    *
    * <p>Stateless is a hard requirement, not a simplification: FSR2 keeps a
    * per-pixel accumulation counter in the history alpha, and both previous
    * designs here that stored accumulated weight in history destabilised into
    * visible shaking. Every failure in this shader came from a feedback term.
    *
    * <p>The formula self-regulates against the narrow kernel: a pixel no sample
    * landed near gets {@code wsum ~ 0}, hence {@code alpha ~ 0}, hence keeps its
    * history untouched instead of being handed a garbage one-sample estimate.
    *
    * <p>Higher = slower, steadier accumulation (more frames retained, more
    * resolve, more ghosting risk). Lower = more reactive. 4.0 puts a typical
    * pixel near alpha 0.15, i.e. roughly 12 frames of history.
    */
   private float taauAccumStrength = 4.0F;
   /**
    * Neighbourhood clip box width (in standard deviations) when the camera is
    * STILL, and when it is moving at or beyond {@link #taauMotionFullPx}.
    *
    * <p>Wider box = weaker rejection. The previous design recomputed a box from
    * a neighbourhood that itself rides along with the jitter, so a converged
    * history periodically fell outside it and was thrown away -- accumulation
    * could never build up. Relaxing the box while the camera is still fixes that
    * because a still camera means history is already perfectly aligned and the
    * clamp has nothing useful to do.
    *
    * <p>But it must NOT go to zero rejection, which is what an earlier draft of
    * the plan called for. With a still camera Minecraft still animates water,
    * leaves, torches, mobs and particles -- removing the clamp entirely produces
    * trails on exactly those, in the one scenario where the player is best
    * placed to notice. Hence a floor: loose on a still camera, tight in motion.
    *
    * <p>MEASURED 2026-08-14, full clamp strength, kernel width 0.70, one frozen
    * scene: gamma 2.0 -> varLaplace 140.7, gamma 4.0 -> 153.8. Monotone, and 4.0
    * was the old slider ceiling, so the sweep ended at the rail rather than at an
    * optimum -- hence the range below now goes to 8.0 and this default sits at
    * the best measured value rather than at the old guess of 1.5.
    */
   private float taauClampGammaStatic = 4.0F;

   /**
    * Pick {@link #taauClampGammaStatic} from the measured frame rate instead of
    * from the slider. Bands: under 100 fps 1.7, to 150 2.5, to 200 3.5, above
    * 6.0 -- see TemporalAccumulator#adaptiveClampGammaStatic.
    *
    * <p>On by default because the right value genuinely is not a constant: what
    * the box is trading away, the length of a trail behind anything without
    * motion vectors, grows with the SQUARE of the frame time, so one setting
    * cannot be right at both 80 and 300 fps on the same machine.
    */
   private boolean taauAdaptiveHistoryTrust = true;
   /**
    * How much the history is shortened while the camera moves, in percent.
    *
    * <p>The reason a temporal upsampler looks sharp standing still and soft
    * panning is not the clamp: with a still camera the history is re-fetched at
    * its own pixel and Catmull-Rom at a zero offset is the identity, so nothing
    * is lost. In motion every frame re-filters the history at a fractional
    * offset, and the loss compounds once per retained frame. Retaining fewer
    * frames while moving is the direct fix -- see the note above the alpha
    * computation in accumulate.fsh, which works the steady state out.
    *
    * <p>Higher = sharper in motion, at the cost of more of the single frame's
    * aliasing showing while moving. 0 disables the effect entirely.
    */
   private int motionSharpnessPercent = 100;

   private float taauClampGammaMotion = 0.75F;
   /**
    * Screen-space motion, in OUTPUT pixels per frame, at which the clip box
    * reaches its tight {@link #taauClampGammaMotion} value.
    */
   private float taauMotionFullPx = 1.0F;
   /**
    * Stochastic rounding on write. The history target is RGBA8 (this Minecraft's
    * TextureFormat offers no float format -- verified, not assumed), so one LSB
    * is 1/255 and any per-frame increment of {@code alpha * delta} below that
    * rounds to zero. Accumulation then stalls at a level that looks like the
    * algorithm converging early.
    *
    * <p>Adding +/- half an LSB of hash noise before the write is TPDF dithering:
    * it makes the rounding unbiased, so sub-LSB increments survive in
    * expectation. The hash is seeded from this frame's jitter, without which the
    * noise would be a fixed pattern burned into the accumulated image.
    *
    * <p>DEFAULT FLIPPED TO OFF 2026-08-14, on measurement. The reasoning above is
    * sound but described a stall that no longer happens: it was measured in the
    * build whose clip box still capped history at the low-res neighbourhood, and
    * there accumulation really did freeze on the 8-bit grid (dither was worth
    * +25% sharpness). With the widened box and full clamp strength there is no
    * stall left to fix, and the same A/B now runs the other way -- 156.9 without
    * the dither against 153.8 with it, noise floor 0.106 against 0.165 (native
    * measures 0.055). It also cost the ONLY user-visible defect left at that
    * point: the dither is added to the final colour, not just to the stored
    * history, so it reaches the screen at a full +/- 0.5 LSB, re-randomised every
    * frame, and MCAS then sharpens it. That is crawling grain, and it was
    * reported as such before the metric confirmed it.
    *
    * <p>================== AND BACK ON, GATED, 2026-08-21 ==================
    *
    * <p>Both measurements above stand and neither of them saw the failure this
    * fixes, because both were taken in daylight. Reported: at night with no light
    * sources the picture gets softer the longer the history runs. Reproduced and
    * measured on the CPU with tools/Ratchet.java, which runs the accumulate loop
    * exactly as the shader does -- at a mean level of 0.04 with the camera
    * panning 0.11 output pixels per frame, the contrast of a 6-pixel feature
    * falls 0.78 -> 0.36 -> 0.19 -> 0.00 by frame 128. Not softer: GONE, in about
    * a second, with nothing to stop the decay.
    *
    * <p>The mechanism is the rounding, and it is a ratchet rather than a stall --
    * the full account is at the write in accumulate.fsh. What matters here is
    * that it only bites where the per-frame increment is under an LSB, i.e. where
    * the lighting has multiplied the texture down to a couple of levels, so the
    * shader now decides PER PIXEL whether the noise is needed at all. On a bright
    * scene that gate is shut on 79% of pixels and the sharpness metric is
    * unchanged to three digits, which is what preserves the 2026-08-14 result.
    *
    * <p>The noise is also TPDF now, in fact rather than only in this comment: the
    * difference of two independent hashes, triangular over +/- one LSB. The old
    * uniform +/- half an LSB removes the rounding's bias but leaves the error
    * correlated with the signal, and it recovers only 0.68 of that 0.78.
    *
    * <p>RENAMED from {@code taauDitherEnabled} deliberately. The knob means
    * something different now (a gated, self-limiting dither rather than uniform
    * noise everywhere), and the rename is what lets an existing config pick up
    * the new default instead of carrying a stored {@code false} that was the old
    * default and not anyone's decision -- there has never been a UI for it.
    */
   private boolean taauSubLsbDither = true;
   /**
    * Carry the eight-bit write's quantisation residual in the history's alpha and
    * add it back on the next frame, INSTEAD of dithering.
    *
    * <p>Both fix the same defect -- round-to-nearest deletes a per-frame
    * increment smaller than one level, so the coherent blur of the history
    * resample lands while the incoherent repair never does, and a dark scene
    * decays to flat (tools/Ratchet.java: MTF 0.78 -> 0.00 in about a second).
    * The dither fixes it by making the rounding error unbiased AT THE COST OF
    * NOISE. Error feedback fixes it by not throwing the error away at all, which
    * costs nothing and adds nothing.
    *
    * <p>The residual is a feedback term, which this shader has three separate
    * scars from. It is allowed here because it is bounded to half a level, is
    * reset wherever history is, and -- the part that matters -- feeds no
    * decision: no clamp, no alpha, no clip box reads it. See the write in
    * accumulate.fsh.
    *
    * <p>On by default, and it TAKES PRECEDENCE over {@link #taauSubLsbDither}:
    * running both would pay the dither's noise to remove a bias that is already
    * gone. Turn this off to get the dither back for an A/B.
    */
   private boolean taauErrorFeedback = true;
   /**
    * Anisotropic filtering requested on the block atlas, as a sample count
    * (1 = off). Sits alongside {@link #taauMipBias} because the two are halves of
    * one trade -- see MipBias#apply for why the bias is what makes this worth
    * having, and for the atlas-bleed risk that is why it ships off.
    */
   private int textureAnisotropy = 1;
   /**
    * Throw history away where the previous frame's depth says this pixel's
    * surface was hidden behind something.
    *
    * <p>This is the question a temporal upsampler is built around, and until
    * 2026-08-23 this one could not ask it -- the previous depth buffer was
    * overwritten in place every frame. GeometryHistory keeps a low-res copy, so
    * the test is now a subtraction rather than a guess. FSR2 gives it a whole
    * pass ({@code depth clip}) and has to RECONSTRUCT the previous depth by
    * scattering, because it does not keep one.
    *
    * <p>What it buys: the smeared halo that trails the edge of anything near
    * while the camera pans. What the clip box was doing about it before was
    * guessing from colour alone, which is also how it kept mistaking thin
    * resolved detail for stale history.
    */
   private boolean taauDisocclusion = true;
   /**
    * Splat real screen-space motion vectors for entities (A1), instead of
    * reprojecting them as if they were the wall behind them.
    *
    * <p>THE LARGEST STRUCTURAL GAP THIS UPSCALER HAD, and the one neither
    * competing Minecraft upscaler has closed -- the Upscaled mod, which drives
    * real DLSS and FSR 3.1.4, states the same limitation in its own
    * documentation: "moving entities, particles, and animated surfaces
    * therefore do not yet have their own motion vectors and may show ghosting
    * or instability". The reason both are stuck is that Minecraft never hands
    * the renderer a velocity buffer.
    *
    * <p>What makes it solvable here anyway is that the game gives the answer
    * away on the CPU: every entity carries its previous position, so its
    * screen-space motion is two projections and a subtraction. See
    * EntityVelocity for how that becomes a low-res field without atomics, MRT
    * or a vertex buffer.
    *
    * <p>On by default. Off returns the previous behaviour exactly -- the field
    * is not built, no pass runs, and the accumulator's Entity.x is 0.
    */
   private boolean taauEntityMotion = true;
   /**
    * Strength of the previous-frame luma comparison -- FSR 3.1's shading-change
    * detection -- in percent. 0 switches it off.
    *
    * <p>The reactive rejection already in this shader compares HISTORY against
    * the neighbourhood, and history is an average: after an abrupt change it
    * only disagrees by the part of the jump it has absorbed so far, so the term
    * ramps over several frames. The previous FRAME shows the whole jump at once.
    * Same decision, five to ten times sooner, which is the difference between a
    * trail behind a torch flicker or a wave and none.
    *
    * <p>Aimed squarely at what Minecraft has and Iris gives no motion vectors
    * for: water, lava, fire, portals, torch flicker, animated blocks.
    *
    * <p>Measured in the neighbourhood's own standard deviations, not in absolute
    * luma -- see the note in accumulate.fsh for why an absolute threshold would
    * fire on every textured wall the moment the camera moved, and would take
    * super-resolution with it.
    */
   private int taauShadingChangePercent = 50;
   /**
    * Visit the same jitter points in NEAREST-NEIGHBOUR order instead of the
    * natural Halton one. See {@link TemporalJitter} for the whole argument and
    * the numbers.
    *
    * <p>ON BY DEFAULT SINCE 2026-09-03, and the report that forced it is worth
    * keeping: on a SECOND launcher, with a fresh config, the overlay read
    * "natural" at over 300 fps -- far above the ~151 fps crossover where the walk
    * is supposed to switch on. Nothing was wrong with the crossover. This flag
    * shipped OFF as an A/B toggle, its UI was removed in the 2026-08-30 cleanup,
    * and the rate gate is downstream of it -- so on any config the player had not
    * hand-edited, the walk could never run at any frame rate, and there was no
    * longer a switch to find. The one machine where it did work was the one
    * config that still had a hand-set true in it.
    *
    * <p>The default is safe now for the reason the toggle existed to establish:
    * {@link TemporalJitter#orderForRate} keeps the walk off below the crossover,
    * which is where its cost was measured, and the overlay prints which order ran
    * so the claim stays falsifiable from inside the game.
    *
    * <p>AND OFF BELOW A RENDER SCALE, added 2026-09-20 after the overlay made a
    * second hole visible. The crossover above is about whether the accumulator
    * can CANCEL the walk's residual; it says nothing about how big that residual
    * is on screen, and the same sub-pixel bias is drawn two and a half times
    * larger at a scale of 0.45 than at 0.8. Reported as the sky swaying on the
    * Performance and Balance presets and not on Quality, with the overlay reading
    * "smooth, 100%" and the sway gone the moment the order was switched to
    * natural. See {@code TemporalJitter#ORDER_MAX_OUTPUT_SWING}.
    *
    * <p>AND NOT "OFF" ANY MORE, 2026-09-20 (second report). Falling back to the
    * natural order below that scale brought the smear back -- 936p at 200 fps,
    * with the overlay reading "natural 100%". Below the scale the walk is now
    * rebuilt with a leash on its crawl rather than abandoned; see
    * {@code TemporalJitter#CRAWL_BUDGET}. The setting still means the same thing,
    * and the overlay now names which of the three orders ran.
    *
    * <p>Short version: cutting the jitter AMPLITUDE shrinks the point set's
    * spread (where super-resolution comes from) and the step between
    * consecutive frames (what a shaderpack's own temporal passes react to) at
    * the same time. Reordering shrinks only the second: mean step to 43%,
    * spread untouched, measured cost in fine MTF 0.427 against 0.428. That is
    * why the amplitude is no longer a setting -- it was a measuring instrument
    * that could only buy stability by paying for it twice, and the rate-driven
    * rule in {@link TemporalJitter#rateScale} covers the case it was aimed at.
    */
   private boolean taauSmoothJitterOrder = true;
   /**
    * Reactivity given to pixels whose COVERAGE keeps flickering -- the depth
    * under them changes from frame to frame while nothing is moving. Percent,
    * 0 = off.
    *
    * <p>Built 2026-08-28 for one measured complaint: distant leaves came out of
    * the accumulator denser and flatter than at native, their gaps filled in.
    * Two candidate causes were ruled out by measurement before this was written
    * -- the mip bias moves that scene by 2.8%, and rendering at scale 1.0 is if
    * anything slightly worse -- while setting the jitter amplitude to zero
    * restored the pattern completely. That points at the alpha test: coverage is
    * a hard in/out decision per low-res sample, the jitter moves the sample
    * every frame, and the history averages leaf against gap.
    *
    * <p>Ships OFF, because it is a trade rather than a fix and the trade has to
    * be swept: an ordinary block silhouette flickers under jitter too, and there
    * that average IS the anti-aliasing. See the coverage block in accumulate.fsh.
    */
   private int taauCoverageReactivePercent = 0;
   /**
    * Run the classic path's FXAA on the TEMPORAL path too. Off by default.
    *
    * <p>Exists because the accumulator's anti-aliasing is made of sub-pixel
    * phases and it only gets as many as the history is long -- about four
    * frames at 60 fps, where the jitter amplitude also has to be cut. Measured
    * on one scene at 60 fps: the temporal path scores jagged 30.2 against the
    * classic path's 12.5 while being 2.7x crisper, so what is missing there is
    * anti-aliasing and not sharpness.
    *
    * <p>Uses the same strength slider as the classic path, so above 120% it is
    * two passes here as well, and costs that path's two full-resolution targets
    * (~30 MB at 1440p) plus one or two full-screen passes.
    */
   private boolean temporalFxaa = false;
   /**
    * Fraction of the neighbourhood clip applied per frame while the camera is
    * still. THE SHIMMER KNOB, and it addresses a mechanism rather than a taste.
    *
    * <p>The clip box is derived from the low-res samples, which move with the
    * jitter, so the box lands somewhere slightly different every frame. Hard
    * projection onto its surface makes the output track that moving boundary
    * regardless of the blend factor -- which is why the shimmer was invariant to
    * kernel width, to the dither and to the box width, and why zeroing the
    * jitter was the one thing that stopped it dead.
    *
    * <p>Applying only part of the clip each frame turns the snap into an
    * exponential approach: per-frame excursion scales with this value, while
    * genuinely stale history is still rejected over a few frames.
    *
    * <p>Lower = steadier, at the cost of slower rejection of animated content
    * (water, leaves, torches, mobs) with a still camera. 0 removes rejection at
    * rest entirely and will trail those. Full strength always returns once the
    * camera moves, since that is where reprojection error actually lives.
    *
    * <p>DEFAULT FLIPPED TO 1.0 (soft clamp effectively off) 2026-08-14. Measured
    * across one frozen scene at gamma 3.0: floor 0.25 gave varLaplace 144.0 and
    * noise floor 0.277, floor 1.00 gave 157.8 and 0.171 -- full strength is
    * better on BOTH axes at once, and it neither shimmers nor trails. Floor 0.0
    * was tested too and is the worst of the three: sharpest raw number (165.7)
    * but a 0.451 noise floor and long smears behind a turning camera, because
    * nothing rejects stale history any more.
    *
    * <p>DISCREPANCY RESOLVED 2026-08-20, and this value is now DERIVED whenever
    * {@link #taauAdaptiveHistoryTrust} is on. The 2026-08-14 measurements were
    * taken with a wide box (gamma 3.0-4.0), and a wide box hardly ever clips --
    * a hard clamp that does not fire cannot track the jitter, which is why the
    * shimmer appeared to be gone. Narrowing the box to 1.7 sigma below 100 fps
    * (the adaptive trust, added 2026-08-17) re-armed the mechanism and the
    * shaking came back below ~60 fps. See
    * {@link neoggtu.resolutionscaler.render.TemporalAccumulator#adaptiveClampFloor}
    * for the full account and the one rule that replaces both knobs.
    *
    * <p>This field is still what the shader gets when the adaptive trust is OFF,
    * so a manual sweep measures exactly what it sets.
    */
   private float taauClampFloor = 1.0F;
   /**
    * Extra negative mip bias, on top of the {@code log2(renderScale)} that only
    * restores the texel density the lower render resolution took away.
    *
    * <p>Texture detail is a large share of the high-frequency content the
    * accumulator is there to resolve, and without a negative bias the sampler
    * hands it a pre-blurred mip that no amount of accumulation can undo. FSR2
    * and DLSS both recommend a full -1.0.
    *
    * <p>Was a private constant at -0.2, chosen because -0.5 shimmered when it
    * was tried on 2026-08-12. That verdict was measured when the temporal path
    * could not resolve anything (three separate defects, all found and fixed on
    * 2026-08-14), and unresolvable high frequency is precisely what reads as
    * shimmer -- so it never applied to the accumulator that exists now.
    *
    * <p>RAISED TO -0.75 ON 2026-08-20, on the reported symptom "distant textures
    * are mushy at the balanced preset" and on arithmetic rather than taste. The
    * affordable bias is set by how many samples land on one output pixel: the
    * accumulation gathers roughly 1/alpha frames, each contributing scale^2
    * samples per output pixel, so the effective sampling density is 1/alpha
    * times a single frame's and the extra stop it supports is about
    * -0.5*log2(1/alpha) -- near -1.6 at 120 fps, -1.1 at 60, -0.7 at 40. FSR2
    * and DLSS both settle on -1.0 flat. -0.2 was leaving most of that on the
    * table, and it is the whole of what makes texture read as detail rather
    * than mush.
    *
    * <p>It is a UI SLIDER now ("texture sharpness", 0..150% mapping to 0..-1.5),
    * because this is the one knob whose right value is a taste call between
    * mush and sparkle, and because MipBias.apply re-uploads whenever the value
    * changes -- so the slider is a live A/B with no restart.
    */
   private float taauMipBias = -0.75F;
   /**
    * Scales BOTH of MCAS's suppression terms, spanning MCAS and RCAS on the one
    * axis that separates them.
    *
    * <p>MCAS is RCAS's anti-overshoot clamp (kept verbatim) plus two extra
    * gains that cut sharpening on clean block edges and on busy foliage. Those
    * thresholds were tuned against the RAW SPATIAL upscale, where the input
    * genuinely had nothing recoverable at those places. On an accumulated image
    * the same neighbourhoods do carry resolved detail, so the same guards now
    * throw away work the temporal pass just did.
    *
    * <p>1.0 = MCAS exactly as tuned. 0.0 = both guards off, i.e. RCAS's plain
    * contrast-adaptive sharpen with its overshoot clamp. Sweeping this measures
    * the swap instead of assuming it, and needs no second shader.
    */
   private float sharpenSuppression = 1.0F;
   /**
    * Width, in OUTPUT pixels, of the transition MEASU writes at an edge it has
    * classified. THE CLASSIC PATH'S ANTI-ALIASING KNOB.
    *
    * <p>1.0 is the analytically correct value: an output pixel straddling a step
    * edge covers exactly one pixel's worth of both sides, so a band-limited step
    * is a ramp one output pixel wide. The old hardcoded constant worked out to
    * about 0.32 of an output pixel at a 0.75 render scale -- still a step as far
    * as the output grid is concerned, which is why the classic path looked like
    * it had no anti-aliasing at all: it did not have any.
    *
    * <p>Lower = crisper and more aliased, up to the old behaviour near 0.3.
    * Higher than ~1.3 starts blurring past the pixel footprint. This affects the
    * temporal path too, but only through its fallback (first frame, off-screen
    * reprojection), so measure it on the classic path.
    */
   private float measuEdgeAaPixels = 1.0F;
   /**
    * How hard the classic path's FXAA works, as a percentage of the preset's own
    * tuning. See {@link #getFxaaTuning()}.
    */
   private int fxaaStrengthPercent = 167;
   /**
    * Denoise: how wide a contrast the sharpener refuses to amplify, as a
    * percentage of 0.06 luma (about 8 LSB). See {@link #getSharpenDeadZone()} and
    * the dead-zone note in mcas.fsh.
    *
    * <p>Aimed at one specific, measured artifact: a contrast-adaptive sharpen
    * peaks at 4x gain on FLAT areas, so the source's sky dither and the 8-bit
    * history's rounding arrive as visible speckle on smooth surfaces and on
    * distant terrain. It is not a general-purpose denoiser and deliberately does
    * not touch anything with real contrast.
    */
   private int denoisePercent = 100;
   /**
    * Strength of the pass that removes the SHADERPACK's sampling noise --
    * reflections, soft shadows, volumetric light, ambient occlusion -- from the
    * low-res world colour before anything else touches it. A different thing from
    * {@link #denoisePercent}, which stops OUR OWN sharpener from amplifying OUR
    * OWN eight-bit rounding; this one is aimed at noise the mod did not make and
    * runs three passes earlier. See denoise.fsh.
    *
    * <p>ONLY ACTIVE WITH A SHADERPACK LOADED, and that is not a convenience: a
    * vanilla frame has no stochastic sampling in it at all, so every pixel the
    * filter touched there would be texture it had no business touching. See
    * {@link #getShaderNoiseStrength()}.
    *
    * <p>What the number means is the width of the contrast gate, not an amount of
    * blur: fluctuation below it is averaged away, everything above it is left
    * exactly as it was. That ceiling is deliberate and is the whole safety
    * argument -- above it live the block texture and, on the temporal path, the
    * aliasing that carries sub-Nyquist detail, and widening the gate past texture
    * contrast would hand back the super-resolution this mod exists to produce.
    *
    * <p>DEFAULT DROPPED TO 0 AND THE GATE HALVED 2026-08-21, on measurement and
    * on a report that distant sea lost its anti-aliasing with any shaderpack.
    * The gate is a ceiling on CONTRAST, and low-contrast content is not only
    * noise: a distant wave field sits at a few percent contrast, and 40 was
    * taking 29% of its coarse detail and 34% of its fine detail with it -- the
    * numbers, and why the loss reads as staircases rather than as blur, are in
    * denoise.fsh. It costs nothing measurable on ordinary texture, which is
    * exactly why the first draft looked safe.
    *
    * <p>So it ships off. Someone bothered by a pack's reflection noise can raise
    * it, and the useful window is narrow and worth stating: around 40 the filter
    * is free on detail and removes only fluctuation of a level or two, while the
    * top of the range is where it starts eating the sea again.
    */
   private int shaderNoisePercent = 0;
   /**
    * The same filter, but for pixels with NO GEOMETRY IN THEM -- the sky, and
    * everything a shaderpack draws over it: clouds, atmospheric scattering, god
    * rays, volumetric fog against the horizon.
    *
    * <p>=====================================================================
    * WHY THIS IS A SECOND KNOB AND NOT A HIGHER SETTING OF THE FIRST ONE
    * =====================================================================
    *
    * <p>{@link #shaderNoisePercent} ships at 0 for a measured reason: its gate is
    * a ceiling on CONTRAST, and low-contrast content is not only noise. A distant
    * wave field sits at a few percent contrast, and 40 % was taking 29 % of its
    * coarse detail and 34 % of its fine detail with it (tools/Ratchet.java, the
    * numbers are in denoise.fsh). That argument is about GEOMETRY: the sea, a
    * far hillside, a leaf canopy -- content the accumulator is there to resolve.
    *
    * <p>At depth 1.0 there is no geometry by construction. Nothing was rendered
    * there, so there is no texture to protect, no sub-Nyquist aliasing carrying
    * detail, and no silhouette the accumulator could resolve. Everything
    * high-frequency in that region came from a pack's stochastic sampling, and it
    * is exactly what was reported on 2026-09-18: "with Solas, Complementary,
    * Photon the fog and clouds go very grainy and pixelated".
    *
    * <p>WHY THE PACKS CANNOT FIX IT THEMSELVES HERE, which is what makes this our
    * job: those effects are dithered on the assumption that the pack's own TAA
    * will average them out, and this mod switches that TAA off
    * ({@link #disableShaderAntiAliasing}) because it re-blends the frame the
    * accumulator just resolved. Turning it back on does remove the grain --
    * confirmed in game -- at the price of the super-resolution. So the mod has to
    * do that one job itself, and the honest place to do it is where it provably
    * costs nothing.
    *
    * <p>OUR OWN accumulator cannot do it either, and that is worth stating so the
    * next person does not try: fog and cloud pixels take their motion vector from
    * the DEPTH under them, which belongs to whatever geometry is behind the fog,
    * not to the fog. The history is fetched from the wrong place, the clip box
    * rejects it -- tightly, because in motion the box is deliberately narrow --
    * and the noise never converges, however many frames pass.
    *
    * <p>ON by default, and a NEW KEY on purpose: an existing config has no entry
    * for it and therefore picks the default up, which a raised default on the old
    * key would not do -- every config out there stores its shipped 0.
    *
    * <p>Only active with a shaderpack loaded, for the same reason as its sibling:
    * a vanilla sky has no stochastic sampling in it at all.
    */
   private int skyNoisePercent = 60;
   /**
    * How hard to protect STRUCTURED content from the sky denoiser's wide gate.
    *
    * <p>=====================================================================
    * ONE KNOB WAS DOING TWO JOBS, BECAUSE DISTANT HORIZONS IS "SKY" TO US
    * =====================================================================
    *
    * <p>{@link #skyNoisePercent} rests on "at depth 1.0 nothing was rendered".
    * That is true of the vanilla sky and false of Distant Horizons: DH renders
    * into its own colour and depth targets and composites COLOUR ONLY into
    * Minecraft's frame -- read in DH 3.3.0's own fade shader, which writes
    * fragColor and never touches depth, and whose "isGround" test reads
    * Minecraft's far depth as "nothing drawn".
    *
    * <p>So every LOD pixel passes the sky test and was getting a colour gate
    * fifteen times wider than geometry gets (0.02 + 0.30*level against
    * 0.002 + 0.05*level). A thirteen-tap bilateral at that width over terrain is
    * a blur, not a denoiser, and that is exactly the 2026-09-20 report: the grain
    * went away and the LODs went soft with it.
    *
    * <p>Depth cannot separate the two -- both are exactly 1.0 -- so STRUCTURE
    * does. Stochastic fog and cloud grain run a few percent of the local level; a
    * grass/stone/water boundary runs tens of percent. The gate is ramped back
    * toward the geometry one as the local relative range grows.
    *
    * <p>A SLIDER RATHER THAN A CONSTANT, and that is the point of it: where the
    * fog stops and the hillside starts depends on the pack and on the view
    * distance, so this is the balance the player asked to be able to find. 0
    * restores the previous behaviour exactly -- grain gone, LODs soft; 100
    * protects every structured pixel and leaves the wide gate only for flat
    * grainy fog.
    *
    * <p>Costs nothing when the sky denoiser is off, and nothing outside the sky
    * region in any case.
    */
   private int skyDetailGuardPercent = 60;
   /**
    * Show the GPU time of the world render and of the upscale chain next to the
    * frame counter, plus what the frame is actually waiting on.
    *
    * <p>BACK ON THE SCREEN 2026-09-23, asked for by the player who noticed it was
    * gone: the release screen had hidden it, and "the stats overlay from the
    * previous versions is missing" is exactly the question it exists to answer.
    * The paragraph below is kept as the record of why it was hidden.
    *
    * <p>JSON-ONLY FROM 2026-09-20, for the release. It is an instrument, and the
    * release screen keeps no instruments -- same cleanup as the diagnostic modes,
    * which are gone entirely. The field stays, and everything behind it still
    * works, so a support question can be answered by one line in the config file
    * instead of by a special build: it is also the only place the resolved jitter
    * order and render resolution are printed, which is what makes those rules
    * checkable at all. Everything it drives -- the GPU timer, the pipeline probe,
    * the pacing counters -- reads this once per frame and does nothing when false.
    *
    * <p>Kept as a normal option rather than hidden because the question it
    * answers is the one players ask first -- "I turned upscaling on and got
    * nothing" -- and the answer is usually that the frame was never bound by the
    * part an upscaler shrinks. See FrameGenHud#renderTimings.
    */
   private boolean performanceOverlayEnabled = false;
   /**
    * Let frame generation switch itself off when the renderer already fills the
    * display without it. JSON-only, OFF by default.
    *
    * <p>The situation it describes is real, if milder than it was: a machine
    * that already renders faster than the monitor refreshes spends the whole
    * generation pass on frames that are overwritten before they are scanned out,
    * and pays half a frame of latency for them.
    *
    * <p>It defaults to off, because a switch that silently disables the feature
    * the player just enabled is worse than the waste it prevents. With this off
    * the pacer still measures and still says so once in the log.
    *
    * <p>IGNORED while {@link #frameGenLockToRefresh} is on: a machine faster than
    * the refresh rate is the one the grid can lock, so that is where generation
    * is worth the most, not the least.
    */
   private boolean frameGenAutoDisable = false;
   /**
    * Pace the generation cycle onto the monitor's refresh grid: real frames at
    * exactly half the refresh rate, one synthetic frame between each pair, one
    * image on the display every refresh.
    *
    * <p>It only engages where it can be honoured -- when one real frame costs
    * less than two refresh intervals. Below that the pacer parks nothing and
    * behaves exactly as it does with this off. The full derivation, including
    * why the same idea failed before the mid-frame present existed, is in
    * FramePacer.
    *
    * <p>ON by default, and the F3 counter dropping to half the refresh rate is
    * the mode working, not a regression: every refresh still receives a fresh
    * image, and the GPU renders half as often to do it.
    */
   private boolean frameGenLockToRefresh = true;
   /**
    * Spend the pacer's wait AFTER the present instead of before it, so it stops
    * sitting inside the input-to-photon path. ON by default.
    *
    * <p>The wait is dead time either way, and what the grid controls is the
    * SPACING of the presents rather than their absolute phase -- so the same
    * pacing comes out if the frame presents as soon as it is done and the wait
    * follows. It then lands between one present and the NEXT frame's input poll,
    * which is idle time rather than lag. Same idea as Reflex and Anti-Lag, and
    * it needs no new hook because the end of the present already is the last
    * thing in the frame.
    *
    * <p>What it costs is stated with it: with nothing left in front of the
    * present, frame-time variation reaches the display instead of being absorbed
    * by the wait. So the wait is split and a small guard stays in front -- see
    * FramePacer#LATENCY_GUARD_NANOS -- and the saving is the parked time minus
    * that guard. OFF restores the pre-5.0.0 ordering exactly, which is what
    * makes this an A/B rather than a claim.
    */
   private boolean frameGenLowLatency = true;
   /**
    * Below the refresh grid, hold the render thread to within one render pass
    * of the GPU while frame generation runs -- see FrameThrottle for why the
    * images otherwise reach the screen back to back whatever the pacing says.
    *
    * <p>JSON-ONLY, by the same rule the performance overlay follows: it is not
    * a question a player can answer from the picture. It exists as the
    * A/B control for the in-game acceptance of 2026-09-25, and as a way out if
    * some driver turns out to handle sync objects badly -- both of which are
    * reasons to be able to switch it off without a rebuild, and neither of
    * which is a reason to put it on the screen.
    */
   private boolean frameGenQueueLimit = true;
   /**
    * Below the refresh grid, place each mid image at the render pass boundary
    * that the GPU's own clock, read one cycle back, puts nearest its share of
    * the cycle -- see PassTimeline. Off falls back to the CPU-side estimate in
    * FramePacer#isMidDueOnTimeline.
    *
    * <p>JSON-ONLY for the same two reasons as {@link #frameGenQueueLimit}: it is
    * the A/B control of the in-game acceptance of 2026-09-26, and the way out
    * if some driver reports timestamps it should not.
    */
   private boolean frameGenGpuTimeline = true;
   /**
    * Show the mid images from a thread and GL context of their own, so the GPU
    * puts them on screen in the middle of the frame's work -- see
    * AsyncPresenter. Windows only; off, or anywhere it cannot start, the render
    * thread shows them as before.
    *
    * <p>JSON-ONLY: the A/B control of the 2026-09-26 acceptance and the way
    * out if a driver mishandles a second context on the game's window.
    */
   private boolean frameGenAsyncPresent = true;
   /**
    * Let AUTO pick fewer generated frames when the shaderpack holds the video
    * card in one long pass the images cannot get through -- see
    * AsyncPresenter#PROBE_BINS. On by default: it changes nothing on packs
    * without such a pass.
    */
   private boolean frameGenAvoidHeavyPass = true;
   /**
    * WHAT the generated frames are. QUALITY: motion-compensated, from the world
    * snapshot, depth and motion vectors (FrameGenerator#generate). SIMPLE: both
    * finished frames turned to the image's camera orientation and blended --
    * one colour copy per real frame and two small passes per image, so it costs
    * next to nothing; camera turns are smoothed, walking and mobs are not (see
    * frameblend.fsh). Asked for on 2026-09-28. Both use the same pacing and
    * presentation.
    */
   private FrameGenQuality frameGenQuality = FrameGenQuality.QUALITY;
   /**
    * Move the first-person hand in the synthetic frames by the pose Minecraft
    * gave it -- see HandMotion. JSON-ONLY: the A/B of the 2026-09-26 acceptance,
    * and the way back to a hand taken straight from the real frame.
    */
   private boolean frameGenSmoothHand = true;
   /**
    * Build the synthetic frame from a camera partway between the two real ones
    * and solve for what it sees (framegen.fsh "THE CAMERA OF THE SYNTHETIC
    * INSTANT", 2026-09-27); false is the straight-line warp and the 0.25 motion
    * limit it had before. JSON-ONLY: the A/B for the edge fix.
    */
   private boolean frameGenCameraSolve = true;
   /**
    * Keep the TAAU history in GL_RGB10_A2 instead of RGBA8 (2026-09-27): the
    * same 32 bits per pixel, a quantisation step four times finer, written with
    * the gated dither at 1/1023 because two bits of alpha cannot hold the
    * error-feedback residual. tools/Ratchet.java bits10 has the measurement.
    * JSON-ONLY: the A/B, and the way back to the eight-bit history (where
    * {@link #taauErrorFeedback} applies again).
    */
   private boolean taauHistory10Bit = true;
   /**
    * Classic path: run FXAA on the LOW-RES image before MEASU instead of on the
    * upscaled one after it (2026-09-27). FSR 1's own contract -- EASU expects
    * anti-aliased input -- and at input resolution a staircase step is one pixel,
    * so one pass does what took two after the upscale, on s^2 of the pixels.
    * JSON-ONLY: the A/B against the old order.
    */
   private boolean classicFxaaBeforeUpscale = true;
   /**
    * Force the loaded shaderpack's own anti-aliasing off.
    *
    * <p>Pack-side AA runs AFTER this mod's upscale and undoes it. A pack TAA
    * re-blends the frame this accumulator just resolved; a pack FXAA is a
    * low-pass filter over exactly the high-frequency detail the accumulation
    * spent frames recovering.
    *
    * <p>Only boolean options can be forced (see ShaderProfileSync). A pack that
    * exposes AA as an enum has to be switched manually, and the log names every
    * option that was touched so that case is visible rather than assumed.
    */
   private boolean disableShaderAntiAliasing = true;
   /**
    * Match the loaded shaderpack's own quality profile to the preset (QUALITY ->
    * the pack's HIGH, BALANCED -> MEDIUM, PERFORMANCE -> LOW) -- see
    * ShaderProfileSync#syncPreset.
    *
    * <p>BACK ON THE SCREEN 2026-09-25, and narrower than what it replaces. The
    * release removed "integrate with other mods" on the grounds that nobody
    * turns off a fix they cannot see the reason for. That holds for the DH
    * dither and the jitter fixes, and it does NOT hold here: this one rewrites
    * the pack's own settings file, which a player who tunes their shader by hand
    * sees immediately -- every save of this screen put the profile back over
    * their edits. So it is a player's question after all, and it gets a switch
    * of its own. Distant Horizons is deliberately not behind it: its tier table
    * is a separate decision and is left exactly as it was.
    *
    * <p>ON by default: that is how every report so far was taken, and it is what
    * makes a preset mean the same picture with a pack loaded. The player is told
    * in chat when it acts, with the name of this switch.
    */
   private boolean shaderPresetSync = true;
   /**
    * Per-pack snapshot of the anti-aliasing options as the player had them,
    * taken before this mod first overwrote them, keyed by shaderpack file name.
    *
    * <p>Persisted rather than kept in memory because the thing it protects is
    * the player's own settings file: without it, a restore would have to invent
    * defaults, and a second run would "back up" this mod's own {@code false}.
    */
   private Map<String, Map<String, String>> shaderAaBackup = new HashMap<>();
   private float customRenderScale = ResolutionScalerConfig.Preset.CUSTOM.renderScale();
   private float customSharpness = ResolutionScalerConfig.Preset.CUSTOM.sharpness();
   private String customGpuLabel = null;
   private String customShaderProfile = "MEDIUM";
   private float customMcasEdgeLow = McasTuning.DEFAULT.edgeLow();
   private float customMcasEdgeHigh = McasTuning.DEFAULT.edgeHigh();
   private float customMcasEdgeSuppression = McasTuning.DEFAULT.edgeSuppression();
   private float customMcasNoiseLow = McasTuning.DEFAULT.noiseLow();
   private float customMcasNoiseHigh = McasTuning.DEFAULT.noiseHigh();
   private float customMcasNoiseSuppression = McasTuning.DEFAULT.noiseSuppression();
   private float customFxaaEdgeThreshold = FxaaTuning.DEFAULT.edgeThreshold();
   private float customFxaaSubpixelQuality = FxaaTuning.DEFAULT.subpixelQuality();
   private transient McasTuning customMcasCache;
   private transient FxaaTuning customFxaaCache;

   public static ResolutionScalerConfig get() {
      if (INSTANCE == null) {
         INSTANCE = load();
      }

      return INSTANCE;
   }

   public static ResolutionScalerConfig reload() {
      INSTANCE = load();
      return INSTANCE;
   }

   private static ResolutionScalerConfig load() {
      if (Files.exists(CONFIG_PATH)) {
         ResolutionScalerConfig cfg = null;
         try (Reader reader = Files.newBufferedReader(CONFIG_PATH, StandardCharsets.UTF_8)) {
            cfg = (ResolutionScalerConfig)GSON.fromJson(reader, ResolutionScalerConfig.class);
         } catch (Exception e) {
            LOGGER.error("Не удалось прочитать конфиг, использую значения по умолчанию", e);
         }

         if (cfg != null && (cfg.configVersion == null || cfg.configVersion < CURRENT_CONFIG_VERSION)) {
            return resetFromOlderVersion(cfg);
         }

         if (cfg != null) {
            try {
               cfg.validate();
               cfg.save();
               freshlyCreated = false;
               return cfg;
            } catch (Exception e) {
               LOGGER.error("Не удалось прочитать конфиг, использую значения по умолчанию", e);
            }
         }
      }

      ResolutionScalerConfig cfg = new ResolutionScalerConfig();
      cfg.configVersion = CURRENT_CONFIG_VERSION;
      cfg.save();
      freshlyCreated = true;
      return cfg;
   }

   /**
    * A config written by an older version of the mod: start again from the
    * defaults, exactly as on a first launch -- including sizing them to the
    * video card (HardwareDetector runs on {@link #wasFreshlyCreated()}).
    *
    * <p>WHY A RESET AND NOT A MIGRATION (release 2026-09-30). Every setting has
    * been re-tuned over the versions, and a value a player -- or an earlier
    * default -- left behind is exactly what a report cannot see: "it looks
    * worse after the update" from a config that no longer means what it did.
    * Bumping {@link #CURRENT_CONFIG_VERSION} in a release does this again.
    *
    * <p>WHAT SURVIVES: the shaderpacks' own anti-aliasing settings that this mod
    * switched off. That map is not a setting but the only record of the pack
    * files' original values, and losing it would leave those packs without
    * their anti-aliasing for good. The old file is kept next to the new one.
    */
   private static ResolutionScalerConfig resetFromOlderVersion(ResolutionScalerConfig old) {
      try {
         Files.copy(CONFIG_PATH, CONFIG_PATH.resolveSibling(CONFIG_PATH.getFileName() + ".old"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      } catch (IOException e) {
         LOGGER.warn("Не удалось сохранить копию старого конфига", e);
      }

      ResolutionScalerConfig cfg = new ResolutionScalerConfig();
      cfg.configVersion = CURRENT_CONFIG_VERSION;
      if (old.shaderAaBackup != null) {
         cfg.shaderAaBackup = old.shaderAaBackup;
      }

      cfg.save();
      freshlyCreated = true;
      resetNoticePending = true;
      LOGGER.info(
         "ResolutionScaler: конфиг от прошлой версии мода (версия конфига {}) — настройки сброшены к стандартным, старый файл сохранён как {}.old",
         old.configVersion == null ? "нет" : old.configVersion,
         CONFIG_PATH.getFileName()
      );
      return cfg;
   }

   /** True once, after a reset from an older version, until the player has been told in chat. */
   public static boolean takeResetNotice() {
      boolean pending = resetNoticePending;
      resetNoticePending = false;
      return pending;
   }

   public static boolean wasFreshlyCreated() {
      return freshlyCreated;
   }

   public void save() {
      try {
         Files.createDirectories(CONFIG_PATH.getParent());

         try (Writer writer = Files.newBufferedWriter(CONFIG_PATH, StandardCharsets.UTF_8)) {
            GSON.toJson(this, writer);
         }
      } catch (IOException e) {
         LOGGER.error("Не удалось сохранить конфиг", e);
      }
   }

   private void validate() {
      if (this.preset == null) {
         this.preset = ResolutionScalerConfig.Preset.BALANCED;
      }

      if (this.upscaleMode == null) {
         this.upscaleMode = ResolutionScalerConfig.UpscaleMode.TEMPORAL;
      }

      if (this.frameGenMode == null) {
         this.frameGenMode = ResolutionScalerConfig.FrameGenMode.OFF;
      }

      if (this.colorGrading == null) {
         this.colorGrading = ResolutionScalerConfig.ColorGradingPreset.OFF;
      }

      if (this.frameGenQuality == null) {
         this.frameGenQuality = FrameGenQuality.QUALITY;
      }

      if (this.customShaderProfile == null) {
         this.customShaderProfile = "MEDIUM";
      }

      this.sharpnessPercent = Math.max(0, Math.min(200, this.sharpnessPercent));
      if (this.taauKernelShape == null) {
         this.taauKernelShape = ResolutionScalerConfig.TaauKernelShape.CUBIC;
      }

      // Below ~0.4 output pixels the kernel is narrower than the output grid can
      // ever fill and wsum collapses everywhere; above ~2.0 it is a plain
      // band-limited reconstruction and the pass cannot exceed native by
      // construction. Both ends are failure modes, not tuning.
      this.taauKernelWidth = clampFinite(this.taauKernelWidth, 0.4F, 2.0F, 1.13F);
      this.taauAccumStrength = clampFinite(this.taauAccumStrength, 0.25F, 32.0F, 4.0F);
      this.taauClampGammaStatic = clampFinite(this.taauClampGammaStatic, 0.25F, 8.0F, 4.0F);
      this.taauClampGammaMotion = clampFinite(this.taauClampGammaMotion, 0.25F, 4.0F, 0.75F);
      this.taauMotionFullPx = clampFinite(this.taauMotionFullPx, 0.05F, 16.0F, 1.0F);
      this.taauCoverageReactivePercent = Math.max(0, Math.min(100, this.taauCoverageReactivePercent));
      this.taauMipBias = clampFinite(this.taauMipBias, -1.5F, 0.0F, -0.75F);
      this.sharpenSuppression = clampFinite(this.sharpenSuppression, 0.0F, 1.0F, 1.0F);
      // 1.0, not 0.25: the field's default, the setter's fallback and this one
      // have to agree, or a NaN in the saved config lands the image somewhere
      // the reset arrow can never reproduce -- a silent way to lose a
      // measurement, and the same slip already found once on the sharpen
      // denoise slider.
      this.taauClampFloor = clampFinite(this.taauClampFloor, 0.0F, 1.0F, 1.0F);
      this.measuEdgeAaPixels = clampFinite(this.measuEdgeAaPixels, 0.0F, 2.0F, 1.0F);
      this.fxaaStrengthPercent = Math.max(0, Math.min(200, this.fxaaStrengthPercent));
      this.denoisePercent = Math.max(0, Math.min(100, this.denoisePercent));
      this.shaderNoisePercent = Math.max(0, Math.min(100, this.shaderNoisePercent));
      this.motionSharpnessPercent = Math.max(0, Math.min(100, this.motionSharpnessPercent));
      // 1.0 is a circle (the pre-2026-08-23 kernel). Past ~3 the across-edge
      // width falls below half a low-res pixel, where the kernel stops
      // overlapping the sample grid at all on that axis and wsum collapses --
      // that is a failure mode, not a setting.
      this.textureAnisotropy = Math.max(1, Math.min(16, this.textureAnisotropy));
      this.taauShadingChangePercent = Math.max(0, Math.min(100, this.taauShadingChangePercent));
      // These had no UI before 2026-08-24 and so could only ever hold what the
      // code put there. Now that a slider can reach them, they need the same
      // NaN-and-range guard every other hand-editable float has.
      this.customRenderScale = clampFinite(this.customRenderScale, 0.3F, 1.0F, Preset.CUSTOM.renderScale());
      this.customSharpness = clampFinite(this.customSharpness, 0.0F, 1.5F, Preset.CUSTOM.sharpness());
      this.customMcasEdgeLow = clampFinite(this.customMcasEdgeLow, 0.0F, 1.0F, McasTuning.DEFAULT.edgeLow());
      this.customMcasEdgeHigh = clampFinite(this.customMcasEdgeHigh, 0.0F, 1.0F, McasTuning.DEFAULT.edgeHigh());
      this.customMcasEdgeSuppression = clampFinite(this.customMcasEdgeSuppression, 0.0F, 1.0F, McasTuning.DEFAULT.edgeSuppression());
      this.customMcasNoiseLow = clampFinite(this.customMcasNoiseLow, 0.0F, 0.5F, McasTuning.DEFAULT.noiseLow());
      this.customMcasNoiseHigh = clampFinite(this.customMcasNoiseHigh, 0.0F, 0.5F, McasTuning.DEFAULT.noiseHigh());
      this.customMcasNoiseSuppression = clampFinite(this.customMcasNoiseSuppression, 0.0F, 1.0F, McasTuning.DEFAULT.noiseSuppression());
      this.customFxaaEdgeThreshold = clampFinite(this.customFxaaEdgeThreshold, 0.001F, 0.5F, FxaaTuning.DEFAULT.edgeThreshold());
      this.customFxaaSubpixelQuality = clampFinite(this.customFxaaSubpixelQuality, 0.0F, 1.0F, FxaaTuning.DEFAULT.subpixelQuality());
      this.customMcasCache = null;
      this.customFxaaCache = null;
   }

   /**
    * Clamps a JSON-supplied float, substituting {@code fallback} for NaN. These
    * fields are hand-edited in the config file, and a NaN reaching the UBO
    * poisons every weight in the shader into NaN -- a black or white screen with
    * no error anywhere, since GLSL is not compiled by the build.
    */
   private static float clampFinite(float value, float min, float max, float fallback) {
      if (Float.isNaN(value)) {
         return fallback;
      }

      return Math.max(min, Math.min(max, value));
   }

   public boolean isUpscalingEnabled() {
      return this.upscalingEnabled;
   }

   public void setUpscalingEnabled(boolean upscalingEnabled) {
      this.upscalingEnabled = upscalingEnabled;
   }

   public ResolutionScalerConfig.Preset getPreset() {
      return this.preset;
   }

   public void setPreset(ResolutionScalerConfig.Preset preset) {
      this.preset = preset == null ? ResolutionScalerConfig.Preset.BALANCED : preset;
   }

   /**
    * Render scale for the CURRENT upscale mode, and the only place it is decided.
    * Three terms, applied in this order:
    *
    * <ol>
    *   <li>the preset's own scale -- QUALITY 0.70 (0.75 until 2026-09-03, see the
    *       ladder table on the enum), BALANCED 0.65, PERFORMANCE
    *       0.55, CUSTOM whatever {@link #customRenderScale} holds (0.70 out of
    *       the box);
    *   <li>minus {@link #TEMPORAL_SCALE_BONUS} (0.05) on the TEMPORAL path only,
    *       because that path resolves detail its own input does not contain and
    *       can therefore start from a smaller render and still land ahead. The
    *       classic path gets no discount;
    *   <li>times sqrt(1.2) (about 1.095) on a display SMALLER than 2560x1440 --
    *       see {@link DisplayResolutionDetector#isLowResolution()}. Upscale
    *       artifacts are measured in output pixels, and on a 1080p panel each of
    *       those covers more of the viewer's eye, so the same scale looks worse
    *       there. The exponent is a half because the term is a PIXEL-COUNT budget
    *       of 1.2x, spread over two axes.
    * </ol>
    *
    * <p>The result is clamped to 0.30 .. 1.00. Nothing else in the mod computes a
    * render scale: the jitter sequence length, the mip bias, the kernel width and
    * the clip gamma all read this.
    */
   public float getRenderScale() {
      float base = this.preset == ResolutionScalerConfig.Preset.CUSTOM ? this.customRenderScale : this.preset.renderScale();
      if (this.isTemporalUpscale()) {
         base -= TEMPORAL_SCALE_BONUS;
      }

      if (DisplayResolutionDetector.isLowResolution()) {
         base *= (float)Math.sqrt(1.2F);
      }

      return Math.max(0.3F, Math.min(1.0F, base));
   }

   public float getSharpness() {
      float base = this.preset == ResolutionScalerConfig.Preset.CUSTOM ? this.customSharpness : this.preset.sharpness();
      return Math.max(0.0F, Math.min(1.5F, base * (this.sharpnessPercent / 100.0F)));
   }

   /**
    * Halton sequence length, scaled so it covers the OUTPUT grid rather than a
    * fixed number of frames: one render pixel has to fill {@code 1/scale^2}
    * output pixels, so that many more distinct sub-pixel phases are needed.
    */
   public int getJitterPoints() {
      float scale = this.getRenderScale();
      int points = Math.round(JITTER_POINTS_BASE / (scale * scale));
      return Math.max(JITTER_POINTS_MIN, Math.min(JITTER_POINTS_MAX, points));
   }

   public TaauTuning getTaauTuning() {
      return new TaauTuning(
         this.taauKernelShape.ordinal(),
         this.taauKernelWidth,
         this.taauAccumStrength,
         this.taauClampGammaStatic,
         this.taauClampGammaMotion,
         this.taauMotionFullPx,
         this.taauSubLsbDither,
         this.taauClampFloor,
         this.taauAdaptiveHistoryTrust,
         this.getTaauMotionAccumScale(),
         this.taauErrorFeedback,
         this.taauDisocclusion,
         this.taauShadingChangePercent / 100.0F,
         this.taauEntityMotion,
         this.taauCoverageReactivePercent / 100.0F
      );
   }

   public int getTaauCoverageReactivePercent() {
      return this.taauCoverageReactivePercent;
   }

   public void setTaauCoverageReactivePercent(int percent) {
      this.taauCoverageReactivePercent = Math.max(0, Math.min(100, percent));
   }

   public boolean isTaauDisocclusion() {
      return this.taauDisocclusion;
   }

   public boolean isTaauEntityMotion() {
      return this.taauEntityMotion;
   }

   public void setTaauEntityMotion(boolean value) {
      this.taauEntityMotion = value;
   }

   public void setTaauDisocclusion(boolean taauDisocclusion) {
      this.taauDisocclusion = taauDisocclusion;
   }

   public int getTaauShadingChangePercent() {
      return this.taauShadingChangePercent;
   }

   public void setTaauShadingChangePercent(int percent) {
      this.taauShadingChangePercent = Math.max(0, Math.min(100, percent));
   }

   public boolean isTemporalFxaa() {
      return this.temporalFxaa;
   }

   public void setTemporalFxaa(boolean temporalFxaa) {
      this.temporalFxaa = temporalFxaa;
   }

   public boolean isTaauSmoothJitterOrder() {
      return this.taauSmoothJitterOrder;
   }

   public void setTaauSmoothJitterOrder(boolean smooth) {
      this.taauSmoothJitterOrder = smooth;
   }

   public boolean isTaauErrorFeedback() {
      return this.taauErrorFeedback;
   }

   public void setTaauErrorFeedback(boolean taauErrorFeedback) {
      this.taauErrorFeedback = taauErrorFeedback;
   }

   public int getTextureAnisotropy() {
      return this.textureAnisotropy;
   }

   /**
    * Slider wrapper: the exponent, so the four useful powers of two are four
    * evenly spaced stops instead of sixteen positions of which twelve do nothing.
    */
   public int getTextureAnisotropyStep() {
      return Math.round((float)(Math.log(Math.max(1, this.textureAnisotropy)) / Math.log(2.0)));
   }

   public void setTextureAnisotropyStep(int step) {
      this.textureAnisotropy = 1 << Math.max(0, Math.min(4, step));
   }

   /**
    * Accumulation-strength multiplier at full motion, from the "sharpness in
    * motion" percentage: 0% leaves the history exactly as long while moving
    * (multiplier 1.0), 100% cuts it to a quarter.
    */
   public float getTaauMotionAccumScale() {
      return 1.0F - 0.75F * (this.motionSharpnessPercent / 100.0F);
   }

   public int getMotionSharpnessPercent() {
      return this.motionSharpnessPercent;
   }

   public void setMotionSharpnessPercent(int motionSharpnessPercent) {
      this.motionSharpnessPercent = Math.max(0, Math.min(100, motionSharpnessPercent));
   }

   public boolean isTaauAdaptiveHistoryTrust() {
      return this.taauAdaptiveHistoryTrust;
   }

   public void setTaauAdaptiveHistoryTrust(boolean taauAdaptiveHistoryTrust) {
      this.taauAdaptiveHistoryTrust = taauAdaptiveHistoryTrust;
   }

   public ResolutionScalerConfig.TaauKernelShape getTaauKernelShape() {
      return this.taauKernelShape;
   }

   public void setTaauKernelShape(ResolutionScalerConfig.TaauKernelShape taauKernelShape) {
      this.taauKernelShape = taauKernelShape == null ? ResolutionScalerConfig.TaauKernelShape.CUBIC : taauKernelShape;
   }

   // The sliders below trade in integers because Cloth Config has no float
   // slider. Storing the float and converting at the boundary keeps the config
   // file readable (0.4 .. 2.0, the numbers the shader and its comments use)
   // instead of leaking the UI's scaling factor into it.
   public int getTaauKernelWidthPercent() {
      return Math.round(this.taauKernelWidth * 100.0F);
   }

   public void setTaauKernelWidthPercent(int percent) {
      this.taauKernelWidth = clampFinite(percent / 100.0F, 0.4F, 2.0F, 1.13F);
   }

   public int getTaauAccumStrengthTenths() {
      return Math.round(this.taauAccumStrength * 10.0F);
   }

   public void setTaauAccumStrengthTenths(int tenths) {
      this.taauAccumStrength = clampFinite(tenths / 10.0F, 0.25F, 32.0F, 4.0F);
   }

   public int getTaauClampGammaStaticPercent() {
      return Math.round(this.taauClampGammaStatic * 100.0F);
   }

   public void setTaauClampGammaStaticPercent(int percent) {
      this.taauClampGammaStatic = clampFinite(percent / 100.0F, 0.25F, 8.0F, 4.0F);
   }

   public int getTaauClampGammaMotionPercent() {
      return Math.round(this.taauClampGammaMotion * 100.0F);
   }

   public void setTaauClampGammaMotionPercent(int percent) {
      this.taauClampGammaMotion = clampFinite(percent / 100.0F, 0.25F, 4.0F, 0.75F);
   }

   public int getTaauMotionFullPxTenths() {
      return Math.round(this.taauMotionFullPx * 10.0F);
   }

   public void setTaauMotionFullPxTenths(int tenths) {
      this.taauMotionFullPx = clampFinite(tenths / 10.0F, 0.05F, 16.0F, 1.0F);
   }

   public float getTaauMipBias() {
      return this.taauMipBias;
   }

   /** Slider wrapper: hundredths, negated so the slider reads left-to-right. */
   public int getTaauMipBiasHundredths() {
      return Math.round(-this.taauMipBias * 100.0F);
   }

   public void setTaauMipBiasHundredths(int hundredths) {
      this.taauMipBias = clampFinite(-hundredths / 100.0F, -1.5F, 0.0F, -0.2F);
   }

   public Map<String, String> getShaderAaBackup(String packFileName) {
      return this.shaderAaBackup == null ? null : this.shaderAaBackup.get(packFileName);
   }

   public void putShaderAaBackup(String packFileName, Map<String, String> backup) {
      if (this.shaderAaBackup == null) {
         this.shaderAaBackup = new HashMap<>();
      }

      this.shaderAaBackup.put(packFileName, backup);
   }

   public void removeShaderAaBackup(String packFileName) {
      if (this.shaderAaBackup != null) {
         this.shaderAaBackup.remove(packFileName);
      }
   }

   public boolean isDisableShaderAntiAliasing() {
      return this.disableShaderAntiAliasing;
   }

   public void setDisableShaderAntiAliasing(boolean disableShaderAntiAliasing) {
      this.disableShaderAntiAliasing = disableShaderAntiAliasing;
   }

   public boolean isFrameGenQueueLimit() {
      return this.frameGenQueueLimit;
   }

   public boolean isFrameGenGpuTimeline() {
      return this.frameGenGpuTimeline;
   }

   public boolean isFrameGenAsyncPresent() {
      return this.frameGenAsyncPresent;
   }

   public FrameGenQuality getFrameGenQuality() {
      return this.frameGenQuality == null ? FrameGenQuality.QUALITY : this.frameGenQuality;
   }

   public void setFrameGenQuality(FrameGenQuality frameGenQuality) {
      this.frameGenQuality = frameGenQuality;
   }

   public boolean isFrameGenAvoidHeavyPass() {
      return this.frameGenAvoidHeavyPass;
   }

   public void setFrameGenAvoidHeavyPass(boolean frameGenAvoidHeavyPass) {
      this.frameGenAvoidHeavyPass = frameGenAvoidHeavyPass;
   }

   public boolean isFrameGenSmoothHand() {
      return this.frameGenSmoothHand;
   }

   public boolean isFrameGenCameraSolve() {
      return this.frameGenCameraSolve;
   }

   public boolean isTaauHistory10Bit() {
      return this.taauHistory10Bit;
   }

   public boolean isClassicFxaaBeforeUpscale() {
      return this.classicFxaaBeforeUpscale;
   }

   public boolean isShaderPresetSync() {
      return this.shaderPresetSync;
   }

   public void setShaderPresetSync(boolean shaderPresetSync) {
      this.shaderPresetSync = shaderPresetSync;
   }

   public float getSharpenSuppression() {
      return this.sharpenSuppression;
   }

   /** JSON-only, read once per frame by FsrUpscaler -- live A/B, no rebuild. */
   public float getMeasuEdgeAaPixels() {
      return this.measuEdgeAaPixels;
   }

   public void setMeasuEdgeAaPixels(float measuEdgeAaPixels) {
      this.measuEdgeAaPixels = clampFinite(measuEdgeAaPixels, 0.0F, 2.0F, 1.0F);
   }

   public int getFxaaStrengthPercent() {
      return this.fxaaStrengthPercent;
   }

   public void setFxaaStrengthPercent(int fxaaStrengthPercent) {
      this.fxaaStrengthPercent = Math.max(0, Math.min(200, fxaaStrengthPercent));
   }

   public boolean isFrameGenAutoDisable() {
      return this.frameGenAutoDisable;
   }

   public void setFrameGenAutoDisable(boolean frameGenAutoDisable) {
      this.frameGenAutoDisable = frameGenAutoDisable;
   }

   public boolean isFrameGenLockToRefresh() {
      return this.frameGenLockToRefresh;
   }

   public void setFrameGenLockToRefresh(boolean frameGenLockToRefresh) {
      this.frameGenLockToRefresh = frameGenLockToRefresh;
   }

   public boolean isFrameGenLowLatency() {
      return this.frameGenLowLatency;
   }

   public void setFrameGenLowLatency(boolean frameGenLowLatency) {
      this.frameGenLowLatency = frameGenLowLatency;
   }

   public boolean isPerformanceOverlayEnabled() {
      return this.performanceOverlayEnabled;
   }

   public void setPerformanceOverlayEnabled(boolean performanceOverlayEnabled) {
      this.performanceOverlayEnabled = performanceOverlayEnabled;
   }

   public int getDenoisePercent() {
      return this.denoisePercent;
   }

   public void setDenoisePercent(int denoisePercent) {
      this.denoisePercent = Math.max(0, Math.min(100, denoisePercent));
   }

   public int getSharpenSuppressionPercent() {
      return Math.round(this.sharpenSuppression * 100.0F);
   }

   public void setSharpenSuppressionPercent(int percent) {
      this.sharpenSuppression = clampFinite(percent / 100.0F, 0.0F, 1.0F, 1.0F);
   }

   /**
    * The extra mip bias as a UI percentage: 0% = none, 150% = -1.5 stops. Stored
    * as the negative bias itself so the JSON stays readable as what it does.
    */
   public int getTextureSharpnessPercent() {
      return Math.round(-this.taauMipBias * 100.0F);
   }

   public void setTextureSharpnessPercent(int percent) {
      this.taauMipBias = clampFinite(-Math.max(0, Math.min(150, percent)) / 100.0F, -1.5F, 0.0F, -0.75F);
   }

   public int getTaauClampFloorPercent() {
      return Math.round(this.taauClampFloor * 100.0F);
   }

   public void setTaauClampFloorPercent(int percent) {
      this.taauClampFloor = clampFinite(percent / 100.0F, 0.0F, 1.0F, 1.0F);
   }

   public boolean isTaauSubLsbDither() {
      return this.taauSubLsbDither;
   }

   public void setTaauSubLsbDither(boolean taauSubLsbDither) {
      this.taauSubLsbDither = taauSubLsbDither;
   }

   public float getCustomRenderScale() {
      return this.customRenderScale;
   }

   public void setCustomRenderScale(float customRenderScale) {
      this.customRenderScale = customRenderScale;
   }

   public float getCustomSharpness() {
      return this.customSharpness;
   }

   public void setCustomSharpness(float customSharpness) {
      this.customSharpness = customSharpness;
   }

   // ===================== UI WRAPPERS FOR THE CUSTOM PRESET =================
   // Everything below only takes effect while the preset is CUSTOM -- the other
   // three read their numbers off the enum. That is worth knowing before sliding
   // any of them and finding nothing happens.

   /** Render scale in percent. The temporal path renders 5 points BELOW this. */
   public int getCustomRenderScalePercent() {
      return Math.round(this.customRenderScale * 100.0F);
   }

   public void setCustomRenderScalePercent(int percent) {
      this.customRenderScale = clampFinite(Math.max(30, Math.min(100, percent)) / 100.0F, 0.3F, 1.0F, 0.7F);
   }

   /** Preset sharpness in percent; the "Sharpness" slider scales this again. */
   public int getCustomSharpnessPercent() {
      return Math.round(this.customSharpness * 100.0F);
   }

   public void setCustomSharpnessPercent(int percent) {
      this.customSharpness = clampFinite(Math.max(0, Math.min(150, percent)) / 100.0F, 0.0F, 1.5F, Preset.CUSTOM.sharpness());
   }

   /** MEASU edge anti-aliasing width, in hundredths of an output pixel. */
   public int getMeasuEdgeAaPercent() {
      return Math.round(this.measuEdgeAaPixels * 100.0F);
   }

   public void setMeasuEdgeAaPercent(int percent) {
      this.measuEdgeAaPixels = clampFinite(percent / 100.0F, 0.0F, 2.0F, 1.0F);
   }

   /**
    * The three ways the accumulator can write its eight-bit history, as one
    * control instead of two booleans that can contradict each other.
    *
    * <p>0 = plain round-to-nearest, 1 = gated TPDF dither, 2 = error feedback.
    * They are alternatives and not layers -- see the write in accumulate.fsh --
    * so a single index is the honest shape for this, and it is what the shader
    * receives anyway.
    */
   public int getSubPixelWriteMode() {
      if (this.taauErrorFeedback) {
         return 2;
      }

      return this.taauSubLsbDither ? 1 : 0;
   }

   public void setSubPixelWriteMode(int mode) {
      this.taauErrorFeedback = mode >= 2;
      this.taauSubLsbDither = mode == 1;
   }

   // --- MCAS internals. Thresholds in thousandths of luma, suppressions in
   // percent. Every setter drops the cache, which is the only thing that makes
   // them a live A/B instead of a restart.

   public int getMcasEdgeLowThousandths() {
      return Math.round(this.customMcasEdgeLow * 1000.0F);
   }

   public void setMcasEdgeLowThousandths(int value) {
      this.customMcasEdgeLow = clampFinite(value / 1000.0F, 0.0F, 1.0F, McasTuning.DEFAULT.edgeLow());
      this.customMcasCache = null;
   }

   public int getMcasEdgeHighThousandths() {
      return Math.round(this.customMcasEdgeHigh * 1000.0F);
   }

   public void setMcasEdgeHighThousandths(int value) {
      this.customMcasEdgeHigh = clampFinite(value / 1000.0F, 0.0F, 1.0F, McasTuning.DEFAULT.edgeHigh());
      this.customMcasCache = null;
   }

   public int getMcasEdgeSuppressionPercent() {
      return Math.round(this.customMcasEdgeSuppression * 100.0F);
   }

   public void setMcasEdgeSuppressionPercent(int value) {
      this.customMcasEdgeSuppression = clampFinite(value / 100.0F, 0.0F, 1.0F, McasTuning.DEFAULT.edgeSuppression());
      this.customMcasCache = null;
   }

   public int getMcasNoiseLowThousandths() {
      return Math.round(this.customMcasNoiseLow * 1000.0F);
   }

   public void setMcasNoiseLowThousandths(int value) {
      this.customMcasNoiseLow = clampFinite(value / 1000.0F, 0.0F, 0.5F, McasTuning.DEFAULT.noiseLow());
      this.customMcasCache = null;
   }

   public int getMcasNoiseHighThousandths() {
      return Math.round(this.customMcasNoiseHigh * 1000.0F);
   }

   public void setMcasNoiseHighThousandths(int value) {
      this.customMcasNoiseHigh = clampFinite(value / 1000.0F, 0.0F, 0.5F, McasTuning.DEFAULT.noiseHigh());
      this.customMcasCache = null;
   }

   public int getMcasNoiseSuppressionPercent() {
      return Math.round(this.customMcasNoiseSuppression * 100.0F);
   }

   public void setMcasNoiseSuppressionPercent(int value) {
      this.customMcasNoiseSuppression = clampFinite(value / 100.0F, 0.0F, 1.0F, McasTuning.DEFAULT.noiseSuppression());
      this.customMcasCache = null;
   }

   public int getFxaaEdgeThresholdThousandths() {
      return Math.round(this.customFxaaEdgeThreshold * 1000.0F);
   }

   public void setFxaaEdgeThresholdThousandths(int value) {
      this.customFxaaEdgeThreshold = clampFinite(value / 1000.0F, 0.001F, 0.5F, FxaaTuning.DEFAULT.edgeThreshold());
      this.customFxaaCache = null;
   }

   public int getFxaaSubpixelQualityPercent() {
      return Math.round(this.customFxaaSubpixelQuality * 100.0F);
   }

   public void setFxaaSubpixelQualityPercent(int value) {
      this.customFxaaSubpixelQuality = clampFinite(value / 100.0F, 0.0F, 1.0F, FxaaTuning.DEFAULT.subpixelQuality());
      this.customFxaaCache = null;
   }

   public McasTuning getMcasTuning() {
      if (this.preset != ResolutionScalerConfig.Preset.CUSTOM) {
         return this.preset.mcasTuning();
      }

      McasTuning cached = this.customMcasCache;
      if (cached == null) {
         // THE HIGH END IS FORCED ABOVE THE LOW END, and that became necessary
         // the moment these got sliders: both pairs feed a smoothstep, whose
         // result is not defined when its edges are inverted. Two sliders that
         // can cross is a black screen waiting to happen, and GLSL is not
         // compiled by the build, so it would surface in-game or not at all.
         cached = new McasTuning(
            this.customMcasEdgeLow,
            Math.max(this.customMcasEdgeHigh, this.customMcasEdgeLow + 1.0E-3F),
            this.customMcasEdgeSuppression,
            this.customMcasNoiseLow,
            Math.max(this.customMcasNoiseHigh, this.customMcasNoiseLow + 1.0E-3F),
            this.customMcasNoiseSuppression
         );
         this.customMcasCache = cached;
      }

      return cached;
   }

   public void setCustomMcasTuning(McasTuning tuning) {
      this.customMcasEdgeLow = tuning.edgeLow();
      this.customMcasEdgeHigh = tuning.edgeHigh();
      this.customMcasEdgeSuppression = tuning.edgeSuppression();
      this.customMcasNoiseLow = tuning.noiseLow();
      this.customMcasNoiseHigh = tuning.noiseHigh();
      this.customMcasNoiseSuppression = tuning.noiseSuppression();
      this.customMcasCache = null;
   }

   public int getSharpnessPercent() {
      return this.sharpnessPercent;
   }

   public void setSharpnessPercent(int sharpnessPercent) {
      this.sharpnessPercent = Math.max(0, Math.min(200, sharpnessPercent));
   }

   public ResolutionScalerConfig.FrameGenMode getFrameGenMode() {
      return this.frameGenMode;
   }

   public void setFrameGenMode(ResolutionScalerConfig.FrameGenMode mode) {
      this.frameGenMode = mode == null ? ResolutionScalerConfig.FrameGenMode.OFF : mode;
   }

   public boolean isFrameGenerationEnabled() {
      return this.frameGenMode != ResolutionScalerConfig.FrameGenMode.OFF;
   }

   /** Images per real frame the player asked for: 2 or 3 (1 when generation is off). */
   public int getFrameGenMultiplier() {
      return this.frameGenMode.multiplier();
   }

   public boolean isFrameGenHudEnabled() {
      return this.frameGenHudEnabled;
   }

   public void setFrameGenHudEnabled(boolean frameGenHudEnabled) {
      this.frameGenHudEnabled = frameGenHudEnabled;
   }

   public ResolutionScalerConfig.UpscaleMode getUpscaleMode() {
      return this.upscaleMode;
   }

   public void setUpscaleMode(ResolutionScalerConfig.UpscaleMode upscaleMode) {
      this.upscaleMode = upscaleMode == null ? ResolutionScalerConfig.UpscaleMode.TEMPORAL : upscaleMode;
   }

   public boolean isTemporalUpscale() {
      return this.upscaleMode == ResolutionScalerConfig.UpscaleMode.TEMPORAL;
   }

   /**
    * The preset's FXAA tuning, scaled by {@link #fxaaStrengthPercent}.
    *
    * <p>FXAA is the only pass on the classic path that can remove a STAIRCASE
    * rather than soften it: the spatial upscale knows an edge's orientation but
    * not its position between two low-res texels, so it can band-limit each step
    * and no more. Hence one dial for how hard it works, rather than leaving it at
    * whatever the preset guessed. Strength lowers the detection threshold and
    * raises the sub-pixel term together, since turning up one without the other
    * only ever half-works.
    */
   public FxaaTuning getFxaaTuning() {
      FxaaTuning base;
      if (this.preset != ResolutionScalerConfig.Preset.CUSTOM) {
         base = this.preset.fxaaTuning();
      } else {
         FxaaTuning cached = this.customFxaaCache;
         if (cached == null) {
            cached = new FxaaTuning(this.customFxaaEdgeThreshold, this.customFxaaSubpixelQuality);
            this.customFxaaCache = cached;
         }

         base = cached;
      }

      float strength = this.fxaaStrengthPercent / 100.0F;
      if (Math.abs(strength - 1.0F) < 1.0E-4F) {
         return base;
      }

      if (strength <= 0.0F) {
         // A threshold above the maximum possible luma range disables the pass
         // outright, which is what a strength of zero has to mean.
         return new FxaaTuning(4.0F, 0.0F);
      }

      float threshold = Math.max(0.05F, Math.min(0.5F, base.edgeThreshold() / strength));
      float subpixel = Math.max(0.0F, Math.min(1.0F, base.subpixelQuality() * strength));
      return new FxaaTuning(threshold, subpixel);
   }

   /**
    * Step length for FXAA's edge-endpoint search, in OUTPUT pixels: one low-res
    * pixel, which is the period of the staircase it is measuring. See the note in
    * fxaa.fsh.
    */
   public float getFxaaSearchStep() {
      return Math.max(1.0F, Math.min(3.0F, 1.0F / this.getRenderScale()));
   }

   /**
    * Width of the sharpener's dead zone, in luma units (the 0..2 scale mcas.fsh
    * uses). Below it the sharpen gain fades out, so quantisation and dither stop
    * being amplified into visible speckle. 0 disables the dead zone.
    */
   public float getSharpenDeadZone() {
      return 0.06F * (this.denoisePercent / 100.0F);
   }

   /**
    * Strength of the shaderpack-noise pass, 0..1, and zero whenever no pack is
    * loaded. Read once per frame by WorldRenderHook, which skips the pass and
    * frees its target at zero -- so switching a pack off gives the memory and the
    * milliseconds straight back.
    */
   public float getShaderNoiseStrength() {
      return IrisCompat.isShaderPackInUse() ? this.shaderNoisePercent / 100.0F : 0.0F;
   }

   public int getShaderNoisePercent() {
      return this.shaderNoisePercent;
   }

   public void setShaderNoisePercent(int shaderNoisePercent) {
      this.shaderNoisePercent = Math.max(0, Math.min(100, shaderNoisePercent));
   }

   public float getSkyNoiseStrength() {
      return IrisCompat.isShaderPackInUse() ? this.skyNoisePercent / 100.0F : 0.0F;
   }

   public int getSkyNoisePercent() {
      return this.skyNoisePercent;
   }

   public int getSkyDetailGuardPercent() {
      return this.skyDetailGuardPercent;
   }

   public void setSkyDetailGuardPercent(int skyDetailGuardPercent) {
      this.skyDetailGuardPercent = Math.max(0, Math.min(100, skyDetailGuardPercent));
   }

   public void setSkyNoisePercent(int skyNoisePercent) {
      this.skyNoisePercent = Math.max(0, Math.min(100, skyNoisePercent));
   }

   public void setCustomFxaaTuning(FxaaTuning tuning) {
      this.customFxaaEdgeThreshold = tuning.edgeThreshold();
      this.customFxaaSubpixelQuality = tuning.subpixelQuality();
      this.customFxaaCache = null;
   }

   public String getCustomGpuLabel() {
      return this.customGpuLabel;
   }

   public void setCustomGpuLabel(String customGpuLabel) {
      this.customGpuLabel = customGpuLabel;
   }

   public String getCustomShaderProfile() {
      return this.customShaderProfile;
   }

   public void setCustomShaderProfile(String customShaderProfile) {
      this.customShaderProfile = customShaderProfile;
   }

   public ResolutionScalerConfig.ColorGradingPreset getColorGrading() {
      return this.colorGrading;
   }

   public void setColorGrading(ResolutionScalerConfig.ColorGradingPreset colorGrading) {
      this.colorGrading = colorGrading == null ? ResolutionScalerConfig.ColorGradingPreset.OFF : colorGrading;
   }

   /**
    * Colour styles. Stored in the config BY NAME, so appending is safe and the
    * order is free -- unlike {@link TaauKernelShape}, no ordinal reaches a
    * shader; {@link neoggtu.resolutionscaler.render.ColorGrader} maps each
    * constant to its parameter set.
    *
    * <p>Every constant needs {@code option.resolutionscaler.colorGrading.<name
    * lowercased>} in ALL FOUR locales -- the config screen builds the label
    * from the constant name and shows the raw key when one is missing.
    */
   public enum ColorGradingPreset {
      OFF,
      FANTASY,
      REALISTIC,
      CINEMATIC,
      NEON,
      NIGHT,
      WARM;
   }

   /**
    * Resample kernel shape for the temporal upsampler. Ordinal is what reaches
    * the shader, so the ORDER IS THE CONTRACT -- accumulate.fsh tests
    * {@code shape < 0.5} for Gaussian.
    */
   public enum TaauKernelShape {
      GAUSSIAN,
      LANCZOS,
      /**
       * Catmull-Rom cubic, the default since 2026-08-25. APPENDED, never
       * inserted: the ordinal is what reaches the shader and what sits in every
       * saved config, so putting it anywhere but the end would silently
       * reinterpret existing files.
       */
      CUBIC;
   }

   /**
    * How many images per real frame frame generation puts on the display.
    * The NAME is what lands in the config file (Gson), so the order is free: it
    * is only the order the config screen's selector cycles through. AUTO sits
    * right after OFF since 2026-09-27, at the player's request -- the first
    * thing offered should be the choice that needs no knowledge of the numbers.
    */
   /** See {@link #frameGenQuality}. ORDER IS THE UI ORDER. */
   public enum FrameGenQuality {
      QUALITY,
      SIMPLE
   }

   public enum FrameGenMode {
      OFF(1),
      /**
       * The multiplier follows the machine: the smallest one that still gives
       * the display a new image every refresh -- see FramePacer#autoMultiplier.
       * The 2 here is only where it starts.
       */
      AUTO(2),
      X2(2),
      X3(3),
      X4(4);

      private final int multiplier;

      FrameGenMode(int multiplier) {
         this.multiplier = multiplier;
      }

      public int multiplier() {
         return this.multiplier;
      }
   }


   /** Order is a contract with the config screen's enum selector only. */
   public enum UpscaleMode {
      TEMPORAL,
      CLASSIC;
   }

   public enum Preset {
      // FXAA was WEAKEST on the quality preset (0.166 / 0.3 against the
      // performance preset's 0.083 / 0.5), on the reasoning that a higher render
      // scale needs less cleanup. It does not: the staircase is one LOW-RES pixel
      // regardless of the scale, and at 0.75 that is still 1.33 output pixels of
      // hard step. Raised to FXAA's own quality-preset numbers.
      // SHARPNESS RAISED BY 0.03 ON EVERY PRESET 2026-08-21. The mapping is
      // exponential -- amount = 2^(-2*(1 - sharpness)) -- so this is +4.2% of
      // sharpen lobe on all four, uniformly.
      //
      // IT WAS +0.1 FIRST, AND THAT WAS TOO MUCH, on the same report that caught
      // the denoiser: distant sea broke into staircases with a shaderpack.
      // Sharpening does not create aliasing, but it is the last pass in the
      // chain and it amplifies whatever residual steps the upscale left, which
      // on a barely-resolved wave field is exactly the thing the eye picks up.
      // Two causes, one symptom -- the denoiser was found first by measurement,
      // this half was found by turning the two knobs separately.
      //
      // Note that +0.1 also pushed PERFORMANCE past 1.0, where the mapping is
      // capped: that cap is RCAS's own range and going beyond it inverts the
      // filter's response rather than strengthening it (see the pole note in
      // mcas.fsh). At +0.03 all four presets stay under it with headroom.
      //
      // SHARPNESS LOWERED BY 5 % ON EVERY PRESET 2026-09-02, as asked. Five per
      // cent OF THE SHARPEN AMOUNT, not five hundredths of this field: the
      // mapping is exponential, amount = 2^(-2*(1 - sharpness)), so an equal cut
      // in what the eye sees is an equal SUBTRACTION here --
      //   2^(-2*(1-s')) = 0.95 * 2^(-2*(1-s))  =>  s' = s + log2(0.95)/2
      //                                         =>  s' = s - 0.037
      // Subtracting a percentage of each field value instead would have cut the
      // quality preset by 5.2 % of lobe and the performance one by 6.6 %, which
      // is not "5 % everywhere" in any sense the picture can tell. Same
      // reasoning, and the same arithmetic, as the +0.03 note above.
      // RENDER SCALE 0.75 -> 0.80 ON 2026-09-02, and it is the one preset number
      // that was never measured -- 0.75/0.65/0.55 is a round-number ladder, and a
      // round number is not an argument. `tools/Ratchet.java scale` runs the
      // shipping kernel across the whole ladder; the fine-detail column is:
      //
      //   0.55 -> 0.228 (30 % of native pixels)
      //   0.65 -> 0.373 (42 %)
      //   0.70 -> 0.422 (49 %)
      //   0.75 -> 0.422 (56 %)   <-- identical to 0.70, for 14 % more pixels
      //   0.80 -> 0.526 (64 %)
      //
      // 0.70..0.75 IS A FLAT SPOT: the extra pixels land where the accumulator's
      // clip box and 8-bit history are already the limit, so they buy nothing but
      // cost and shimmer (0.72 -> 0.82). Worse, it left QUALITY delivering 0.422
      // against BALANCED's 0.373 -- two presets, one picture, and then a cliff
      // down to PERFORMANCE. At 0.80 the three rungs are 0.526 / 0.373 / 0.228:
      // even steps in what the eye actually gets, which is what a ladder is for.
      //
      // AND THE FLAT SPOT IS TAKEN THE OTHER WAY, 2026-09-03, ON REQUEST: more
      // frames than the old build without losing picture. 0.80 was the "even
      // ladder" reading of the same table; the player asked for the frames, and
      // the table says which end of the flat spot is free.
      //
      //   old 0.75 -> fine 0.422, 56 % of native pixels
      //   new 0.70 -> fine 0.422, 49 % of native pixels
      //
      // IDENTICAL fine detail for 12.5 % fewer world pixels, and less shimmer
      // (0.82 -> 0.72) as well. This is the only free step on the whole ladder --
      // it exists because 0.70..0.75 lands where the clip box and the 8-bit
      // history are already the limit, so the extra pixels had nowhere to go.
      // Everything BELOW 0.70 is paid for in detail at roughly a point of fine
      // per point of scale (0.65 -> 0.373, 0.60 -> 0.317), which is why BALANCED
      // and PERFORMANCE are left where they are: there is no second flat spot to
      // spend, and moving them would be trading picture for frames rather than
      // collecting frames that were being wasted.
      // SHARPNESS RAISED BY 8 % OF THE LOBE ON EVERY PRESET 2026-09-20, for the
      // release. Same arithmetic as both notes above, because the mapping is the
      // same exponential:
      //   2^(-2*(1-s')) = 1.08 * 2^(-2*(1-s))  =>  s' = s + log2(1.08)/2
      //                                        =>  s' = s + 0.055
      // An equal SUBTRACTION or addition here is what an equal change in what
      // the eye sees looks like; scaling the field by 8 % instead would move
      // QUALITY by 8.3 % of lobe and PERFORMANCE by 10.6 %.
      //
      // WHY 8 AND NOT MORE: the two measured points on this axis bracket it.
      // +4.2 % (the +0.03 of 2026-08-21) shipped and was accepted; +14.9 % (the
      // +0.1 of the same day) broke the distant sea into staircases, because the
      // sharpener is the last pass and amplifies whatever steps the upscale left.
      // 8 % is a little under twice the accepted step and a little over half the
      // rejected one.
      //
      // WHY AT ALL: tools/Sharp.java on two screenshots of the same scene, the
      // shipping build against the last release -- varLaplacian 890 against 888
      // and hfEnergy 3.77 against 3.87, with the noise floor HALVED (0.565
      // against 1.125) by the DH dither fix and the sky guard. The picture lost
      // grain rather than detail, and about 3 % of high-frequency energy went
      // with it; this puts that back and a little over.
      //
      // PERFORMANCE lands at 0.968, still under the 1.0 cap where the sharpen
      // amount would pass the pole of the normalisation in mcas.fsh.
      QUALITY(0.7F, 0.768F, new McasTuning(0.1F, 0.4F, 0.85F, 0.012F, 0.07F, 0.8F), new FxaaTuning(0.125F, 0.6F)),
      BALANCED(0.65F, 0.898F, McasTuning.DEFAULT, FxaaTuning.DEFAULT),
      PERFORMANCE(0.55F, 0.968F, new McasTuning(0.07F, 0.3F, 0.92F, 0.008F, 0.05F, 0.88F), new FxaaTuning(0.083F, 0.5F)),
      CUSTOM(0.7F, 0.798F, McasTuning.DEFAULT, FxaaTuning.DEFAULT);

      private final float renderScale;
      private final float sharpness;
      private final McasTuning mcasTuning;
      private final FxaaTuning fxaaTuning;

      Preset(float renderScale, float sharpness, McasTuning mcasTuning, FxaaTuning fxaaTuning) {
         this.renderScale = renderScale;
         this.sharpness = sharpness;
         this.mcasTuning = mcasTuning;
         this.fxaaTuning = fxaaTuning;
      }

      public float renderScale() {
         return this.renderScale;
      }

      public float sharpness() {
         return this.sharpness;
      }

      public McasTuning mcasTuning() {
         return this.mcasTuning;
      }

      public FxaaTuning fxaaTuning() {
         return this.fxaaTuning;
      }
   }
}
