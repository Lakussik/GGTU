#version 330

// TAAU core: accumulates the LOW-RES SAMPLES THEMSELVES onto the output grid,
// weighted by each sample's known sub-pixel position.
//
// ============================ WHY THIS SHAPE ============================
//
// The previous design averaged full-resolution RECONSTRUCTIONS: MEASU built a
// band-limited full-res frame, and this pass blended those frames together.
// That was measured on 2026-08-13 to be SOFTER than the spatial path alone,
// and the reason is architectural rather than a tuning miss.
//
// Scene information above the low-res Nyquist limit exists in the render as
// ALIASING, at a phase that depends on that frame's jitter. Any interpolator
// folds it down into low frequencies at that phase. Averaging frames adds the
// correctly-placed low frequencies coherently and CANCELS the misplaced
// aliased energy -- taking the detail it encoded with it. The result converges
// to a clean image band-limited to the render resolution: no staircases and no
// detail. Averaging reconstructions can never exceed native, no matter what
// filter builds the reconstruction.
//
// So this pass does not average reconstructions. It treats every low-res texel
// as a point sample of the scene at a KNOWN sub-pixel position (its texel
// centre plus this frame's jitter) and resamples those points directly onto
// the output grid.
//
// ==================== THE CONSTANT THAT DECIDES EVERYTHING ==============
//
// The kernel WIDTH, and specifically the fact that it is measured in OUTPUT
// pixels rather than input pixels.
//
// Weight each sample by a Lanczos-2 of its distance in LOW-RES pixels -- the
// obvious reading, and what the first draft of this rewrite specified -- and
// the kernel's cutoff is the low-res Nyquist. Every frame is then an honest
// band-limited reconstruction, which is exactly what MEASU already produced,
// and averaging them lands back in the dead end above with a different filter
// in the middle. The failure would have repeated in a new wrapper.
//
// Super-resolution needs the opposite: a kernel NARROW compared to the spacing
// between render-resolution samples. Each frame then contributes a sparse,
// aliased, hole-ridden estimate -- and it is the accumulation across many
// jitter phases, not any single frame, that fills the output grid. This is
// what FSR2 does: ffx_fsr2_upsample.h computes
//     fSrcSampleOffsetBiased = fSrcSampleOffset * fKernelWeight.xx
// before evaluating Lanczos, i.e. it COMPRESSES the kernel relative to an
// honest reconstruction.
//
// Kernel.y is that width, in output pixels, and it is a config knob precisely
// because it is the one parameter worth measuring rather than arguing about.
//
// ======================= WHY STATELESS, STILL ==========================
//
// FSR2 keeps a per-pixel accumulation counter in the history's alpha channel.
// That is forbidden here: two previous designs stored accumulated weight in
// history and fed the clamp result back into it, and BOTH destabilised into
// visible shaking. Every failure in this shader has come from a feedback term,
// never from the filter itself.
//
//     alpha = wsum / (wsum + strength)
//
// is a pure function of this frame, and it self-regulates against the narrow
// kernel for free: an output pixel that no jittered sample landed near gets
// wsum ~ 0, hence alpha ~ 0, hence keeps its history untouched rather than
// being handed a garbage one-sample estimate. The holes fill themselves.
//
// ============================== THE CHAIN ==============================
//
//   world (low-res, jittered)
//     -> THIS PASS (resample low-res samples + blend history)
//     -> MCAS (sharpen + grading)
//
// MEASU USED TO SIT IN FRONT OF THIS PASS AND NO LONGER DOES (2026-08-17). It
// was there to provide a well-behaved image for pixels where history cannot be
// used at all -- the first frame, and reprojection that lands off-screen -- but
// producing it cost a full-resolution pass, a full-resolution RGBA8 target, and
// the bandwidth to write and read it, EVERY FRAME, for an output that reached
// the screen only in thin disocclusion bands.
//
// The same low-res samples this pass already fetches make that fallback for
// free: evaluating the kernel a second time at its maximum useful width gives a
// smooth, hole-free reconstruction with no extra texture reads. It is softer
// than MEASU's edge-directed one, which matters only where it is actually used
// -- a band a pixel or two wide, moving, and immediately overwritten by real
// accumulation on the next frame.
//
// The FXAA that used to run on that fallback went with it. Besides the fetches,
// it was a hundred and fifty lines of endpoint-walking inside NON-UNIFORM
// control flow, which every pixel paid for in register pressure whether it
// branched there or not.
//
// MEASU is untouched on the classic path, where it is the whole upscale.
uniform sampler2D HistorySampler;
// Low-res DEPTH32 attachment of the world target, sampled as a plain sampler2D
// (.r). MUST be bound NEAREST: reconstruction wants the exact per-texel depth,
// and LINEAR filtering on a depth view is a driver-compat risk.
uniform sampler2D DepthSampler;
// The low-res world colour -- the actual samples this pass accumulates. Only
// ever read through texelFetch, so its filter mode is irrelevant.
uniform sampler2D LowResSampler;
// The PREVIOUS frame's low-res geometry record -- see geom.fsh for the layout.
// RG = 16-bit log depth (RAW, this texel's own), B = band-limited luma,
// A = dilation code and slope packed together.
// MUST be bound NEAREST: the depth is byte-packed across two channels, and a
// linear filter would interpolate the two halves independently.
//
// SAMPLED UP TO TWICE. The second fetch is the neighbour the dilation picked
// LAST frame, whose raw depth is the dilated depth the disocclusion test needs;
// A names it, so it is one fetch and not a nine-tap search, and the centre case
// -- most of the screen -- needs no second fetch at all.
//
// On the first frame after a start or a resize there is nothing recorded yet,
// and the texture holds whatever the allocator left in it. Reject.z carries the
// flag; every use of this sampler is behind it.
uniform sampler2D GeomPrevSampler;
// THIS frame's record from the same pass, written moments ago. ONE fetch, and
// everything read out of it used to be paid for per OUTPUT pixel from data that
// only varies per LOW-RES TEXEL -- twice per texel at a 0.7 render scale, four
// times at 0.5:
//
//   A  which of the 3x3 won the depth dilation, and the local depth SLOPE.
//      The search was eight depth fetches and eight comparisons per output
//      pixel; the slope was four more, and they were fetched on the moving path
//      whether or not any test consulted them. geom.fsh has both already.
//
// RG is this texel's raw depth, which the accumulator has in hand anyway
// (centreDepth), so it is read only from the PREVIOUS frame's record.
//
// NEAREST for the same reason as GeomPrevSampler.
uniform sampler2D GeomCurrSampler;
// THIS frame's entity velocity field, low-res RGBA8: RG = 16-bit x, BA = 16-bit
// y, all four channels zero where no entity covers the texel. See
// EntityVelocity.java for how it is drawn and entityvel.vsh for the packing.
//
// MUST be bound NEAREST, and for a stronger reason than usual: the channels are
// BYTE HALVES of two 16-bit numbers, so a linear filter would blend the high
// and low bytes of a value independently. That is not a blurred motion vector,
// it is a different one -- halfway between 0x00FF and 0x0100 comes out as
// 0x0080, the middle of the range rather than the middle of the two inputs.
uniform sampler2D EntityVelSampler;

layout(std140) uniform AccumInfo {
    vec4 Params;           // xy = output size, z = camera unchanged since the
                           //      previous frame (1/0), w = hasHistory (1/0)
    mat4 InvViewProjCurr;  // inverse(projCurr * viewRotCurr), unjittered
    mat4 ViewProjPrev;     // projPrev * viewRotPrev, unjittered
    vec4 DeltaCam;         // xyz = camPosCurr - camPosPrev; w = hasPrev ? 1 : 0
    vec4 Jitter;           // xy = jitter added to the current projection (m20/m21)
                           // z  = depth below which a texel is the HAND rather
                           //      than the world; 0 when no shaderpack is loaded
                           //      and the hand is therefore not in this buffer
                           //      at all
                           // w  = 1 when this Minecraft's CLIP SPACE runs z from
                           //      0 to 1 rather than -1 to 1 -- see
                           //      depthToNdcZ(). The slot held the oriented
                           //      kernel's maximum anisotropy until that kernel
                           //      was removed on 2026-08-28 and has been written
                           //      as zero since; reusing it rather than growing
                           //      the block keeps every std140 offset where it
                           //      is, which is exactly what the slot was kept for
    vec4 LowRes;           // xy = low-res size, zw = this frame's jitter in
                           //      LOW-RES pixels
    vec4 Kernel;           // x = shape (0 = gauss, 1 = lanczos, 2 = cubic),
                           //      y = resample
                           //      width in OUTPUT pixels, ALREADY resolved on
                           //      the CPU (render scale + frame rate + cap),
                           //      z = accumulation strength, w unused (held the
                           //      diagnostic mode until the modes were removed;
                           //      the SLOT stays, because the std140 layout is
                           //      checked against ACCUM_INFO_BYTES by hand and
                           //      shifting every field after it to reclaim one
                           //      float reads as garbage rather than as an error)
    vec4 Clamp;            // x = clip gamma when still, y = clip gamma in
                           //      motion, z = motion (output px) at which y is
                           //      reached, w = how the 8-bit write is handled:
                           //      0 = plain round-to-nearest, 1 = gated TPDF
                           //      dither, 2 = error feedback (see the write)
    vec4 Clamp2;           // x = clamp strength floor at rest, y = this frame's
                           //      duration / the reference frame duration,
                           //      z = accumulation strength multiplier at full
                           //      motion, w = width of the wide fallback kernel
                           //      in OUTPUT pixels (one low-res pixel)
    vec4 Reject;           // x = disocclusion strength (0 = the test is off),
                           // y = shading-change strength (0 = off),
                           // z = 1 when GeomPrevSampler holds a real previous
                           //     frame rather than uninitialised memory,
                           // w = coverage-flicker reactivity (0 = off)
    vec4 Entity;           // x = 1 when EntityVelSampler holds this frame's
                           //     entity velocity field (0 = the mechanism is
                           //     off, or nothing was moving and no pass ran),
                           // y = half-range of the encoded vector, in UV --
                           //     read from here rather than repeated as a
                           //     constant so the encoder owns the number,
                           // z = 1 when GeomCurrSampler holds THIS frame's
                           //     record (the block comment used to say "zw
                           //     unused" and it was wrong -- the Java has
                           //     written this since the dilation moved into the
                           //     record, and putting the new flag here would
                           //     have inverted the depth on exactly the frames
                           //     the record is valid),
                           // w = 1 when this Minecraft's depth buffer is
                           //     REVERSED (1 near, 0 far) -- see flipDepth()
} accumInfo;

layout(location = 0) out vec4 fragColor;

const float PI = 3.14159265358979;
// exp(-2), the Gaussian's value at the edge of its support. Subtracted so the
// kernel reaches exactly zero there: a kernel with a step at its boundary makes
// wsum jump as the sample window slides, which shows up as crawling on motion.
const float GAUSS_EDGE = 0.13533528;
const float GAUSS_NORM = 1.0 / (1.0 - GAUSS_EDGE);
// Below this the weight sum carries no usable information for this frame and
// `fresh` is whatever one stray sample says. alpha is ~0 there anyway, so the
// value barely matters -- but dividing by it would produce a NaN/garbage colour
// that the clip volume then has to contain.
const float WSUM_EPS = 1e-4;
// BOTH KERNEL WIDTHS ARE RESOLVED ON THE CPU AND ARRIVE AS UNIFORMS -- Kernel.y
// for the resample kernel, Clamp2.w for the wide fallback. Everything that used
// to derive them here (the cap at one low-res pixel, the re-expression against
// the reference render scale, and the frame-rate term added on 2026-08-20) is
// built out of uniforms alone, so computing it per pixel was three divides and a
// pile of min/max on every one of 3.7 million pixels to reach the same two
// numbers. See TemporalAccumulator#resampleWidth, which also carries the
// derivation of the frame-rate term and of why the shaking was frame-rate
// dependent.
//
// The one invariant this file still depends on: BOTH widths are <= one low-res
// pixel, which is what the nine-tap proof in main() rests on.
// --- Clip box statistics ---
// Radius, in LOW-RES pixels, of the tent the neighbourhood mean and variance are
// weighted by. 1.5 is the smallest radius that covers every tap the 3x3 window
// can hold, which is what makes the statistics CONTINUOUS as the window slides
// with the jitter -- the point of the whole exercise, see the note in main().
// A radius of 1.0 would look tighter and is wrong: the tent then collapses onto
// a single tap whenever the output pixel lands on a texel centre, and a variance
// of one sample is zero.
const float BOX_TENT_RADIUS = 1.5;
// Half-range of nine samples in standard deviations. The box used to be the
// min/max of the neighbourhood widened by (gamma - 1) * sigma; expressing the
// min/max part in sigma too is what removes the discontinuity, and 2.0 keeps it
// at least as wide as the old AABB (the expected half-range of nine Gaussian
// samples is about 1.54 sigma, and a lone outlier -- a thin bright feature, the
// case the box exists to protect -- pushes it further).
const float BOX_RANGE_SIGMA = 2.0;
// Floor on the box half-extent. A flat surface has a standard deviation of pure
// eight-bit quantisation noise, and a box narrower than the grid the history is
// stored on would clip it every frame for no reason. Slightly wider than the old
// AABB was there (min/max of nine near-identical samples, about one LSB).
const float BOX_MIN_EXTENT = 2.0 / 255.0;
// --- Reactive rejection ---
// How far history has to sit from the neighbourhood mean, IN STANDARD
// DEVIATIONS, before the clip is applied at full strength on this pixel
// regardless of camera motion. Below the first number nothing is reacted to;
// above the second, history disagrees with the whole neighbourhood by more than
// three times the widest box this pass ever builds, which is what animated
// content looks like and is not what a super-resolved thin feature looks like.
//
// MEASURED IN SIGMA AND NOT IN BOX EXTENTS, and that distinction is the second
// half of the low-frame-rate shaking fix -- 2026-08-20.
//
// It used to be stated in box extents, which sounds equivalent and is not: the
// extents contain the clip gamma, and the adaptive history trust NARROWS that
// gamma below 100 fps (1.7 instead of 6.0, i.e. a 2.7 sigma box instead of a
// 7 sigma one). The reactive ramp therefore started at 2.7 sigma on a slow
// machine and at 7 sigma on a fast one -- so on the slow machine ordinary
// resolved detail cleared the threshold, reactive went to 1, and clampStrength
// went to 1 with it. That is a HARD clamp onto a box that rides along with the
// jitter, which is precisely the 2026-08-13 shimmer mechanism that the soft
// clamp and its floor exist to prevent: a feature added to reduce ghosting
// silently disabled the fix for shaking, in exactly the frame-rate band where
// the shaking was reported.
//
// 5.0 is the extent the widest gamma produces (BOX_RANGE_SIGMA + 3), so on a
// fast machine the behaviour is the one this test was reasoned about, and the
// value no longer moves with the frame rate at all. Note also that above gamma
// 3.5 the clamp floor is already 1.0, so up there this term changes nothing
// whatsoever; it only ever mattered in the low band, and in the low band it was
// wrong.
const float REACTIVE_START_SIGMA = 5.0;
const float REACTIVE_FULL_SIGMA = 15.0;
// Floor on the deviation used by that test ONLY (the clip itself keeps its true
// extents). On a genuinely flat surface the neighbourhood collapses to the
// quantisation noise of nine 8-bit samples, and dividing by that would report an
// enormous excursion for a difference of one LSB -- i.e. it would hard-clamp
// exactly the flat areas where the soft clamp is doing its job. One LSB of the
// eight-bit history, so with the 5-sigma start above the ramp begins at five of
// them: the same place the previous, extent-relative form began.
const float REACTIVE_MIN_SIGMA = 1.0 / 255.0;
// --- The hand's own memory ---
// Shortest history the HAND may keep, as a floor on alpha. MEASURED with
// tools/Hand.java, 2026-09-06, against the reported "in the dark the hand leaves
// noticeable trails".
//
// The hand is the one thing on screen whose motion vector is knowingly WRONG on
// every frame it moves: it is not reprojected at all (see "THE HAND IS NOT WORLD
// GEOMETRY"), which is correct for a camera-locked object, but its bob and swing
// are real screen-space motion that no vector here can describe. So history is
// read from the wrong place, continuously, and NOTHING in this pass rejects it:
//
//   * the depth disocclusion test never runs on it -- the branch that owns it is
//     `else if (!prevWasHand)`;
//   * the transition test cannot fire -- both sides are the hand, code 0 == 0;
//   * the reactive test divides by the neighbourhood's sigma, and the ghost IS a
//     piece of the hand one pixel over, so it sits inside that spread by
//     construction.
//
// What the tool measured, and it corrected the guess this fix started from: the
// standing lag while the hand swings is 5-8% of the local level and is THE SAME
// in daylight and in a cave. The ghost is not a darkness phenomenon. What
// darkness changes is the FLOORS -- half a step of 8-bit rounding is 0.1% of a
// daylight level and 4% of a cave one, and every absolute threshold in the chain
// (MCAS's 7.7 LSB dead zone, this box's 2 LSB, the reactive 1 LSB) is wider than
// a dark scene's entire local contrast. That half is not fixable here.
//
// 0.35 is chosen because it is FREE where it does not help and helps where it is
// free. Alpha is re-based onto a reference frame duration further down, so it is
// already 0.59 at 30 fps and 0.36 at 60 -- the floor changes nothing at or below
// 60 fps (noise cost x1.00, measured), and above it, where the history grows to
// six frames and more, it cuts the standing ghost from 8.7 to 3.3 LSB in
// daylight and 0.9 to 0.3 in the dark. 0.50 would cut it further and starts
// costing single-frame noise on the hand (x1.23), which is why it is not that.
//
// Rollback: 0.0 restores the previous behaviour exactly.
const float HAND_ALPHA_FLOOR = 0.35;
// --- Write dither ---
// Bounds of the gate, in eight-bit levels of this frame's expected increment.
// Below the first the increment cannot survive round-to-nearest at all and the
// dither is the only thing keeping accumulation alive; above the second it
// survives unaided and the noise would be pure cost. See the block at the write
// itself for the mechanism and the measurements.
const float DITHER_LSB_LO = 0.5;
const float DITHER_LSB_HI = 2.0;
// --- Write modes, as they arrive in Clamp.w ---
// THE DIAGNOSTIC MODES ARE GONE -- 2026-09-20, the release. Their questions are
// answered (see the sky-shake and LOD entries in the project journal) and their
// cost was not zero: the REJECT map alone kept a copy of the history and a
// length() on EVERY pixel of EVERY frame so that a map nobody was looking at
// could be drawn. Kernel.w is now written as 0.0 and read by nothing; the slot
// stays because the std140 layout is verified by hand against ACCUM_INFO_BYTES
// and shifting fields to save four bytes is how that verification goes wrong.
const int WRITE_PLAIN = 0;
const int WRITE_DITHER = 1;
const int WRITE_FEEDBACK = 2;
// The same gated dither for a TEN-BIT history (GL_RGB10_A2, 2026-09-27): gate
// and noise both in 1/1023 levels. Its alpha is two bits, so it never carries
// the feedback residual -- see the note at the write.
const int WRITE_DITHER_10 = 3;
// Luma row of rgb2ycocg, needed on its own by the structure tensor and by the
// write's error feedback. Kept next to that function so the two cannot drift.
const vec3 LUMA_W = vec3(0.25, 0.5, 0.25);

// ============= THE ORIENTED KERNEL, AND WHY IT IS NOT HERE ==============
//
// Worth keeping the reasoning even though the code is gone, because the idea is
// sound and will look attractive again. FSR 4's one structural change over
// FSR 2 is not that a network draws the pixels -- it does not. It is a
// KERNEL-PREDICTION network, and three of the eight numbers it emits per output
// pixel are the parameters of an ORIENTED Gaussian. The local orientation of an
// image is what a STRUCTURE TENSOR measures, and the nine taps this pass
// already fetches are enough to build one, so the part of FSR 4 that buys the
// image quality looked available with no network at all.
//
// IT WAS BUILT, GATED CAREFULLY, AND MEASURED WORSE. 2026-08-27, in game:
// switching it off returned +22% fine detail. Both gates were in place
// (coherence, so texture mush cannot steer it; contrast, so quantisation noise
// cannot) and it still lost. It shipped disabled from that day and was deleted
// on 2026-08-28.
//
// The likely reason, recorded for whoever tries again: the orientation has to
// be estimated from a LOW-RES, ALIASED, JITTERED neighbourhood, which is the
// one place an edge direction is least reliable, and the kernel is narrow
// enough already that the guard which keeps its support inside one low-res
// pixel spends most of the anisotropy before it reaches the image. Anyone
// revisiting this should get the orientation from somewhere better conditioned
// -- the accumulated history, not the incoming frame.

// ==================== DISOCCLUSION (FSR2's "depth clip") =================
//
// Stops of linear depth the geometry record's 16 bits span. MUST match
// DEPTH_LOG_RANGE in geom.fsh.
const float DEPTH_LOG_RANGE = 20.0;
// How much closer than expected the previous frame has to be, as a FRACTION of
// the distance, before this pixel counts as newly revealed. Relative and not
// absolute, because a Minecraft view spans four orders of magnitude of depth
// and an absolute threshold is either useless near or useless far. This is the
// role Akeley separation plays in FSR2, expressed in the currency the log
// encoding already speaks.
const float DISOCC_BASE = 0.010;
// Extra allowance proportional to the LOCAL SURFACE SLOPE, in units of "how
// much the depth changes across one low-res texel". Without it, every steeply
// angled surface -- the ground under your feet, water, the far side of a hill,
// most of a Minecraft horizon -- reports disocclusion everywhere, because half
// a texel of reprojection error there really is a large depth difference. Two
// texels' worth is what the dilation plus the jitter can move the sample by.
const float DISOCC_SLOPE = 2.0;
// Relative depth change between two frames at which a pixel's COVERAGE counts
// as unstable. Same currency as the disocclusion test -- relative linear depth
// -- and it carries the SAME slope allowance, for a sharper reason than that
// test has: with a still camera the jitter still moves the sample point inside
// the texel every frame, so on any angled surface the raw depth changes from
// frame to frame by roughly one texel's worth of gradient. That is the entire
// false-positive population of this test, and the slope is exactly its size.
const float COVER_START_REL = 0.010;
const float COVER_SLOPE = 2.0;
// Where "unstable" saturates, as a multiple of the tolerance.
const float COVER_FULL_MUL = 6.0;
// ...AND A CEILING ON THE ALLOWANCE, which the disocclusion test does not need
// and this one cannot do without. On a wall of needles a texel's left and right
// neighbours can BOTH be sky, so the min() of the two one-sided differences --
// the trick that makes the slope survive a silhouette -- has no side left to
// pick and reports the full leaf-to-sky jump as "slope". The tolerance would
// then blow up on precisely the content this test was built for. Past a
// quarter of the distance nothing is a surface slope any more.
const float COVER_TOL_MAX = 0.25;
// --- Shading change (FSR 3.1) ---
// How far this frame's band-limited luma has to sit from the previous frame's,
// IN UNITS OF THE LOCAL SPATIAL SPREAD, before the pixel is treated as animated
// content. Same currency as the reactive rejection below, and for the same
// reason: sub-texel misalignment between the two frames changes the sampled
// luma by roughly the local gradient, so a threshold in absolute luma would
// fire on every textured surface the moment the camera moved.
//
// ===================== MEASURED 2026-08-24, WAS 6.0 / 20.0 ====================
//
// Both edges were originally chosen by reasoning, and the reasoning was one
// sided: it asked only how large a FALSE reading can get, never how large a
// TRUE one is. `tools/Ratchet.java lever` prints both distributions in these
// same sigma units, and they do not overlap anywhere near where the ramp was
// standing.
//
// FALSE (nothing is changing; every reading is misalignment between two jitter
// phases). Worst case is NOT the smooth scene -- it is piecewise-constant
// pixel art, where a texel boundary crossing the sample centre contributes the
// whole step instead of a local gradient:
//
//   scene                      >3 sigma   >4 sigma   >6 sigma      max
//   smooth texture, panning      0.41%      0.09%       0%        5.50
//   pixel art 2 px, panning      0.32%      0.11%     0.008%      7.50
//   pixel art 4 px, panning      0.47%      0.17%     0.014%      7.33
//   anything, camera still       0.00%      0.00%       0%        2.90
//
// TRUE (a light level actually changing), counted on the frames it changes on:
//
//   change                     >4 sigma   >6 sigma     max
//   15% dimming                 15.1%       5.7%      7.92
//   30% dimming                 64.7%      30.7%     16.43
//   50% dimming                 96.1%      78.9%     26.75
//
// So the START edge at 6.0 was defensible -- 0.014% false above it -- but the
// FULL edge at 20.0 was not: a light losing HALF its brightness reached full
// response on under a tenth of its pixels, and a torch flickering by 15% got
// essentially nothing. The ramp was longer than the signal.
//
// 4.0 sits above the 99.8th percentile of the worst false scene, where the
// smoothstep has barely left zero anyway (a 5 sigma false reading gets 7% of
// the term, halved again by the user's strength). 10.0 is where the real
// signal actually lives. The pair moves what A3 does from "responds to a lamp
// being destroyed" to "responds to a torch flickering", which is the content
// it was built for.
const float SHADE_START_SIGMA = 4.0;
const float SHADE_FULL_SIGMA = 10.0;
// Floor on that spread, for the same reason REACTIVE_MIN_SIGMA exists: on a
// flat surface the spread collapses to eight-bit quantisation noise and any
// ratio at all would be enormous.
const float SHADE_MIN_SIGMA = 2.0 / 255.0;

// --- Entity motion vectors (A1) ---
// How much better the entity's candidate history has to explain this pixel
// before it is preferred over the camera-reconstructed one. See the long note
// at the use site: the entity vector is a rigid box approximation, so it is
// offered as a CANDIDATE and has to win, rather than being trusted because it
// exists. A plain "smaller error wins" would flip on noise across the flat
// regions where both candidates are equally right and the difference is
// eight-bit rounding; requiring a clear margin makes the camera vector -- the
// one that is exactly correct everywhere except on the entity -- the default.
const float ENTITY_WIN_MARGIN = 0.8;

// --- YCoCg, for the neighbourhood clip volume ---
// The clip box is built in YCoCg rather than RGB because the axes then line up
// with how the content actually varies: one luma axis plus two chroma axes.
// In RGB a lighting change moves all three channels together, so the AABB has
// to be wide on all three to contain it, and that wide box also admits stale
// history that differs in HUE -- the exact ghosting the clip exists to stop.
// (Standard practice in TAA since Karis 2014 / Playdead's INSIDE.)
vec3 rgb2ycocg(vec3 c) {
    return vec3(
         0.25 * c.r + 0.5 * c.g + 0.25 * c.b,
         0.5  * c.r             - 0.5  * c.b,
        -0.25 * c.r + 0.5 * c.g - 0.25 * c.b
    );
}

vec3 ycocg2rgb(vec3 c) {
    float tmp = c.x - c.z;
    return vec3(tmp + c.y, c.x + c.z, tmp - c.y);
}

// Clip (not clamp) history toward the box centre. A per-channel clamp moves the
// colour to the nearest face of the box, which changes its hue; clipping walks
// the segment from the box centre to the history colour and stops where it
// leaves the box, so the result keeps the direction of the original colour and
// only its distance is reduced.
//
// Takes the centre and extents rather than lo/hi because the caller needs both
// for the reactive test as well, and everything here is in YCoCg -- the caller
// converts once and converts the result back.
vec3 clipToAABB(vec3 histY, vec3 centre, vec3 extents) {
    vec3 v = histY - centre;
    vec3 unit = abs(v / (extents + 1e-5));
    float maxUnit = max(unit.x, max(unit.y, unit.z));
    return maxUnit > 1.0 ? centre + v / maxUnit : histY;
}

// --- Resample kernel ---
// `t` is the distance to the sample NORMALISED by the kernel width, so |t| >= 1
// is outside the support for both shapes and both peak at exactly 1.0 at t = 0.
// Keeping the two normalised the same way is what makes the accumulation
// strength comparable across an A/B of the shapes.
float lanczos2(float x) {
    x = abs(x);
    if (x < 1e-4) {
        return 1.0;
    }
    if (x >= 2.0) {
        return 0.0;
    }

    float pix = PI * x;
    return (sin(pix) / pix) * (sin(pix * 0.5) / (pix * 0.5));
}

// Catmull-Rom, i.e. the Mitchell-Netravali cubic at B = 0, C = 0.5, stretched
// so its 2-lobe support maps onto |t| < 1 exactly as lanczos2 above. Peaks at
// 1.0 at t = 0, which is the normalisation every shape here shares.
//
// ================= WHY THIS IS THE DEFAULT SHAPE, MEASURED ===============
//
// Measured 2026-08-25 with `tools/Ratchet.java kernel`, at the working point
// (scale 0.70, width 1.13, error-feedback write), STILL CAMERA, and -- this is
// the part that makes the comparison mean anything -- with alpha held EQUAL
// across the rows by solving for the accumulation strength per row:
//
//   shape             MTF coarse   MTF fine   thin line   frame wobble
//   Gaussian (was)         0.826      0.246       0.453      0.70 levels
//   Lanczos-2              0.863      0.425       0.517      0.80
//   Catmull-Rom            0.877      0.428       0.514      0.81
//
// "fine" is a period of 2.4 OUTPUT pixels, i.e. ABOVE the low-res Nyquist --
// detail that exists only because of accumulation. It nearly doubles. The
// ghost trail behind a moving bar got SHORTER at every lag at the same time
// (11.5 -> 6.8 levels at 4-8 pixels behind), because a kernel with negative
// lobes deposits its sample more locally.
//
// THE ALPHA CONTROL IS THE WHOLE POINT. Without it the Gaussian and the cubic
// are not comparable: a peak-normalised kernel's MASS sets the mean wsum, and
// wsum sets alpha, so swapping the shape silently changes the HISTORY LENGTH.
// Run free, the cubic sits at alpha 0.044 against the Gaussian's 0.153 -- a
// three-and-a-half times longer history, which is a different upscaler, not a
// different filter. TemporalAccumulator#shapeStrengthScale cancels exactly
// that, so the "accumulation strength" knob keeps its meaning across shapes.
//
// WHY A CUBIC RATHER THAN THE LANCZOS THAT WAS ALREADY HERE: the numbers are
// within noise of each other, and a cubic is three multiplies and two adds
// against Lanczos' two sin() and two divides -- cheaper than even the Gaussian's
// exp(). The sharpest option is also the cheapest one, which is not the usual
// shape of this trade and is worth stating plainly.
float catmullRom(float x) {
    // Callers guarantee |t| < 1, hence |x| < 2, so the outside-support case is
    // already handled by kernelWeight and there is nothing to test for here.
    x = abs(x);
    float x2 = x * x;
    if (x < 1.0) {
        return (1.5 * x - 2.5) * x2 + 1.0;
    }

    return ((-0.5 * x + 2.5) * x - 4.0) * x + 2.0;
}

float kernelWeight(float t, float shape) {
    if (abs(t) >= 1.0) {
        return 0.0;
    }
    if (shape < 0.5) {
        // Gaussian with sigma = width/2, lifted so it hits 0 at |t| = 1.
        return (exp(-2.0 * t * t) - GAUSS_EDGE) * GAUSS_NORM;
    }
    if (shape < 1.5) {
        // Lanczos-2 stretched so its 2-lobe support maps onto |t| < 1. The
        // negative lobes are what make it RESTORING rather than smoothing --
        // and also why `fresh` needs the anti-ringing clamp in main().
        return lanczos2(t * 2.0);
    }

    return catmullRom(t * 2.0);
}

// The MEASU replacement: a wide Gaussian over the same nine taps, giving a
// smooth, hole-free reconstruction for pixels that cannot use history at all --
// the first frame, a reprojection that lands off-screen, and the rare pixel no
// jittered sample came near.
//
// SPLIT OUT OF THE MAIN LOOP 2026-08-20, and this is the single largest saving
// in the pass. It used to be evaluated inside the resample loop for EVERY pixel,
// which is nine extra kernel evaluations -- eighteen exp() calls, since both
// axes go through the Gaussian -- plus the accumulate arithmetic, on a result
// that reaches the screen only in a moving band a pixel or two wide. Now the
// taps are re-fetched instead, and those fetches hit the same texture cache
// lines the main loop just touched. The branch guarding it is not uniform, but
// it is extremely coherent (a screen edge, or nothing at all), and texelFetch
// takes no derivatives so it is legal in non-uniform control flow.
vec3 wideReconstruction(ivec2 blockBase, ivec2 maxCoord, vec2 pLow, vec2 jitterPix, vec2 rcpScale, float fallbackWidth) {
    vec2 tStep = rcpScale / fallbackWidth;
    vec2 tBase = (vec2(blockBase) + 0.5 + jitterPix - pLow) * tStep;

    // Separable, so three weights per axis rather than a pair per tap -- six
    // exp() calls instead of eighteen. Gaussian regardless of the configured
    // shape: this kernel exists to be smooth and hole-free, not sharp, and
    // Lanczos' negative lobes would ring on exactly the disocclusion edges it
    // covers.
    float wx[3];
    float wy[3];
    int cx[3];
    int cy[3];
    for (int k = 0; k < 3; k++) {
        wx[k] = kernelWeight(tBase.x + float(k) * tStep.x, 0.0);
        wy[k] = kernelWeight(tBase.y + float(k) * tStep.y, 0.0);
        cx[k] = clamp(blockBase.x + k, 0, maxCoord.x);
        cy[k] = clamp(blockBase.y + k, 0, maxCoord.y);
    }

    vec3 acc = vec3(0.0);
    float wsum = 0.0;
    for (int j = 0; j < 3; j++) {
        for (int i = 0; i < 3; i++) {
            vec3 c = texelFetch(LowResSampler, ivec2(cx[i], cy[j]), 0).rgb;
            float w = wx[i] * wy[j];
            acc += c * w;
            wsum += w;
        }
    }

    // The wide kernel always has weight on this pixel -- its support covers a
    // full low-res pixel in every direction -- so unlike the narrow one it never
    // actually needs this guard; it is here so a future width change cannot turn
    // it into a divide by zero.
    return acc / max(wsum, WSUM_EPS);
}

// --- Catmull-Rom history resampling (5 bilinear taps) ---
// History is re-fetched at a fractional offset EVERY frame. Doing that with the
// hardware's bilinear filter applies a low-pass filter once per frame, forever,
// to an image that is itself mostly history -- so the blur compounds and is the
// single largest source of softness in any TAA that ignores it. Catmull-Rom is
// an interpolating filter with negative lobes: it passes the sample points
// through unchanged and actively restores the high frequencies bilinear eats.
//
// THE DROPPED CORNERS MUST BE NORMALISED AWAY, and this is not optional here.
// Dropping them removes (w0.x + w3.x) * (w0.y + w3.y) of weight -- both factors
// are negative, so the product is positive and the remaining weights sum to
// slightly UNDER one (about 0.984 at the f = 0.5 worst case). In a plain
// one-shot resample a 1.6% deficit would be invisible. Here the output is fed
// back in as next frame's history, so the deficit compounds geometrically and
// shows up as a progressive ~6% darkening of everything the accumulator
// touches. Dividing by the actual weight sum kills that failure mode outright.
//
// RETURNS ALL FOUR CHANNELS. The alpha carries the write's quantisation
// residual (see the error feedback at the end of main), and it has to travel
// with the colour it belongs to: the residual is the sub-LSB tail of the
// accumulated value, so if the value is reprojected then so is its tail. Taking
// it through the same five taps costs nothing -- the fetches were already
// four-channel.
vec4 sampleHistoryCatmullRom(sampler2D tex, vec2 uv, vec2 texSize, vec2 rcpTexSize) {
    vec2 samplePos = uv * texSize;
    vec2 texPos1 = floor(samplePos - 0.5) + 0.5;
    vec2 f = samplePos - texPos1;

    // With a still camera the motion vector is exactly zero, so this lands on
    // the texel the history was written to and the cubic degenerates to
    // w1 = 1 with every other weight at zero. Taking the single tap then is not
    // an approximation, it is the same number for a fifth of the fetches -- and
    // the branch is coherent, because when the camera is still it is true for
    // the whole screen at once.
    if (all(lessThan(abs(f), vec2(1.0e-4)))) {
        return textureLod(tex, texPos1 * rcpTexSize, 0.0);
    }

    vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
    vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
    vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
    vec2 w3 = f * f * (-0.5 + 0.5 * f);

    vec2 w12 = w1 + w2;
    vec2 offset12 = w2 / w12;

    vec2 texPos0 = (texPos1 - 1.0) * rcpTexSize;
    vec2 texPos3 = (texPos1 + 2.0) * rcpTexSize;
    vec2 texPos12 = (texPos1 + offset12) * rcpTexSize;

    float wA = w0.x  * w12.y;
    float wB = w12.x * w0.y;
    float wC = w12.x * w12.y;
    float wD = w3.x  * w12.y;
    float wE = w12.x * w3.y;

    vec4 result = vec4(0.0);
    result += textureLod(tex, vec2(texPos0.x,  texPos12.y), 0.0) * wA;
    result += textureLod(tex, vec2(texPos12.x, texPos0.y ), 0.0) * wB;
    result += textureLod(tex, vec2(texPos12.x, texPos12.y), 0.0) * wC;
    result += textureLod(tex, vec2(texPos3.x,  texPos12.y), 0.0) * wD;
    result += textureLod(tex, vec2(texPos12.x, texPos3.y ), 0.0) * wE;
    return result / (wA + wB + wC + wD + wE);
}

// Linear depth, up to the same arbitrary scale geom.fsh uses. Minecraft's far
// plane is thousands of times its near plane, so f - n ~ f and the projection
// constants cancel out of any RELATIVE comparison -- which is the only kind
// made of this number.
/**
 * THE DEPTH CONVENTION, FIXED AT EVERY READ. Minecraft 26.2 renders REVERSED --
 * 1.0 at the near plane, 0.0 in the sky -- while 1.21.11, 26.1.2 and 1.20.1 use
 * the ordinary one. Everything below is written for the ordinary one: the
 * dilation's `<` means "nearer", the hand cutoff is a lower bound, linearDepth
 * divides by (1 - d).
 *
 * <p>`1.0 - raw` is EXACT rather than approximate -- for the same planes the two
 * mappings are complements term by term. See VersionCompat#isReversedDepth for
 * the derivation and for the bytecode this was read out of.
 *
 * <p>IT IS AN INVOLUTION, and that is used deliberately below: the unprojection
 * has to hand the RAW value back, because it goes through the real projection
 * matrix, which is the reversed one. Same function, opposite direction.
 */
float flipDepth(float d) {
    return accumInfo.Entity.w > 0.5 ? 1.0 - d : d;
}

/**
 * THE OTHER HALF OF THE DEPTH CONVENTION, AND IT IS A DIFFERENT QUESTION.
 * flipDepth above is about which END of the range is near; this pair is about
 * how WIDE the range is. Minecraft 26.2 on OpenGL calls
 * glClipControl(GL_LOWER_LEFT, GL_ZERO_TO_ONE) and builds its projection with
 * zZeroToOne = true, so its clip-space z runs 0..1 and the window depth this
 * shader samples IS the ndc z. Everywhere else it runs -1..1 and the two differ
 * by the usual affine map.
 *
 * <p>ONLY THE UNPROJECTION MAY ASK. Every comparison in this file works on
 * canonicalised WINDOW depth, where the range is 0..1 on every version; these
 * two are for the one place a depth goes back through a projection matrix and
 * the one place a depth comes back out of one. Reading the range wrong there is
 * not a small error -- see VersionCompat#isZeroToOneDepth for the arithmetic,
 * but the short version is that on 26.2 it unprojected the whole world to a
 * point five centimetres behind the camera.
 */
float depthToNdcZ(float rawDepth) {
    return accumInfo.Jitter.w > 0.5 ? rawDepth : rawDepth * 2.0 - 1.0;
}

float ndcZToDepth(float ndcZ) {
    return accumInfo.Jitter.w > 0.5 ? ndcZ : ndcZ * 0.5 + 0.5;
}

float linearDepth(float d) {
    return 1.0 / (1.0 - min(d, 0.999999));
}

// Inverse of geom.fsh's packDepth16. The rounding is not decoration: the two
// bytes come back as floats that are only approximately k/255, and multiplying
// the high one by 256 magnifies that error into whole units of the low byte.
float unpackDepth16(vec2 p) {
    float v = floor(p.x * 255.0 + 0.5) * 256.0 + floor(p.y * 255.0 + 0.5);
    return exp2(v * (1.0 / 65535.0) * DEPTH_LOG_RANGE);
}

// Inverse of geom.fsh's A-channel packing: the low decimal digit is the
// dilation code (0 = hand, 1..9 = winner + 1) and the rest is the slope in 25
// sqrt-spaced levels. Returned together because both callers that want one
// want the fetch that carries the other, and splitting it into two functions
// would invite a second int(a * 255 + 0.5) that could disagree with this one.
void unpackGeomCode(float a, out int code, out float slope) {
    int v = int(a * 255.0 + 0.5);
    code = v - (v / 10) * 10;
    float s = float(v / 10) * (1.0 / 24.0);
    slope = s * s;
}

// Cheap 3-channel hash for the write dither. Seeded from the jitter so the
// pattern changes every frame -- a fixed pattern would be accumulated into the
// history as a permanent texture instead of averaging out.
vec3 hash33(vec2 p, vec2 seed) {
    vec3 p3 = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yxz + 33.33 + seed.x * 137.0 + seed.y * 271.0);
    return fract((p3.xxy + p3.yxx) * p3.zyx);
}

void main() {
    vec2 size = accumInfo.Params.xy;
    vec2 rcpSize = 1.0 / size;
    vec2 uv = gl_FragCoord.xy * rcpSize;

    // ================== Resample the low-res samples ==================
    vec2 lowSize = accumInfo.LowRes.xy;
    vec2 jitterPix = accumInfo.LowRes.zw;
    vec2 scale = lowSize / size;
    // This output pixel's centre, in low-res pixel units. gl_FragCoord is
    // already the centre (P + 0.5), so no extra half-pixel here.
    vec2 pLow = gl_FragCoord.xy * scale;

    // A low-res texel with integer coords q holds the scene content belonging at
    // the UNJITTERED position q + 0.5 + jitterPix: the projection shifts the
    // rendered image by -jitterNdc (JOML m20 is column 2 row 0, and Minecraft's
    // perspective has clip.w = -z, so ndc.x' = ndc.x - j). Sign verified twice
    // -- measu.fsh subtracts the jitter, this pass adds it, and both follow from
    // that one derivation. Do not "fix" one without the other.
    vec2 anchor = pLow - jitterPix - 0.5;
    ivec2 base = ivec2(floor(anchor)) - 1;
    vec2 frac = anchor - floor(anchor);

    // ============ WHERE THIS PASS'S TIME GOES, MEASURED 2026-08-28 ============
    //
    // Read off the pass timer with a bisection harness that has since been
    // removed, because the readings closed the question rather than opening it.
    // Against a full pass of 0.15 ms: the floor (nearest low-res texel straight
    // out -- rasterisation, the full-resolution write, the prologue) is 0.02 ms;
    // replacing Catmull-Rom's five history fetches with one changed NOTHING, and
    // so did replacing the nine low-res resolve taps with one.
    //
    // Removing THIRTEEN fetches from a pass that makes about twenty is free, so
    // THIS PASS IS ARITHMETIC-BOUND and the fetches hide entirely behind the
    // arithmetic. Fetch reduction is retired as an optimisation direction -- it
    // is what the two rounds before that measurement had been doing, and why
    // neither of them moved the number.
    //
    // The ALU slices that followed found no hot spot either: the clip box costs
    // 0.01, the resample kernel 0.02, the wide reconstruction nothing at all --
    // 0.03 of the remaining 0.13, with the rest spread evenly over the prologue,
    // the addressing, the tent weights, the two reprojection matrices, the
    // entity block, the blend and the write. Halving this pass would mean
    // halving the whole shader, and at 0.22 ms of a 3.7 ms frame the upscale is
    // 6% of the frame. Micro-optimising here is CLOSED as a direction.

    // WHAT THE 4x4 WINDOW ACTUALLY GUARANTEES -- worth writing down, because
    // getting it wrong is a silent sub-pixel bias rather than an obvious bug.
    // The taps sit at distances {-1-f, -f, 1-f, 2-f} low-res pixels from this
    // output pixel, where f = frac. That interval is [-1-f, 2-f], which for
    // f in [0,1) contains [-1, +1] and nothing symmetric beyond it. So the
    // window supports a kernel reaching at most 1.0 LOW-RES pixel.
    //
    // Exceed that and the kernel is truncated on one side only, by an amount
    // that depends on f -- i.e. on where the output pixel falls inside the
    // low-res grid. That is a per-pixel, per-frame directional bias: it would
    // read as shimmer that gets WORSE the wider the kernel, which is exactly
    // the kind of symptom that sends you tuning the wrong constant for a day.
    //
    // Both widths arrive already capped at that limit -- see the header note and
    // TemporalAccumulator#resampleWidth, which owns the cap, the render-scale
    // re-expression and the frame-rate term.
    float width = accumInfo.Kernel.y;
    float shape = accumInfo.Kernel.x;
    // Every shape but the Gaussian has negative lobes, and it is the lobes --
    // not which shape exactly -- that decide whether the anti-ringing clamp and
    // the RGB range it needs have to be paid for. Written as "not Gaussian" so
    // that adding a fourth shape cannot silently skip the clamp.
    bool negativeLobes = shape >= 0.5;

    // The clip box is built from the centred 3x3 SUB-BLOCK of that same 4x4 --
    // no extra fetches. It has to come from the LOW-RES neighbourhood rather
    // than from MEASU: MEASU's output is already interpolated, so a box built
    // from it is systematically narrower than the truth and rejects history
    // that was in fact valid.
    ivec2 lo3 = ivec2(step(vec2(0.5), frac));
    ivec2 maxCoord = ivec2(lowSize) - ivec2(1);

    // Width of the wide reconstruction; only used if this pixel turns out to
    // need it (see wideReconstruction).
    float fallbackWidth = accumInfo.Clamp2.w;
    vec2 rcpScale = 1.0 / scale;

    vec3 acc = vec3(0.0);
    float wsum = 0.0;
    vec3 rgbLo = vec3(1e6);
    vec3 rgbHi = vec3(-1e6);
    vec3 moment1 = vec3(0.0);
    vec3 moment2 = vec3(0.0);
    float boxWsum = 0.0;

    // NINE TAPS, NOT SIXTEEN, AND THE RESULT IS IDENTICAL. Worth the proof,
    // because "just fetch a smaller window" is normally how a subtle sub-pixel
    // bias gets introduced.
    //
    // The 4x4 window's taps sit at distances i - 1 - frac low-res pixels from
    // this output pixel, for i in 0..3 and frac in [0,1). So the outer ring
    // (i = 0 and i = 3) is at |d| >= 1 low-res pixel, ALWAYS -- 1 + frac on one
    // side and 2 - frac on the other.
    //
    // Both kernels are capped at a support of exactly 1.0 low-res pixel, which
    // is `1 / scale` output pixels -- the resample kernel by the min() in
    // TemporalAccumulator#resampleWidth and the fallback by being that cap
    // itself. kernelWeight returns 0 at |t| >= 1. The outer ring therefore
    // contributes exactly zero to both sums, in every configuration, and always
    // did -- twelve of the sixteen texture fetches were being paid for and thrown
    // away.
    //
    // The 3x3 sub-block the clip box needs is the one that survives, and it
    // always contains the four taps that do have weight: the box is centred on
    // whichever low-res texel is nearest (lo3 is 0 or 1 per axis), so it spans
    // either 0..2 or 1..3 and either way includes 1 and 2.
    ivec2 blockBase = base + lo3;

    // Offset of tap (0, 0) from this output pixel, in LOW-RES pixels. Every
    // distance below is built from it: tap (i, j) sits at dBase + (i, j), and
    // multiplying by rcpScale turns that into OUTPUT pixels, which is the unit
    // both kernel widths live in.
    vec2 dBase = vec2(blockBase) + 0.5 + jitterPix - pLow;
    // The tap at (i, j) sits at tBase + vec2(i, j) * tStep, and both are hoisted
    // out of the loop. Written the obvious way, each tap divided by `scale` and
    // then by `width` -- eighteen divides per output pixel for a value whose
    // per-tap part is a constant step.
    vec2 tStep = rcpScale / width;
    vec2 tBase = dBase * tStep;

    // ============ ONE PASS: FETCH, WEIGH, AND THE CLIP BOX ============
    //
    // THE NINE TAPS ARE NO LONGER HELD IN REGISTERS -- 2026-08-28. Holding them
    // was forced by the oriented kernel, whose shape was derived from the
    // neighbourhood, so no weight could be known until every tap had been read.
    // That kernel has been REMOVED: it was measured on 2026-08-27 to work in the
    // minus (+22% fine detail with it switched off), and it had shipped disabled
    // ever since. A feature that is off by measurement is not worth an array of
    // nine vec3 live across a two-thousand-line shader.
    //
    // The kernel weights depend only on the sub-pixel geometry -- tBase and
    // tStep, both known before the first fetch -- so fetch, weigh and accumulate
    // all happen in one visit to each texel. The clip-box statistics ride along
    // with their separable tent weights untouched, and the accumulation order is
    // the same (j, i) it always was, so the result is BIT FOR BIT the old one at
    // the shipping anisotropy of 0. That is the acceptance test for this change:
    // not "looks the same", identical.
    //
    // The texel clamp separates the same way the tent does: three per axis
    // instead of nine two-component clamps.
    float tentX[3];
    float tentY[3];
    int cx[3];
    int cy[3];
    for (int k = 0; k < 3; k++) {
        // Tent weight for the clip statistics, in low-res pixels. Reaches exactly
        // zero at the radius, which is what makes the mean and the variance
        // continuous when the window slides -- see main().
        tentX[k] = max(0.0, 1.0 - abs((dBase.x + float(k)) * (1.0 / BOX_TENT_RADIUS)));
        tentY[k] = max(0.0, 1.0 - abs((dBase.y + float(k)) * (1.0 / BOX_TENT_RADIUS)));
        cx[k] = clamp(blockBase.x + k, 0, maxCoord.x);
        cy[k] = clamp(blockBase.y + k, 0, maxCoord.y);
    }

    // SEPARABLE, BECAUSE THE KERNEL IS ISOTROPIC. A 3x3 window has three
    // distinct x weights and three distinct y weights, not nine independent
    // pairs, and the kernel is a product of the two by construction. Doing it
    // per tap would be eighteen kernel evaluations to produce six numbers.
    //
    // Hoisted above the loop now rather than living in a second pass over the
    // taps -- which is the whole point of removing the oriented kernel. These
    // are bit for bit the weights the pass has always used.
    float kx[3];
    float ky[3];
    for (int k = 0; k < 3; k++) {
        // Distance to this output pixel, normalised by the kernel width and
        // expressed in OUTPUT pixels -- the unit that makes the kernel a
        // super-resolution filter instead of a reconstruction filter.
        kx[k] = kernelWeight(tBase.x + float(k) * tStep.x, shape);
        ky[k] = kernelWeight(tBase.y + float(k) * tStep.y, shape);
    }

    // The nearest texel, and the only one that outlives the loop: the resolve
    // falls back to it when the weights cancel. blockBase is centred by lo3, so
    // index (1, 1) IS the nearest one.
    vec3 tapCentre = vec3(0.0);
    // Band-limited luma of the centre texel, for the shading-change test far
    // below. THE SAME FIVE-TAP CROSS geom.fsh wrote last frame, with the same
    // weights -- the test is a difference between the two, so any disagreement
    // in the filter would appear as a shading change on every pixel at once.
    // Summed inside the loop, so nothing but one vec3 has to stay alive.
    vec3 lumaCross = vec3(0.0);

    for (int j = 0; j < 3; j++) {
        for (int i = 0; i < 3; i++) {
            vec3 c = texelFetch(LowResSampler, ivec2(cx[i], cy[j]), 0).rgb;

            // The cross is taps 1, 3, 5, 7 at weight one and the centre at two;
            // the corners are not in it. Written as a weight rather than as a
            // branch because it is a compile-time constant per iteration.
            bool centre = i == 1 && j == 1;
            bool axial = (i == 1) != (j == 1);
            lumaCross += c * (centre ? 2.0 : (axial ? 1.0 : 0.0));
            if (centre) {
                tapCentre = c;
            }

            float w = kx[i] * ky[j];
            acc += c * w;
            wsum += w;

            float wb = tentX[i] * tentY[j];

            vec3 y = rgb2ycocg(c);
            moment1 += y * wb;
            moment2 += y * y * wb;
            boxWsum += wb;

            // Only a kernel with negative lobes can overshoot, so only it needs
            // the RGB range to clamp against. The flag is a uniform, so the
            // branch is free and it saves six min/max per tap on the Gaussian.
            if (negativeLobes) {
                rgbLo = min(rgbLo, c);
                rgbHi = max(rgbHi, c);
            }
        }
    }

    // The cross summed in the loop above, normalised and reduced to luma. Same
    // five taps, same weights, same divisor as before -- see geom.fsh.
    float lumaCurr = dot(lumaCross * (1.0 / 6.0), LUMA_W);

    // ============== THE ORIENTED KERNEL LIVED HERE, AND IS GONE ==============
    //
    // Removed 2026-08-28 as part of the release cleanup, on the strength of its
    // own acceptance test rather than on taste. It derived an edge direction
    // from a structure tensor over the four 2x2 quadrants and stretched the
    // resample kernel along that edge at constant area. MEASURED IN GAME
    // 2026-08-27: switching it OFF returned +22% fine detail, and it had shipped
    // with a default of 0 ever since -- a feature that is disabled by
    // measurement and that nothing else depends on.
    //
    // What it cost while it sat there disabled: the nine taps had to be held in
    // registers across the whole shader, because a kernel whose shape comes out
    // of the neighbourhood cannot be evaluated until every tap has been read.
    // GPU register allocation is worst-case over all branches, so that array was
    // allocated whether the branch ran or not. With it gone the fetch and the
    // weighting fuse into one loop -- see above.
    //

    // ========= COVERAGE IS NOT THE SAME QUESTION AS THE FILTER SHAPE =========
    //
    // FOUND IN GAME 2026-08-26, and it is the whole cost of the cubic kernel.
    //
    // `wsum` was doing two unrelated jobs. One is normalising the weighted sum,
    // which needs the ACTUAL weights, negative lobes included. The other is
    // answering "did any jittered sample land near this output pixel this
    // frame?" -- which decides alpha, decides the hole fallback, and is a
    // GEOMETRIC question that the filter's sign pattern has no business
    // answering. With an all-positive kernel the two coincide and nobody had to
    // notice. With negative lobes they diverge, badly:
    //
    //   kernel        mean alpha   sd of alpha   worst pixel   wsum <= eps
    //   Gaussian          0.1534        0.0204        0.1996         0.00 %
    //   Catmull-Rom       0.1548        0.1825        0.5604        35.70 %
    //
    // Same MEAN history length -- that much the mass normalisation got right --
    // and a NINE TIMES wider spread around it. Every symptom reported from the
    // game falls out of that one table:
    //
    //  * 35.7% of pixels failed the hole test EVERY FRAME, so a third of the
    //    screen took the nine-fetch wide reconstruction, and took it in a
    //    scattered pattern rather than the coherent screen-edge band the branch
    //    was designed around. That is the "upscale got 1.5x heavier".
    //  * That same wide reconstruction is deliberately BLURRY, sprinkled among
    //    sharp pixels. That is "distant terrain looks dirty, edges smear".
    //  * Where wsum did survive, alpha reached 0.56 -- over half the pixel
    //    replaced by a single aliased frame. That is the shimmer.
    //
    // So coverage gets its own weight sum: the same Gaussian, at the same width,
    // separable and unoriented. Always non-negative, so the hole test means what
    // it says again.
    //
    // IT FEEDS THE HOLE TEST ONLY. alpha keeps using the resolve sum, and that
    // asymmetry is the measured result, not an oversight -- see the note at
    // alpha. "Was this pixel sampled at all" is geometric and the sign pattern
    // has no business in it; "how good is this frame's estimate" is exactly what
    // the resolve weights say, and taking that away costs more than every
    // artifact it fixes.
    //
    // Six exp() on the shapes that need it, none on the Gaussian, where the
    // resolve sum already IS the coverage and reusing it keeps that path bit for
    // bit what it was.
    float cover = wsum;
    if (negativeLobes) {
        float cx = 0.0;
        float cy = 0.0;
        for (int k = 0; k < 3; k++) {
            cx += kernelWeight(tBase.x + float(k) * tStep.x, 0.0);
            cy += kernelWeight(tBase.y + float(k) * tStep.y, 0.0);
        }

        cover = cx * cy;
    }

    // RESOLVED HERE, not three hundred lines further down where it used to be,
    // and that is a register-pressure fix as much as a tidying one: computing it
    // here ends the lifetime of `acc` and of the two anti-ringing bounds instead
    // of carrying six extra live floats across the whole reprojection block, in
    // a shader that already holds nine vec3 taps.
    //
    // The guard is on the MAGNITUDE of wsum, because with negative lobes a sum
    // near zero means the weights cancelled, not that nothing was sampled -- the
    // sampled-nothing case is `cover` above. When they do cancel, the nearest
    // low-res texel is the honest answer and it is already in a register:
    // blockBase is centred by lo3, so index (1,1) IS the nearest texel, and this
    // degenerates to nearest-neighbour rather than to a blur.
    vec3 fresh = abs(wsum) > WSUM_EPS ? acc / wsum : tapCentre;
    // Anti-ringing. Negative lobes let the weighted sum overshoot past the
    // samples that produced it, and on an 8-bit history that shows as
    // dark/bright halos which then accumulate. Clamping to the range of the
    // contributing neighbourhood is the standard fix, and it is skipped for the
    // Gaussian because its weights are all non-negative and the clamp is
    // provably the identity there.
    //
    // MEASURED 2026-08-25, both sides: with this clamp modelled, the cubic's
    // halo beside a thin line on flat background is 0.25 of an 8-bit level --
    // the SAME number the Gaussian scores, i.e. no halo at all -- while the
    // fine-detail gain survives almost untouched (0.435 -> 0.428).
    if (negativeLobes) {
        fresh = clamp(fresh, rgbLo, rgbHi);
    }

    // Every remaining path needs to know whether there is anything to blend
    // against. Hoisted above the reprojection because with no history the motion
    // vector has nothing to reproject INTO and computing it would be waste --
    // this branch is uniform (it is the first frame of a session, a resize, or a
    // mode switch), so the whole screen takes the same side.
    bool noHistory = accumInfo.Params.w < 0.5;

    // --- Reconstruct this pixel's screen-space motion vector from depth ---
    // DEPTH DILATION (FSR2's first pass, "reconstruct & dilate"). Instead of
    // reprojecting by the depth found exactly under this pixel, take the
    // CLOSEST-to-camera depth in the surrounding 3x3 low-res neighbourhood and
    // reproject by THAT texel. Right on an object's silhouette the covering
    // low-res texel is a coin flip between foreground and background, and the
    // two reproject to completely different places; frame to frame the flip
    // alternates, so history is fetched from a different spot each frame, which
    // reads as a shimmering smeared halo tracing every edge. Dilation makes the
    // whole silhouette band consistently follow the FOREGROUND object.
    //
    // The vector must be reconstructed AT the dilated texel, not merely with its
    // depth: pairing a neighbour's depth with this pixel's NDC xy unprojects to
    // a world point that exists nowhere.
    //
    // Depth here is standard GL (0 = near, 1 = far, sky exactly 1.0), NOT
    // reverse-Z, so "closest" is min().
    //
    // ALL OF IT IS SKIPPED WHEN THE CAMERA DID NOT MOVE, and that is exact
    // rather than an approximation. With both matrices and the camera position
    // identical to the previous frame, unprojecting a point and projecting it
    // back through the very same transform returns the point it started from --
    // the jitter included, since it is added before the unprojection and comes
    // back out of the projection unchanged. So mv is exactly zero for every
    // pixel, and the nine depth fetches, the two matrix multiplies and the
    // divides that produce it are pure waste. Params.z carries the flag; it is
    // computed on the CPU by comparing this frame's matrices with the previous
    // ones, so the branch is uniform across the whole screen.
    //
    // Standing still is also when the history resample degenerates to a single
    // tap, so between the two this pass drops from 23 texture fetches per output
    // pixel to 10.
    vec2 mv = vec2(0.0);
    bool cameraStatic = accumInfo.Params.z > 0.5;
    // Where this pixel's surface SHOULD have been in the previous frame's depth
    // buffer, and how steeply the surface is angled here. Both are filled in by
    // the reprojection below and consumed by the disocclusion test; a still
    // camera leaves them at their neutral values, which is correct -- nothing
    // can be disoccluded by a camera that did not move.
    float expectedLin = 0.0;
    float depthSlope = 0.0;
    // Linear depth of the DILATION WINNER this frame, i.e. the surface
    // `expectedLin` describes. The coverage test needs the difference between
    // the two to carry a raw depth back the way the dilated one was carried.
    float dilatedCurrLin = 0.0;

    // ===================== THE HAND IS NOT WORLD GEOMETRY =====================
    //
    // With a shaderpack loaded, Iris cancels vanilla's hand rendering and draws
    // the held item from inside LevelRenderer#renderLevel -- so unlike vanilla,
    // where the hand is drawn afterwards at full resolution and never reaches
    // this pass, it lands in OUR low-res target and goes through the whole
    // chain. Iris parks it at a squashed depth (HandRenderer applies a 0.125
    // z-scale) that no world geometry can reach, which is exactly how
    // handmask.fsh already finds it for frame generation.
    //
    // Reprojecting those pixels is meaningless and visibly wrong. The
    // unprojection puts them a fraction of a block in front of the camera, and
    // a point that close has ENORMOUS parallax: the motion vector comes out
    // huge, history is fetched from somewhere else entirely on the screen, and
    // what gets blended into the hand is the world. That is the reported
    // "the hand looks slightly transparent, with bits of the world in it", and
    // it shows up while jumping, running and flying because those are when the
    // camera moves fastest -- and in the dark because until the ratchet fix
    // (see the write at the end of this file) a dark history could not record
    // the wrong colours it was being handed.
    //
    // The hand is rigidly attached to the camera, so its correct screen-space
    // motion is ZERO for everything except its own bob and swing animation --
    // which no motion vector here could know about anyway, and which the
    // reactive rejection below already exists to catch. So: no reprojection.
    float handMax = accumInfo.Jitter.z;

    // SAMPLED UNCONDITIONALLY, where it used to live inside the reprojection
    // branch below. The hand/world transition test further down has to know
    // whether THIS pixel is the hand on every frame, including the ones that
    // skip reprojection -- a still camera still bobs and swings the hand. Left
    // at its old 1.0 placeholder, every hand pixel would read as world on those
    // frames, the transition test would fire across the whole hand, and the
    // hand would be re-seeded from scratch every frame instead of accumulating.
    //
    // The fetch is not new work in the common case: the moving-camera path
    // already did exactly this. It only appears on the frames that skip
    // reprojection, which are the cheap ones -- they also skip the nine-tap
    // dilation this fetch used to sit in front of.
    float centreDepth = flipDepth(textureLod(DepthSampler, uv, 0.0).r);
    bool isHand = centreDepth < handMax;

    // THIS frame's geometry record, one fetch, read on every path. It replaces
    // the eight-fetch dilation search and the four-fetch slope below, and the
    // slope is why it is fetched outside the reprojection branch: it is the
    // tolerance of the coverage test, and a still camera in front of a tree is
    // exactly where that test is the only thing looking at the depth at all.
    bool geomCurrValid = accumInfo.Entity.z > 0.5;
    vec4 geomCurr = geomCurrValid ? textureLod(GeomCurrSampler, uv, 0.0) : vec4(0.0);

    // Decoded HERE, not inside the reprojection branch, because the SLOPE is
    // needed on the still-camera path too: it is the tolerance of the coverage
    // test, and a still camera in front of a tree is exactly what that test is
    // for. It costs nothing -- the fetch above already happened, and the
    // reprojection branch wanted the code out of the same register anyway.
    int currCode = 4 + 1;
    if (geomCurrValid) {
        unpackGeomCode(geomCurr.a, currCode, depthSlope);
    }
    bool reproject = !noHistory && !cameraStatic && accumInfo.DeltaCam.w >= 0.5 && !isHand;

    if (reproject) {
        vec2 rcpDepthSize = 1.0 / lowSize;
        float depth = centreDepth;
        vec2 depthOffset = vec2(0.0);

        // The dilation deliberately takes the CLOSEST depth in the 3x3, so
        // without the second test here every world pixel within one texel of the
        // hand would dilate onto it and inherit its meaningless reprojection --
        // a one-pixel band of the same artifact tracing the whole silhouette.
        // handMax is 0 without a shaderpack, where depths are never negative, so
        // this costs a comparison that is always true and changes nothing.
        //
        // THE FOUR AXIAL NEIGHBOURS ARE NO LONGER FETCHED on this path either
        // -- 2026-08-28, second revision. They were kept for the local surface
        // SLOPE, which is a different quantity from the dilation winner but is
        // just as much a property of the low-res texel, and geom.fsh now packs
        // it alongside the winner in the same A channel. Four fetches per
        // OUTPUT pixel became zero, and the slope is available on the still
        // path as well, where these four were never fetched at all. They
        // survive in the fallback below, which has no A channel to read.
        //
        // THE 3x3 SEARCH IS NOT REDONE HERE -- 2026-08-28. geom.fsh ran it this
        // frame at LOW resolution and left the winner in its A channel, so what
        // was eight fetches and eight comparisons per OUTPUT pixel is now one
        // fetch of an answer computed once per texel. At a 0.7 render scale that
        // search was being repeated twice per texel, at 0.5 four times.
        //
        // The result is IDENTICAL, not an approximation: same depth buffer, same
        // hand cutoff, same "closest wins" rule, and the fetch below reads the
        // winning texel's RAW depth rather than the log-packed copy, so the
        // reprojection keeps every bit of precision it had.
        //
        // The fallback is not decoration. The geometry pass is skipped entirely
        // when both tests that need it are off (needsGeometryHistory), and
        // without a fallback the dilation would silently vanish there -- which
        // is the shimmering silhouette halo this whole block exists to prevent,
        // reintroduced in a configuration nobody would think to test. The branch
        // is on a uniform, so it costs nothing on either side.
        if (geomCurrValid) {
            int winner = currCode > 0 ? currCode - 1 : 4;
            if (winner != 4) {
                depthOffset = vec2(float(winner - (winner / 3) * 3) - 1.0, float(winner / 3) - 1.0);
                depth = flipDepth(textureLod(DepthSampler, uv + depthOffset * rcpDepthSize, 0.0).r);
            }
        } else {
            float dLeft  = flipDepth(textureLodOffset(DepthSampler, uv, 0.0, ivec2(-1,  0)).r);
            float dRight = flipDepth(textureLodOffset(DepthSampler, uv, 0.0, ivec2( 1,  0)).r);
            float dUp    = flipDepth(textureLodOffset(DepthSampler, uv, 0.0, ivec2( 0, -1)).r);
            float dDown  = flipDepth(textureLodOffset(DepthSampler, uv, 0.0, ivec2( 0,  1)).r);
            float dS;
            dS = flipDepth(textureLodOffset(DepthSampler, uv, 0.0, ivec2(-1, -1)).r); if (dS < depth && dS >= handMax) { depth = dS; depthOffset = vec2(-1.0, -1.0); }
            if (dUp    < depth && dUp    >= handMax) { depth = dUp;    depthOffset = vec2( 0.0, -1.0); }
            dS = flipDepth(textureLodOffset(DepthSampler, uv, 0.0, ivec2( 1, -1)).r); if (dS < depth && dS >= handMax) { depth = dS; depthOffset = vec2( 1.0, -1.0); }
            if (dLeft  < depth && dLeft  >= handMax) { depth = dLeft;  depthOffset = vec2(-1.0,  0.0); }
            if (dRight < depth && dRight >= handMax) { depth = dRight; depthOffset = vec2( 1.0,  0.0); }
            dS = flipDepth(textureLodOffset(DepthSampler, uv, 0.0, ivec2(-1,  1)).r); if (dS < depth && dS >= handMax) { depth = dS; depthOffset = vec2(-1.0,  1.0); }
            if (dDown  < depth && dDown  >= handMax) { depth = dDown;  depthOffset = vec2( 0.0,  1.0); }
            dS = flipDepth(textureLodOffset(DepthSampler, uv, 0.0, ivec2( 1,  1)).r); if (dS < depth && dS >= handMax) { depth = dS; depthOffset = vec2( 1.0,  1.0); }

            // ONE-SIDED DIFFERENCES, AND THE MINIMUM OF THE TWO SIDES. A
            // central difference straddles a silhouette and reports the JUMP as
            // the slope, which would inflate the tolerance to infinity at
            // exactly the edges the disocclusion test exists for. Taking the
            // smaller of the two sides picks the one still on this surface.
            // (Standard in SVGF-family filters, and the same reasoning as the
            // dilation right above.)
            //
            // ONLY THE FALLBACK COMPUTES THIS NOW. geom.fsh evaluates the same
            // expression, per low-res texel instead of per output pixel, and
            // the decode above has already filled depthSlope in from its A
            // channel on the path that has one.
            float linCentre = linearDepth(centreDepth);
            float gx = min(abs(linearDepth(dRight) - linCentre), abs(linCentre - linearDepth(dLeft)));
            float gy = min(abs(linearDepth(dDown) - linCentre), abs(linCentre - linearDepth(dUp)));
            depthSlope = max(gx, gy) / max(linCentre, 1.0e-4);
        }

        // The surface `expectedLin` will describe, kept for the coverage test.
        dilatedCurrLin = linearDepth(depth);

        // The winning texel's own UV, in full-res normalized space.
        vec2 dilatedUv = uv + depthOffset * rcpDepthSize;

        // DEPTH 1.0 MUST STILL BE REPROJECTED. The guard here used to be
        // `depth < 1.0`, i.e. "skip the sky", which is wrong twice over.
        //
        // Wrong for the sky itself: a point at infinity does not move when the
        // camera translates, but it very much moves when the camera TURNS, and
        // leaving mv at zero makes the accumulator read history from the pixel's own
        // position while the sky slides underneath it. That smears, it just smears
        // something smooth and low-contrast, so nobody sees it.
        //
        // Wrong, and visibly so, for DISTANT HORIZONS. Its LOD terrain is drawn
        // beyond the vanilla far plane, so in this depth buffer it lands at exactly
        // 1.0 and the old guard classified detailed terrain as sky. MEASURED with
        // the motion-vector map (2026-08-14, since removed with the rest of the
        // diagnostic modes): the LOD region came back solid blue, meaning no
        // reprojection at all, which is exactly the reported smear behind LODs while
        // walking.
        //
        // Unprojecting at the far plane is the right approximation for both. The
        // rotational component -- all of the screen motion at that distance -- comes
        // out exact, and the translational parallax it gets wrong is already
        // negligible at the far plane and smaller still beyond it. The epsilon keeps
        // the unprojection off the exact plane where w collapses.
        {
            depth = min(depth, 0.999999);
            // BOTH ENDS OF THIS SUBTRACTION MUST LIVE IN THE SAME SPACE, and that
            // is the single most expensive thing to get wrong in this shader.
            //
            // The depth buffer was rendered WITH jitter, so the texel at position q
            // holds the scene that belongs at the unjittered position q + jitter.
            // Undoing that is what the "+ Jitter.xy" below does: it turns this
            // texel's own coordinate into the unjittered coordinate of the geometry
            // it actually shows. The unprojected point therefore corresponds to
            // `dilatedUv + Jitter.xy * 0.5`, NOT to `dilatedUv`.
            //
            // Projecting that point through the previous camera gives its
            // unjittered position in the previous frame -- both matrices are
            // unjittered. So the motion vector is the difference between two
            // UNJITTERED positions, and subtracting the raw `dilatedUv` instead
            // leaves a residual of exactly -jitter/2.
            //
            // That residual is not a small error. It is a fresh sub-pixel offset
            // EVERY FRAME, so a perfectly still camera re-fetches its history from
            // a different place each frame and re-filters it through Catmull-Rom
            // each time. Over the ~13 frames this accumulator retains, that is a
            // box blur roughly two output pixels wide, applied on top of whatever
            // the resample kernel produced -- which is why it also made the kernel
            // width look irrelevant, and why the image visibly shook while standing
            // still. Measured: 3.3x softer than the spatial path alone.
            vec2 ndcXY = dilatedUv * 2.0 - 1.0 + accumInfo.Jitter.xy;
            // BACK TO RAW, AND INTO THE PLATFORM'S OWN CLIP RANGE. Everything
            // above works in the canonical convention, but this value is about to
            // go through InvViewProjCurr, and that matrix is the one the frame was
            // actually rendered with -- reversed where the platform is, and 0..1
            // where the platform is. flipDepth undoes the first, depthToNdcZ the
            // second; getting either wrong unprojects to a point that is not on
            // this ray at all.
            float ndcZ = depthToNdcZ(flipDepth(depth));

            vec4 posH = accumInfo.InvViewProjCurr * vec4(ndcXY, ndcZ, 1.0);
            vec3 camRelPos = posH.xyz / posH.w;

            // Same world point, as the previous camera saw it. Minecraft renders
            // camera-relative, which is why the camera translation is added here
            // rather than being baked into either matrix.
            vec3 prevRelPos = camRelPos + accumInfo.DeltaCam.xyz;
            vec4 prevClip = accumInfo.ViewProjPrev * vec4(prevRelPos, 1.0);
            if (prevClip.w > 0.0) {
                vec2 prevUnjittered = (prevClip.xy / prevClip.w) * 0.5 + 0.5;
                vec2 currUnjittered = dilatedUv + accumInfo.Jitter.xy * 0.5;
                mv = currUnjittered - prevUnjittered;
                // The SAME projection also says what depth the previous frame
                // should have recorded there. It costs one divide, and it is
                // the whole input to the disocclusion test -- no second
                // unprojection, no second matrix.
                // AND BACK AGAIN: prevClip came out of ViewProjPrev, so its ndc
                // z carries BOTH halves of the platform's own convention -- its
                // range and its direction. ndcZToDepth undoes the range, flipDepth
                // the direction, and what is left is the canonical window depth
                // the disocclusion test compares against a record written through
                // the same canonicalisation in geom.fsh.
                expectedLin = linearDepth(flipDepth(ndcZToDepth(prevClip.z / prevClip.w)));
            }
        }
    }

    // ================= A1: REAL MOTION VECTORS FOR ENTITIES ================
    //
    // Everything above reconstructs motion from DEPTH, which assumes the
    // surface under this pixel is nailed to the world. For a mob, a player, a
    // dropped item, an arrow or a minecart that assumption is simply false, and
    // the vector it produces describes the BACKGROUND the entity happens to be
    // standing in front of. The history it fetches is a picture of that
    // background, which the accumulator then either smears into a trail or
    // discards -- ghosting one way, lost super-resolution the other.
    //
    // EntityVelocity.java splats the true screen-space motion of every moving
    // entity into a low-res field on the CPU side, where Minecraft hands out
    // each entity's previous position for free. See that file for why this is
    // possible here and not in FSR or DLSS, which have to be given the field by
    // the engine.
    //
    // ---------------- WHY THE VECTOR HAS TO WIN, NOT JUST EXIST -------------
    //
    // The splat is one vector per entity over its screen-space BOUNDING BOX,
    // and a bounding box is fatter than a silhouette. Around every entity there
    // is a rim of background pixels the box covers but the entity does not, and
    // for those the camera vector is right and the entity vector is wrong. The
    // same applies inside the box wherever the rigid-translation approximation
    // breaks down -- a walking mob's limbs, a rotating boat.
    //
    // So the entity vector is treated as a CANDIDATE and has to earn the pixel.
    // Both candidates are probed with a single bilinear history fetch and
    // scored by how far the history they land on sits from this pixel's own
    // neighbourhood mean; the entity wins only by a clear margin. On the
    // entity's body the camera vector points at unrelated background and loses
    // heavily; on the rim it points at the very background that is still there
    // and wins. The test costs two taps and needs no depth, no second target
    // and no silhouette -- and it is the same "pick the candidate whose colours
    // agree" arbitration FSR3 uses to choose between its two interpolation
    // sources.
    //
    // On a match, expectedLin is cleared. It was computed from the CAMERA
    // reprojection, so against an entity that moved it describes a depth this
    // pixel was never at, and the disocclusion test below would fire on every
    // moving entity. The existing `expectedLin > 0.0` guard then skips it,
    // which is the correct answer: the disocclusion question has already been
    // answered by choosing this vector.
    if (accumInfo.Entity.x > 0.5 && reproject) {
        vec4 ev = textureLod(EntityVelSampler, uv, 0.0);
        // All four channels zero is the cleared value, and the encoder is
        // forbidden from producing it -- that is what stands in for the mask
        // channel RGBA8 has no room for.
        if (any(greaterThan(ev, vec4(0.0)))) {
            float range = accumInfo.Entity.y;
            vec2 unit = vec2(
                dot(ev.rg, vec2(255.0 * 256.0, 255.0)) * (1.0 / 65535.0),
                dot(ev.ba, vec2(255.0 * 256.0, 255.0)) * (1.0 / 65535.0)
            );
            vec2 mvEntity = (unit * 2.0 - 1.0) * range;

            // The neighbourhood mean, in the same YCoCg luma the moments are
            // accumulated in. moment1 is not normalised until much further
            // down, so it is divided here rather than reordering the pass.
            float meanY = moment1.x / max(boxWsum, 1e-5);
            float errCam = abs(rgb2ycocg(textureLod(HistorySampler, uv - mv, 0.0).rgb).x - meanY);
            float errEnt = abs(rgb2ycocg(textureLod(HistorySampler, uv - mvEntity, 0.0).rgb).x - meanY);
            if (errEnt < errCam * ENTITY_WIN_MARGIN) {
                mv = mvEntity;
                expectedLin = 0.0;
            }
        }
    }

    vec2 prevUv = uv - mv;

    // ============ WAS THIS SURFACE VISIBLE LAST FRAME AT ALL? =============
    //
    // The question every temporal upsampler is built around, and the one this
    // pass could not previously ask. Everything it needs is already in hand:
    // `expectedLin` says where this pixel's surface was in the previous camera,
    // and geom.fsh recorded where the previous frame's nearest surface actually
    // was. If the recorded one is CLOSER, something was in front of us and the
    // history at prevUv belongs to that something.
    //
    // THE COMPARISON IS RELATIVE, not absolute. A Minecraft view spans four
    // orders of magnitude of depth; a fixed threshold is meaningless at one end
    // or the other. This is the role Akeley separation plays in FSR2 -- the
    // smallest depth gap that can be trusted to mean "two different objects" --
    // stated as a fraction rather than as a float-format property, because the
    // log encoding has already made relative error uniform.
    //
    // ONLY THE OCCLUSION DIRECTION IS TESTED. The other sign -- the previous
    // frame being FARTHER than expected -- means an object has appeared rather
    // than been revealed, and telling that apart from ordinary reprojection
    // error needs evidence this test does not have. The clip box and the
    // reactive rejection already cover it, more slowly.
    float disocclusion = 0.0;
    float coverFlicker = 0.0;
    float lumaPrev = -1.0;
    bool geomValid = accumInfo.Reject.z > 0.5 && !noHistory;
    if (geomValid) {
        vec2 prevUvClamped = clamp(prevUv, vec2(0.0), vec2(1.0));
        vec4 geom = textureLod(GeomPrevSampler, prevUvClamped, 0.0);
        // A is a PAIR of codes, not a flag: the low decimal digit is 0 for the
        // hand and 1..9 for world (which of the 3x3 won the dilation), and the
        // rest is that texel's slope, which this side does not use. Testing
        // `< 0.5` here, as this line once did, would read almost every world
        // texel as the hand.
        int prevCode;
        float prevSlopeUnused;
        unpackGeomCode(geom.a, prevCode, prevSlopeUnused);
        bool prevWasHand = prevCode == 0;

        // ============ THE HAND IS A DISOCCLUDER LIKE ANY OTHER =============
        //
        // A = 0 marks the hand. The depth comparison below cannot be run
        // against it -- Iris parks the held item at a squashed depth no world
        // geometry can reach, so it would report a spectacular disocclusion for
        // the whole silhouette whether or not anything actually changed.
        //
        // But SKIPPING the test, which is what this branch used to do, answers
        // the wrong question. The hand covers world, and it MOVES: it bobs
        // while walking, swings when used, and jumps when the held item
        // changes. A world pixel the hand was covering last frame reads history
        // that is literally the hand's colour, and nothing here rejected it --
        // so the hand smeared a coloured trail across the world behind its own
        // silhouette. That is a disocclusion in the plainest sense: the surface
        // under this pixel was not visible last frame, something was in front
        // of it.
        //
        // The test that needs no depth at all is the TRANSITION. Hand and world
        // are two disjoint sets of pixels; if this pixel belongs to one of them
        // now and belonged to the other last frame, the history at prevUv
        // describes the other thing, and no amount of depth arithmetic is going
        // to make it usable. Full rejection, both directions -- the reverse
        // case is the hand swinging in over fresh world, whose history is the
        // world it just covered, and that one used to show as the world
        // bleeding through the hand.
        //
        // Gated by the same Reject.x knob as the depth test below, deliberately:
        // turning "consider occlusion" off has to turn ALL of it off, or the
        // rollback stops being a rollback.
        if (prevWasHand != isHand) {
            disocclusion = accumInfo.Reject.x;
        } else if (!prevWasHand) {
            lumaPrev = geom.b;
            // RAW, i.e. this texel's own depth last frame. The disocclusion
            // test below wants the DILATED one and reconstructs it; the
            // coverage test wants exactly this. See the layout note in
            // geom.fsh for why the record stopped storing the dilated value.
            float prevRawLin = unpackDepth16(geom.rg);
            if (accumInfo.Reject.x > 0.0 && expectedLin > 0.0) {
                // THE PREVIOUS FRAME'S DILATED DEPTH, IN ONE FETCH. `expectedLin`
                // is where the DILATION WINNER's surface should have been, so
                // the previous-frame side has to be dilated the same way or the
                // two sides describe different surfaces -- that requirement has
                // not changed, only where the number comes from. prevCode names
                // the neighbour that won there, and that neighbour's raw depth,
                // one texel away in this same record, IS the dilated depth,
                // bit for bit. The centre case costs no fetch at all.
                float prevLin = prevRawLin;
                int prevWinner = prevCode - 1;
                if (prevWinner != 4) {
                    vec2 off = vec2(float(prevWinner - (prevWinner / 3) * 3) - 1.0, float(prevWinner / 3) - 1.0);
                    prevLin = unpackDepth16(textureLod(
                        GeomPrevSampler,
                        clamp(prevUvClamped + off / lowSize, vec2(0.0), vec2(1.0)),
                        0.0).rg);
                }
                float rel = (expectedLin - prevLin) / max(expectedLin, 1.0e-4);
                float tol = DISOCC_BASE + DISOCC_SLOPE * depthSlope;
                disocclusion = accumInfo.Reject.x * smoothstep(tol, tol * 3.0, rel);
            }

            // ============== COVERAGE FLICKER (alpha-tested content) ==========
            //
            // MEASURED 2026-08-28, and this is what it is for. Distant leaves
            // came out of the accumulator denser and flatter than at native --
            // the gaps between the needles filled in. Three candidate causes
            // were tested against screenshots and two died: the mip bias moved
            // the result by 2.8% (so LOD is not it, and the bias does reach the
            // foliage), and rendering at scale 1.0 was no better but slightly
            // WORSE, which rules out sampling density. Setting the jitter
            // amplitude to zero brought the pattern back completely.
            //
            // So the mechanism is the alpha test. Coverage is decided per
            // low-res sample as a hard in/out, the jitter moves that sample
            // every frame, and thirteen frames of history average leaf against
            // gap into something in between. Nothing in the pass could see it:
            // the disocclusion test above is gated on expectedLin, which only
            // exists while the camera moves, and standing still in front of a
            // tree is exactly when this is most visible.
            //
            // The evidence is already in hand -- the same log depth, this frame
            // against last -- so the test is a subtraction. Where the depth
            // under a pixel keeps changing between frames while nothing is
            // moving, that pixel's coverage is unstable, and averaging it is
            // what destroys the pattern. Raise reactivity there: shorter
            // history, closer to the current frame, pattern preserved.
            //
            // THE FIRST VERSION OF THIS TEST READ ZERO, and the reason is worth
            // keeping. It compared the two DILATED depths, because that is what
            // the record stored. Dilation is a min over the 3x3: on a wall of
            // needles every neighbourhood contains a leaf, so the dilated depth
            // is that leaf's depth in every texel and every frame, rock steady,
            // while the raw depth under each texel flips between leaf and sky.
            // The min filter had removed the signal a whole pass before the
            // subtraction could see it. CONFIRMED IN GAME 2026-08-28: at 100%
            // strength the coverage map came back black over foliage -- one of
            // the two failures its own note named. geom.fsh now stores raw depth
            // and reconstructs the dilated one from the winner code, so both
            // tests get the quantity they actually want.
            //
            // WHAT IT COSTS, stated because it is not free and not foliage-only:
            // every silhouette flickers under jitter, a block edge included, and
            // on a block edge that average is the anti-aliasing. So this is a
            // trade, it has a strength knob, and the knob starts where the sweep
            // put it rather than at "on".
            if (accumInfo.Reject.w > 0.0) {
                // Standing still the two frames share a texel and this is
                // simply "did the depth under this pixel change". While the
                // camera moves, the previous side was fetched along the DILATED
                // reprojection, so the current side is carried back by the same
                // displacement the dilated surface underwent -- exact for a
                // rigid surface, and free, since both terms are already here.
                float refRaw = linearDepth(centreDepth)
                             + (expectedLin > 0.0 ? expectedLin - dilatedCurrLin : 0.0);
                float rel = abs(refRaw - prevRawLin) / max(max(refRaw, prevRawLin), 1.0e-4);
                // The jitter moves the sample point inside the texel every
                // frame even with a still camera, so on an angled surface the
                // raw depth changes by about one texel of gradient with nothing
                // happening at all. That is what the slope allowance pays for,
                // and the ceiling is what keeps a needle wall -- where the
                // slope is itself a leaf-to-sky jump -- from paying itself out
                // of the test. See the constants.
                float tol = min(COVER_START_REL + COVER_SLOPE * depthSlope, COVER_TOL_MAX);
                coverFlicker = accumInfo.Reject.w * smoothstep(tol, tol * COVER_FULL_MUL, rel);
            }
        }
    }

    // --- The three ways a pixel can end up with no usable history ---
    // Gathered into ONE place so the wide reconstruction that serves all of them
    // has a single call site: it is nine texture fetches and eighteen exp()
    // calls, and inlining it three times would triple that code for branches
    // that are mutually exclusive anyway.
    //
    //   noHistory  first frame, resize, mode switch -- uniform, whole screen
    //   offScreen  reprojection left the frame; expected in a thin band at the
    //              screen edges while turning, and nowhere else
    //   no weight  no jittered sample landed near this output pixel this frame,
    //              so `fresh` would be whatever one stray sample says
    //
    // The first two have nothing to blend and return outright; the third has
    // history but no fresh estimate, so the reconstruction stands in for `fresh`
    // and the normal blend continues.
    // A DISOCCLUDED PIXEL IS IN THE SAME POSITION AS AN OFF-SCREEN ONE -- there
    // is no history worth reading -- but it arrives on a RAMP rather than as a
    // yes or no, and switching hard at some point on that ramp would pop as the
    // band swept across the screen. So the wide reconstruction is blended in by
    // the same ramp: at full disocclusion the pixel is a pure spatial
    // reconstruction, which is exactly what the off-screen path returns.
    bool offScreen = any(lessThan(prevUv, vec2(0.0))) || any(greaterThan(prevUv, vec2(1.0)));
    // Asked of COVERAGE, not of the resolve sum -- see the note in pass two.
    // Answered by the resolve sum it fired on a third of the screen every frame
    // and turned this branch from a screen-edge band into scattered noise.
    bool noWeight = !(cover > WSUM_EPS);

    if (noHistory || offScreen || noWeight || disocclusion > 0.0) {
        vec3 wide = wideReconstruction(blockBase, maxCoord, pLow, jitterPix, rcpScale, fallbackWidth);
        if (noHistory || offScreen) {
            // Alpha is the quantisation residual, and there is no accumulation
            // here to carry one: this pixel is starting over. 0.5 is the encoded
            // zero -- see the write at the end.
            fragColor = vec4(wide, 0.5);
            return;
        }

        fresh = noWeight ? wide : mix(fresh, wide, disocclusion);
    }

    vec4 histSample = sampleHistoryCatmullRom(HistorySampler, prevUv, size, rcpSize);
    vec3 hist = histSample.rgb;

    // --- Clip volume, with its tightness scaled by camera motion ---
    // A converged history is the whole point of this pass, and the previous
    // design kept throwing it away: the box is rebuilt every frame from a
    // neighbourhood that itself RIDES ALONG WITH THE JITTER, so a correctly
    // converged value periodically falls outside it and gets clipped back to
    // the current frame. Accumulation could never build up past a couple of
    // frames.
    //
    // When the camera is still, history is already perfectly aligned and the
    // clamp has nothing useful to do, so the box is widened. When the camera
    // moves, reprojection error and stale content are real, so it tightens.
    //
    // It does NOT relax to no rejection at all, which an earlier draft called
    // for. A still camera in Minecraft still has moving water, leaves, torches,
    // mobs and particles -- removing the clamp entirely trails all of them in
    // the exact situation where the player is most able to see it. Hence a
    // floor rather than zero.
    // MOTION IS MEASURED PER FRAME, SO THE THRESHOLD HAS TO BE TOO.
    //
    // mv is a displacement between two frames, so the same real camera speed
    // produces three times the value at 100 fps that it does at 300. Comparing
    // that against a fixed 1-pixel threshold made the whole motion response
    // frame-rate dependent: on a slower machine an ordinary walking pan already
    // read as "full motion", collapsed the clip box to the plain low-res AABB,
    // and the image went soft -- while the same pan on a fast machine stayed in
    // the gentle part of the ramp. Scaling the threshold by the frame time makes
    // the ramp a function of SPEED, which is what it was always meant to be.
    float motionPx = length(mv * size);
    float motionFull = accumInfo.Clamp.z * max(accumInfo.Clamp2.y, 0.05);
    float motionRamp = smoothstep(0.0, motionFull, motionPx);
    float clipGamma = mix(accumInfo.Clamp.x, accumInfo.Clamp.y, motionRamp);

    float rcpBoxWsum = 1.0 / max(boxWsum, 1e-5);
    moment1 *= rcpBoxWsum;
    moment2 *= rcpBoxWsum;
    vec3 stddev = sqrt(max(moment2 - moment1 * moment1, vec3(0.0)));

    // THE BOX MUST BE ABLE TO EXCEED THE LOW-RES NEIGHBOURHOOD, and this is the
    // difference between an anti-aliaser and a super-resolver.
    //
    // The previous form intersected with the AABB (`max(boxLo, ...)`), which
    // hard-capped history to the min/max of the nine low-res samples. But
    // resolving detail finer than the render resolution means producing values
    // that are NOT in that range: a bright line one output pixel wide falls
    // between low-res samples, so every one of them reads as a partial, greyed
    // blend of line and background. The true value sits above all nine. The
    // accumulation would reconstruct it correctly over a few frames, and the
    // clamp then pulled it straight back down to the low-res maximum, every
    // frame, forever.
    //
    // Measured consequence: narrowing the kernel raised sharpness only until it
    // hit the MEASU level (161-163 vs MEASU's 161) and then stopped dead,
    // regardless of kernel width -- the signature of a hard ceiling rather than
    // a filter limit.
    //
    // So the statistical term WIDENS the neighbourhood instead of capping it.
    // gamma = 1 reproduces the plain neighbourhood range; above that, history is
    // allowed to sit outside it by a margin proportional to the local standard
    // deviation -- large exactly where a thin high-contrast feature lives, near
    // zero on flat surfaces where straying would just be ghosting. Since gamma is
    // already scaled down by camera motion, the widening applies mostly to a
    // still camera, where history is trustworthy. (Hable's temporal-supersampling
    // notes reach the same conclusion: expand the box with the neighbours rather
    // than clamping to them, or thin features never survive the frames that miss
    // them.)
    // ================== WHY THE BOX IS NO LONGER A MIN/MAX ==================
    //
    // It used to be [min - pad, max + pad] over the nine taps, with the moments
    // taken unweighted over the same nine. Both of those are DISCONTINUOUS in
    // the jitter, and that is the residual shaking that survived the soft clamp
    // on 2026-08-20.
    //
    // The window slides. The taps are chosen by `blockBase`, which is derived
    // from `anchor = pLow - jitterPix - 0.5`, so as the jitter moves the sample
    // grid the block re-centres on whichever texel is now nearest. It has to:
    // the samples themselves moved, and the resample kernel must follow them.
    // But that means the nine texels feeding the statistics are a DIFFERENT nine
    // from one frame to the next.
    //
    // A resample kernel does not care -- taps arriving or leaving do so with
    // zero weight, so the sum is continuous. min() and max() care enormously:
    // one texel entering the window can redefine an extremum outright, so the
    // box JUMPS. The unweighted mean jumped too, by a ninth of the difference.
    // The output then tracks that jumping boundary, at exactly the rate the
    // clamp strength allows -- which is why softening the clamp reduced the
    // shaking without ending it.
    //
    // So the box is now built from statistics that are continuous by
    // construction: a tent-weighted mean and variance, where the tent reaches
    // zero at BOX_TENT_RADIUS, i.e. exactly where taps enter and leave. A tap
    // crossing the window boundary now arrives with weight zero, the same way
    // the resample kernel already worked.
    //
    // The min/max part is re-expressed in the same currency -- BOX_RANGE_SIGMA
    // standard deviations -- so the box keeps the width it had (that constant is
    // calibrated to the expected half-range of nine samples) while the geometry
    // stops stepping. This is Salvi's variance clipping, and stability is the
    // exact reason the literature prefers it over an AABB.
    vec3 boxCentre = moment1;
    vec3 boxExtents = max(stddev * (BOX_RANGE_SIGMA + max(clipGamma - 1.0, 0.0)), vec3(BOX_MIN_EXTENT));
    vec3 histY = rgb2ycocg(hist);
    vec3 histClipped = ycocg2rgb(clipToAABB(histY, boxCentre, boxExtents));

    // SOFT CLAMP -- this is what stops the still-camera shimmer.
    //
    // The clip box is built from the low-res samples, and those samples MOVE
    // WITH THE JITTER: every frame the box sits somewhere slightly different.
    // A hard projection onto its surface therefore makes the output TRACK A
    // MOVING BOUNDARY, and it does so no matter how small the blend factor is.
    // That is why the shimmer survived every experiment: it is invariant to
    // kernel width (alpha 0.15 -> 0.0025 changed nothing), to the dither
    // (off changed nothing) and to the box width -- none of them touch this
    // path. Diagnostic 5 pinned it down: with jitter disabled the box stops
    // moving and the image goes completely still.
    //
    // Pulling history only PART of the way toward the clipped value turns that
    // hard snap into an exponential approach. The per-frame excursion drops by
    // the strength factor, while a genuinely stale history is still rejected --
    // just over a few frames instead of one.
    //
    // The strength ramps to full with camera motion, because in motion the
    // history really can be wrong (reprojection error, disocclusion) and the
    // box is the only thing that catches it. At rest it drops to the floor
    // rather than to zero: a still camera in Minecraft still has water, leaves,
    // torches, mobs and particles, and those need rejecting too. The floor is a
    // config knob so it can be measured instead of guessed.
    //
    // --- REACTIVE REJECTION: the exception that makes the soft clamp affordable ---
    //
    // The soft clamp above protects super-resolution, and it protects ghosting
    // just as well: content the reprojection cannot follow -- particles, water,
    // fire, torch flicker, mobs, swaying leaves, none of which Iris supplies
    // motion vectors for -- is now rejected over several frames instead of one,
    // and that is a trail. The old answer was to tighten the clip box globally,
    // which pays for those pixels with every other pixel on screen: a tight box
    // is exactly what stops thin features from ever converging.
    //
    // So decide PER PIXEL instead, from evidence that is already computed. The
    // useful quantity is how far history sits from the neighbourhood mean,
    // measured in the neighbourhood's own STANDARD DEVIATIONS -- relative to the
    // local spread, so it carries no absolute contrast scale, and NOT relative to
    // the box, whose width moves with the frame rate. See the constants for why
    // that distinction was the difference between this term rejecting particles
    // and this term re-arming the shimmer below 100 fps.
    //
    //   <= 5 sigma   the widest box this pass ever builds. A super-resolved thin
    //                feature lives here -- the box pad is proportional to the
    //                same spread and is largest exactly where such features are
    //                -- so the soft clamp that stopped the shaking is kept.
    //   >= 15 sigma  history disagrees with the whole neighbourhood by three
    //                times that. A flame, a particle or a mob that was not there
    //                last frame does that; resolved detail does not.
    //
    // This is the stateless half of FSR2's reactive mask. The half that is NOT
    // reproduced is its temporal aggregation, deliberately: that would be a
    // feedback term, and every failure this shader has ever had came from one.
    //
    // The floor is what keeps it honest on flat surfaces, where the deviation
    // collapses to eight-bit quantisation noise and any ratio at all would be
    // enormous. See REACTIVE_MIN_SIGMA.
    vec3 reactUnit = abs(histY - boxCentre) / max(stddev, vec3(REACTIVE_MIN_SIGMA));
    float reactive = smoothstep(REACTIVE_START_SIGMA, REACTIVE_FULL_SIGMA, max(reactUnit.x, max(reactUnit.y, reactUnit.z)));

    // ===================== SHADING CHANGE (FSR 3.1) =======================
    //
    // The rejection above compares HISTORY against the neighbourhood, and
    // history is a temporal average -- so after an abrupt change it only
    // disagrees by the fraction of the jump the average has taken on so far,
    // and the term ramps up over several frames. Comparing the previous FRAME
    // instead sees the whole jump immediately. Same decision, roughly five to
    // ten times sooner, which is the difference between a trail behind a
    // torch flicker or a wave and no trail at all.
    //
    // It is a separate signal and not a replacement: this one knows nothing
    // about whether history is stale, only that the shading moved.
    //
    // MEASURED IN SIGMA, and that is the whole reason it is safe. The two
    // frames sample the scene at different jitter phases, so on any textured
    // surface their lumas differ by roughly the local gradient even when
    // nothing changed -- an absolute threshold would fire on every wall the
    // moment the camera moved, and it would fire hardest on exactly the
    // high-frequency content this pass exists to accumulate. Dividing by the
    // neighbourhood's own spread cancels that: misalignment cannot produce a
    // difference much beyond one sigma, while a light going out produces many.
    if (accumInfo.Reject.y > 0.0 && lumaPrev >= 0.0) {
        float shadeUnit = abs(lumaCurr - lumaPrev) / max(stddev.x, SHADE_MIN_SIGMA);
        float shadeReact = smoothstep(SHADE_START_SIGMA, SHADE_FULL_SIGMA, shadeUnit);
        reactive = max(reactive, accumInfo.Reject.y * shadeReact);
    }

    // The coverage term joins the same max(): all three are answers to "is this
    // history describing what is under this pixel now", and taking the largest
    // is the same rule the shading change already follows. It is NOT added into
    // the clip box or fed back anywhere -- it only shortens this pixel's memory
    // this frame, which keeps it stateless like everything else here.
    reactive = max(reactive, coverFlicker);

    float clampStrength = mix(accumInfo.Clamp2.x, 1.0, max(max(motionRamp, reactive), disocclusion));
    hist = mix(hist, histClipped, clampStrength);

    // Stateless blend -- see the header. wsum is in units of "kernel peaks
    // landed on this pixel", so strength is directly comparable across kernel
    // shapes as long as both peak at 1.0, which kernelWeight() guarantees.
    //
    // wsum MUST be floored at zero first. With the Lanczos shape every weight
    // can be negative (all four taps on an axis landing in the negative lobes),
    // and a negative wsum makes alpha negative -- which turns the mix() below
    // from an interpolation into an EXTRAPOLATION away from history. That is a
    // feedback path with gain above one: it would show up as expanding bright
    // or dark blotches that survive across frames, and it would only appear on
    // the Lanczos half of the A/B, which is exactly the kind of asymmetry that
    // gets misread as "Lanczos is unstable" rather than as a bug.
    // WHY THE IMAGE IS SHARP STANDING STILL AND SOFT WHILE MOVING, and what this
    // term does about it.
    //
    // With a still camera mv is exactly zero, so the history is re-fetched at
    // the pixel it was written to: Catmull-Rom at a zero fractional offset is
    // the identity, and nothing is lost. The moment the camera moves, that fetch
    // lands between texels and the history is RE-FILTERED, every frame, on an
    // image that is itself mostly history. In steady state the contrast the loop
    // can hold at a given frequency is alpha / (1 - (1 - alpha) * R), where R is
    // what one resample leaves of it: at alpha 0.15 and a typical R of 0.85 near
    // Nyquist that is 0.54, i.e. the panning image can hold only half the
    // detail the still one does. That is the whole of the reported effect, and
    // no amount of clamp tuning touches it.
    //
    // Shortening the history in motion attacks it directly, because the loss
    // compounds once per retained frame: the same arithmetic at alpha 0.35 gives
    // 0.78. The cost is honest -- fewer frames averaged means more of the single
    // frame's aliasing shows while moving -- but aliasing in motion is what
    // native rendering looks like, and it is the trade every TAA that stays
    // sharp in motion makes.
    float strength = accumInfo.Kernel.z * mix(1.0, max(accumInfo.Clamp2.z, 0.05), motionRamp);
    // THE RESOLVE SUM, and deliberately NOT the coverage that the hole test
    // uses -- the two questions split here and only here.
    //
    // Driving alpha from coverage instead was tried on 2026-08-26 and MEASURED,
    // because it looked like the tidier answer: it does flatten alpha's spread
    // back to the Gaussian's exactly. It also destroys the pass. Fine detail
    // fell from 0.424 to 0.207, i.e. below the Gaussian the cubic was supposed
    // to beat.
    //
    // The reason is worth stating, because it is the mechanism of the whole
    // upscaler: a large wsum means a jittered sample landed CLOSE to this output
    // pixel, so this frame's estimate of it is a good one. Weighting good
    // estimates more heavily than poor ones is how many sparse frames turn into
    // one sharp image. Replacing wsum with a shape-independent coverage severs
    // exactly that correlation and leaves an ordinary temporal average.
    //
    // The alpha spread this leaves (sd 0.171 against the Gaussian's 0.020) is
    // therefore not a defect to be normalised away. Measured on its own it costs
    // nothing: frame-to-frame wobble is 0.52 of an 8-bit level against the
    // Gaussian's 0.54, i.e. slightly BETTER. What actually hurt in game was the
    // hole test, fixed above.
    float wsumPositive = max(wsum, 0.0);
    float alpha = wsumPositive / (wsumPositive + strength);

    // ALPHA IS PER FRAME, BUT GHOSTING IS SEEN PER SECOND.
    //
    // alpha ~ 0.09 means history decays with a time constant of about eleven
    // FRAMES. At 300 fps that is 37 ms and invisible; at 100 fps it is 110 ms,
    // and anything the reprojection cannot follow -- mobs, items, particles,
    // water, leaves, all of which Iris gives no motion vectors for -- smears for
    // three times as long AND moves three times as far per frame while doing it.
    // The trail length in pixels goes with the square of the frame time, which is
    // why the artifacts appear to switch on below some frame rate rather than
    // degrading gently.
    //
    // Re-basing alpha onto a reference frame duration makes the history decay
    // over a fixed number of MILLISECONDS instead: at high frame rates it keeps
    // more frames (which is free quality, the frames exist anyway), at low ones
    // fewer. Clamp2.y carries dt / dtRef, already clamped on the Java side.
    //
    // The exponent form is the correct one and not an approximation: keeping
    // (1 - alpha) as the per-frame retention, the retention over a stretch of
    // time t is (1 - alpha)^(t/dtRef), so alpha' = 1 - (1 - alpha)^(dt/dtRef).
    float frameScale = accumInfo.Clamp2.y;
    if (frameScale > 0.0) {
        alpha = 1.0 - pow(max(1.0 - alpha, 0.0), frameScale);
    }

    // A newly revealed pixel has to take the current frame outright, and the
    // stateless blend gets there on its own: history weight goes to zero. This
    // is also the whole of FSR2's "accumulation speed-up after disocclusion" --
    // it needs a per-pixel counter for it because its blend factor is stateful,
    // and this one is not.
    alpha = mix(alpha, 1.0, disocclusion);

    // The hand keeps a short memory no matter what the frame rate would allow --
    // see HAND_ALPHA_FLOOR. Applied AFTER the frame-rate re-basing on purpose:
    // the floor is a statement about how much wrong history the hand may hold,
    // and that is a number of frames' worth of error, not a duration.
    if (isHand) {
        alpha = max(alpha, HAND_ALPHA_FLOOR);
    }

    vec3 result = mix(hist, fresh, alpha);

    // Stochastic rounding on write. The history target is RGBA8 (no float
    // format exists in this Minecraft's TextureFormat), so one LSB is 1/255 and
    // any per-frame increment below that rounds to zero.
    //
    // ================= WHY THIS IS A RATCHET, NOT A STALL =================
    //
    // The old note here said accumulation "stalls at a level that looks like
    // early convergence", and with a STILL camera that is exactly what happens:
    // mv is zero, Catmull-Rom is the identity, nothing else touches the history,
    // and it simply freezes. Harmless enough that the dither was measured off on
    // 2026-08-14.
    //
    // The moment the camera moves it stops being a stall and becomes a one-way
    // loss, because two things then act on the history every frame and the
    // rounding treats them differently:
    //
    //   the resample    Catmull-Rom at a fractional offset takes a fixed
    //                   FRACTION of the local contrast off, every frame, always
    //                   in the same direction. Coherent, so it accumulates until
    //                   it crosses the LSB threshold, and then it lands.
    //   the correction  alpha * (fresh - hist) puts that detail back. NOT
    //                   coherent: `fresh` is a sparse jittered estimate whose
    //                   error changes sign with the jitter phase, so successive
    //                   corrections cancel each other long before their sum
    //                   crosses the threshold.
    //
    // Round-to-nearest therefore PASSES THE BLUR AND DELETES THE REPAIR. In a
    // bright scene the correction is several LSB and lands on its own. At night
    // with no light sources, where the lighting has multiplied the whole texture
    // down to a couple of LSB of contrast, it never does -- and there is no
    // floor to the decay, because the blur has no fixed point except a flat
    // field.
    //
    // MEASURED with tools/Ratchet.java, which runs this exact loop on the CPU
    // (render scale 0.70, 120 fps, 25% texture contrast, camera panning 0.11
    // output pixels per frame): at a mean level of 0.04 the MTF of a 6-pixel
    // feature goes 0.78 -> 0.36 -> 0.19 -> 0.00 by frame 128. Every trace of the
    // texture is gone in about a second. The same run at 0.50 sits flat at 0.75;
    // so does the dark run with the quantisation removed. The clip box is
    // innocent -- disabling it changes the dark numbers not at all.
    //
    // ==================== WHAT THE DITHER HAS TO BE ======================
    //
    // TPDF, and at full width. Uniform noise over +/- half an LSB -- what this
    // line used to add, despite the old comment calling it TPDF -- removes only
    // the BIAS of the rounding; the error left over is still correlated with the
    // signal, and it recovers the dark run only to 0.68. The difference of two
    // independent uniforms is triangular over +/- one LSB, which makes the mean
    // AND the variance of the rounding error independent of the signal, and it
    // recovers 0.78 -- the un-quantised number. The two hashes were checked for
    // exactly that independence: correlation -0.001, and their difference has
    // variance 2/12 to four digits.
    //
    // ======================= AND ONLY WHERE NEEDED ========================
    //
    // Noise everywhere is what got the dither switched off, and for a real
    // reason: it is added to the colour that REACHES THE SCREEN, not only to the
    // stored history, and MCAS then sharpens it into crawling grain.
    //
    // So gate it on the one question that decides whether it is needed: can this
    // pixel's per-frame increment survive round-to-nearest? That increment is on
    // the order of alpha times the local spread, and both are already in hand,
    // so the test costs nothing.
    //
    // Measured cost of the gate on a bright scene: it opens on 21% of pixels --
    // the flat ones, where there is no detail to lose and MCAS's dead zone
    // refuses to amplify what it adds -- and the MTF is unchanged to three
    // digits, standing still and panning alike. The 2026-08-14 A/B that switched
    // the dither off was taken on textured daylight, which is precisely where
    // this gate is shut.
    //
    // ================ AND WHY ERROR FEEDBACK IS BETTER STILL ==============
    //
    // A dither buys an unbiased mean by ADDING NOISE. There is a way to get the
    // same unbiased mean and add nothing: keep the part that the rounding threw
    // away and put it back on the next frame. That is error feedback -- noise
    // shaping -- and it is what a good audio requantiser does instead of
    // dithering blind.
    //
    // The residual lives in the HISTORY'S ALPHA, which this pass has never used
    // for anything. That is deliberate and it is the ONE exception to this
    // shader's standing rule against feedback terms, so it is worth being exact
    // about why it is not the mistake that broke the shader three times:
    //
    //   * it is bounded by construction, to half an eight-bit level. The two
    //     designs that destabilised stored an accumulated WEIGHT, which has no
    //     bound and which the next frame's blend factor was derived FROM;
    //   * NOTHING READS IT BUT THE ROUNDING. It reaches no clamp, no alpha, no
    //     clip box -- there is no path by which it can change a decision, only
    //     the last bit of a number;
    //   * it is reset to zero wherever history is (first frame, disocclusion,
    //     off-screen), so it cannot survive a scene change.
    //
    // Stored as 0.5 + e*255, so the encoded zero is 0.5 and the eight bits of
    // alpha resolve the residual to 1/255 OF A LEVEL -- two orders finer than
    // the thing it is correcting.
    //
    // It is applied as a single LUMA offset rather than per channel, for the
    // plain reason that there is one spare channel and not three. That is also
    // where the loss is: the ratchet is a contrast phenomenon, tools/Ratchet.java
    // measures it as an MTF of luma, and adding the same number to r, g and b
    // moves luma by exactly that number and hue by nothing.
    int writeMode = int(accumInfo.Clamp.w + 0.5);
    float residual = 0.5;
    if (writeMode == WRITE_FEEDBACK) {
        // Carried in from the previous frame, resampled with the colour it
        // belongs to. Clamped because Catmull-Rom has negative lobes and could
        // otherwise hand back more than a level.
        // Faded out with the history it belongs to. A newly revealed pixel is
        // not continuing an accumulation, so there is no rounding error of one
        // to carry -- and this is what makes "reset wherever history is" true
        // for all three cases and not just the two that return early.
        float carry = clamp((histSample.a - 0.5) * (1.0 / 255.0), -1.0 / 255.0, 1.0 / 255.0);
        result += carry * (1.0 - disocclusion);

        // What the hardware is about to do to this value. The unorm8 conversion
        // is round-to-nearest of clamp(c, 0, 1) * 255, so this is not a model of
        // it, it is the same arithmetic.
        vec3 clamped = clamp(result, 0.0, 1.0);
        vec3 stored = floor(clamped * 255.0 + 0.5) * (1.0 / 255.0);
        float e = dot(clamped, LUMA_W) - dot(stored, LUMA_W);
        residual = clamp(0.5 + e * 255.0, 0.0, 1.0);
    } else if (writeMode == WRITE_DITHER || writeMode == WRITE_DITHER_10) {
        // TEN BITS, 2026-09-27. The history can be GL_RGB10_A2 -- same 32 bits
        // per pixel, a step four times finer -- and then everything below is
        // counted in 1/1023 levels instead of 1/255. The ratchet is not gone at
        // ten bits, only four times slower (tools/Ratchet.java bits10: plain
        // rounding, night, slow pan, coarse 0.75 -> 0.70 over 600 frames), so
        // the gate stays; what changes is that the noise it adds is a quarter
        // of the DISPLAY's step and cannot reach the screen as grain.
        float levels = writeMode == WRITE_DITHER_10 ? 1023.0 : 255.0;
        float incrementLsb = alpha * stddev.x * levels;
        float ditherGain = 1.0 - smoothstep(DITHER_LSB_LO, DITHER_LSB_HI, incrementLsb);
        if (ditherGain > 0.0) {
            vec3 tpdf = hash33(gl_FragCoord.xy, accumInfo.Jitter.xy)
                      - hash33(gl_FragCoord.xy + 71.3, accumInfo.Jitter.yx + 0.37);
            result += tpdf * (ditherGain / levels);
        }
    }

    fragColor = vec4(result, residual);
}
