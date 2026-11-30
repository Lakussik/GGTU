#version 330

// Denoiser for noise this mod DID NOT MAKE: the stochastic sampling a shaderpack
// does for screen-space reflections, soft shadows, volumetric light and ambient
// occlusion. Those arrive already baked into the world colour we are handed, at
// the render resolution, and the upscale then magnifies them.
//
// ===================== WHAT CAN AND CANNOT BE SEPARATED =====================
//
// Worth stating plainly, because it bounds what this pass is allowed to promise.
// In a SINGLE frame, sampling noise on a surface and the surface's own texture
// are the same thing: two neighbouring texels of one block differ, and nothing
// in that frame says whether the difference came from the albedo or from a ray
// that happened to miss. The only true discriminator is TIME -- noise changes
// every frame, texture does not -- and that discriminator already has an owner
// here: accumulate.fsh averages ten-odd frames and removes exactly the part that
// is temporally incoherent.
//
// So this pass is deliberately NOT a general denoiser. It removes fluctuation
// BELOW A CONTRAST THRESHOLD and leaves everything above it alone, which catches
// the case the temporal path is worst at -- a moving camera, where the history is
// short by design (motionAccumScale) and there are not enough frames to average.
// Above the threshold it does nothing at all, and it must not: that is where the
// block texture lives, and, on the temporal path, where the ALIASING that carries
// sub-Nyquist detail lives too. Widening the threshold past texture contrast
// would hand back the super-resolution this mod exists to produce.
//
// ============================ WHY BEFORE THE UPSCALE ========================
//
// The noise is generated at the render resolution, so at this point one blotch
// is one texel and a +/-2 texel support covers it. After the upscale the same
// blotch is 1/scale times wider and would need a proportionally wider, and
// costlier, filter to reach the same result. Running here also costs half the
// pixels, and it feeds BOTH paths -- MEASU on the classic one, and on the
// temporal one both the resample and the clip-box statistics, so a quieter
// neighbourhood tightens the box and rejects noisy history as well.
//
// =============================== THE FILTER ==============================
//
// One a-trous iteration with two rings (stride 1 and stride 2), edge-stopped on
// depth and on colour -- the standard cross-bilateral, with SVGF's depth term.
uniform sampler2D ColorSampler;
// Low-res depth, NEAREST. CANONICALISED at every read to 0 near, 1 far, sky
// exactly 1.0 -- which is what this Minecraft gives on 1.21.11, 26.1.2 and
// 1.20.1, and the opposite of what 26.2 gives. See flipDepth().
uniform sampler2D DepthSampler;

layout(std140) uniform DenoiseInfo {
    // xy = low-res size, z = strength on GEOMETRY 0..1, w = strength on the SKY.
    vec4 Params;
    // x unused -- it carried the diagnostic mode until the modes were removed
    //     for the release; the slot stays so the std140 layout does not shift,
    //     and the CPU writes 0.0 into it,
    // y = 1 when this Minecraft's depth buffer is REVERSED (1 near, 0 far),
    // z = how hard to protect STRUCTURED content inside the sky region from the
    //     sky's wide gate, 0..1. 0 restores the old behaviour exactly. See the
    //     Distant Horizons note below -- LOD terrain arrives here at depth 1.0.
    // w unused.
    vec4 Params2;
} denoiseInfo;

/**
 * THE DEPTH CONVENTION, and on this pass it was not a subtlety: with 26.2's
 * reversed buffer the sky read as 0.0, the sky test never fired once, and a
 * player who turned both strengths to 100 % saw nothing change -- which is how
 * the reversal was found at all. `1.0 - raw` is exact; see
 * VersionCompat#isReversedDepth.
 */
float flipDepth(float d) {
    return denoiseInfo.Params2.y > 0.5 ? 1.0 - d : d;
}

layout(location = 0) out vec4 fragColor;

// Half-width of the colour gate, as (floor + slope * local level), before the
// strength multiplier. Lighting noise scales with the light that produced it, so
// most of this is relative; the floor is what keeps the gate from collapsing to
// nothing in a dark scene, and it is deliberately small -- a night texture holds
// only a couple of levels of contrast, and a gate wider than that would flatten
// it. See the night-decay note in accumulate.fsh for how little there is to
// spend down there.
//
// ============================ HALVED 2026-08-21 ============================
//
// Reported: with a shaderpack, distant sea lost its anti-aliasing and broke into
// staircases and blocky pixels. Measured with tools/Ratchet.java, which runs the
// low-res chain and this filter exactly as they run here, on content at 6%
// contrast -- which is what a distant wave field is, once the light has been
// multiplied through it:
//
//   strength   coarse detail   fine detail (above the low-res Nyquist)
//   0.0        0.839           0.276
//   0.2        0.787  (-6%)    0.282  (0%)
//   0.4        0.599  (-29%)   0.181  (-34%)
//
// At 25% contrast -- ordinary stone texture close up -- the same run loses 2-3%
// at 0.4, which is why the gate looked safe when it was written and why the
// first draft of these constants shipped at twice this width.
//
// Two things make the loss read as staircases rather than as softness. A
// bilateral is piecewise constant by construction: below the gate it flattens a
// gradient into plateaus with hard steps between them, and those steps are one
// LOW-RES texel wide, so the upscale hands them to the screen at 1/scale pixels
// each. And halving the amplitude of the wave field halves what the accumulator
// has left to resolve, so the temporal anti-aliasing that was hiding the rest
// has less to work with.
//
// So the constants are halved and the pass now ships OFF. The slider still
// reaches the old behaviour at the top of its range, but the setting a player
// lands on by default no longer costs a third of the detail in exactly the
// content that shows it worst.
const float COLOUR_FLOOR = 0.002;
const float COLOUR_SLOPE = 0.05;

// ======================= AND THE SKY, WHICH IS NOT THAT ======================
//
// Everything above is a compromise forced by ONE fact: in a single frame, on a
// SURFACE, noise and texture are the same thing, so the gate has to stay below
// texture contrast and therefore below most of the noise as well.
//
// At depth 1.0 that fact does not hold. Nothing was rendered there. There is no
// albedo, no block texture, no sub-Nyquist aliasing carrying detail the
// accumulator could resolve -- the entire high-frequency content of those pixels
// was put there by a shaderpack's stochastic sampling: dithered volumetric fog,
// ray-marched clouds, god rays. That is the reported artifact ("with Solas,
// Complementary, Photon the fog and clouds go very grainy and pixelated"), and
// it is the one place in the frame where a wide gate costs nothing that exists.
//
// So the sky gets its own strength and its own, much wider gate. WHAT IT MUST
// STILL RESPECT is the cloud's own silhouette: a cloud edge against open sky is
// real content, and it is high contrast -- so the gate is wide, not infinite,
// and a bilateral with a colour gate keeps exactly the edges that exceed it.
//
// The DEPTH term needs no special case and that is worth knowing rather than
// assuming: every sky tap sits at the same depth, so the term is neutral among
// them, while a tap that lands on GEOMETRY beside a sky pixel has a linear depth
// four orders of magnitude smaller and is rejected outright. The silhouette
// between the sky and the world holds by itself.
const float SKY_COLOUR_FLOOR = 0.020;
const float SKY_COLOUR_SLOPE = 0.30;

// ============ AND DISTANT HORIZONS IS "SKY" TOO, WHICH IT IS NOT ============
//
// The paragraph above rests on "nothing was rendered there". That is true of the
// vanilla sky and FALSE of the LOD terrain, for a reason that is invisible from
// this shader: Distant Horizons renders into its OWN colour and depth targets
// and then composites COLOUR ONLY into Minecraft's frame -- read in DH 3.3.0's
// fade/blaze/vanilla_fade.fsh, which writes fragColor and never touches depth,
// and whose own "isGround" test treats Minecraft's far depth as "nothing drawn".
//
// So every LOD pixel arrives here at depth 1.0, passes the sky test, and gets a
// gate fifteen times wider than the one geometry gets -- 0.02 + 0.30*level
// against 0.002 + 0.05*level. A 13-tap bilateral at that width over terrain is
// not a denoiser, it is a blur, and that is the 2026-09-20 report: the grain
// went and the LODs went soft with it. ONE KNOB WAS DOING TWO JOBS.
//
// Depth cannot separate them -- both are exactly 1.0 -- so STRUCTURE does. What
// a shaderpack's stochastic sampling puts in the sky is high-frequency and
// small: fog and cloud grain run a few percent of the local level. What DH puts
// there is terrain, and a grass/stone/water boundary is tens of percent. So the
// gate is ramped back toward the geometry one as the local relative range grows,
// which leaves flat grainy fog with the wide gate it needs and hands structured
// content the narrow gate that protects it.
//
// ⛔ AND AMPLITUDE IS THE WRONG DISCRIMINATOR. FAILED ACCEPTANCE 2026-09-20.
//
// The first version of this guard measured the RELATIVE RANGE over the inner
// cross and called a large range "structure", on the reasoning that fog grain
// runs a few percent of the local level while a terrain boundary runs tens. In
// game with Solas and Complementary the grain did not go: their fog dithering is
// HIGH CONTRAST, so it cleared the threshold, was classified as structure, and
// protected itself from the very filter that exists to remove it. Amplitude
// cannot separate the two, and no position of the ramp could have -- the
// distributions overlap.
//
// FREQUENCY CAN, and the taps to measure it are already being fetched. Grain is
// decorrelated from one texel to the next, so its spread does not grow as the
// neighbourhood widens: the range over the radius-2 cross is the same as over
// the radius-1 cross. Structure -- a ramp, a hillside, a block edge -- keeps
// growing, because neighbouring texels belong to the same feature.
//
//   coherence = range(radius 1) / range(radius 2)
//     ~1.0   the spread stopped growing      -> NOISE, give it the wide gate
//     ~0.5   the spread doubled with radius   -> RAMP, give it the narrow one
//
// This is scale-free in CONTRAST as well as in level, which is the whole point:
// it gives the same answer for a pack that dithers gently and one that dithers
// hard, and that is exactly where the amplitude test broke.
//
// THE RAMP POSITION IS STILL A SETTING (Params2.z, 0 restores the plain sky
// gate), because how coherent a given pack's fog is remains a property of the
// pack. What changed is WHAT the setting slides along.
const float SKY_COHERENCE_RAMP = 0.62;
const float SKY_COHERENCE_NOISE = 0.92;
// What counts as "no geometry". The far plane is exactly 1.0 in this buffer;
// the epsilon is for the case where a driver hands back the nearest representable
// value below it rather than the value itself.
const float SKY_DEPTH = 0.999999;
// How far a tap may sit from the plane through this pixel, as a multiple of the
// depth change the local gradient predicts for that offset. Below 1 even a flat
// surface would reject its own neighbours; 3 tolerates the curvature and the
// gradient's own one-texel error while still stopping dead at a silhouette.
const float DEPTH_TOLERANCE = 3.0;
// Added to that prediction so a surface facing the camera dead-on, where the
// gradient is zero, still tolerates something. Relative to the pixel's own
// linear depth, so it means the same thing at every distance.
const float DEPTH_FLOOR = 0.02;
// The four inner DIAGONALS, and now the only taps this pass still fetches in a
// loop. The four inner axis taps are handled separately because their depth was
// read to build the gradient; the four OUTER axis taps left this array on
// 2026-09-20, when the coherence test started reading their colour and the loop
// would otherwise have fetched it a second time. They are written out after the
// loop instead -- same taps, same weights, same total fetches.
const ivec2 REMAINING_TAPS[4] = ivec2[4](
    ivec2(-1, -1), ivec2( 1, -1), ivec2(-1,  1), ivec2( 1,  1)
);

// Linear depth, up to a constant factor -- and the factor cancels, because every
// use below is a RATIO of two of these.
//
// For a standard perspective projection view-space z is n*f / (f - d*(f - n)),
// and Minecraft's near plane is four orders of magnitude closer than its far
// plane, so f - n is f to well within what an eight-bit image could show. That
// leaves 1 / (1 - d), with no projection uniforms to pass in and nothing to keep
// in sync with the world render.
float linearDepth(float d) {
    return 1.0 / max(1.0 - d, 1.0e-6);
}

// One tap, weighted and accumulated. Split out because the tap pattern below is
// no longer a single loop: the four axis neighbours have had their depth fetched
// already, to build the gradient, and re-reading it inside a loop was four
// texture fetches per pixel spent on numbers this shader was already holding.
void addTap(vec3 ct, float lzt, ivec2 offset, float ringWeight, vec3 c0, float lz0, vec2 grad, float rcpColour, inout vec3 acc, inout float wsum) {
    // Depth: how far this tap sits from the plane through the centre, measured
    // against the change the gradient predicts for that offset. Scale-free, so
    // it behaves the same on a wall two blocks away and on terrain at the far
    // plane.
    float predicted = abs(grad.x * float(offset.x)) + abs(grad.y * float(offset.y)) + DEPTH_FLOOR * lz0;
    float depthUnit = abs(lzt - lz0) / (DEPTH_TOLERANCE * predicted);

    // Colour: the widest single-channel difference, so a tap that matches in
    // luma but not in hue is still rejected. This is the gate that decides noise
    // from texture, and everything this pass is allowed to do rests on it
    // staying narrow.
    vec3 diff = abs(ct - c0);
    float colourUnit = max(max(diff.r, diff.g), diff.b) * rcpColour;

    float w = ringWeight * exp(-depthUnit * depthUnit - colourUnit * colourUnit);
    acc += ct * w;
    wsum += w;
}

void main() {
    vec2 size = denoiseInfo.Params.xy;
    ivec2 centre = ivec2(gl_FragCoord.xy);
    ivec2 maxCoord = ivec2(size) - ivec2(1);

    vec3 c0 = texelFetch(ColorSampler, centre, 0).rgb;
    float d0 = flipDepth(texelFetch(DepthSampler, centre, 0).r);
    float lz0 = linearDepth(d0);

    // Which of the two filters this pixel gets -- see the sky section above.
    // Decided per pixel from the depth that is already in hand, so the pass stays
    // one dispatch and the two regions cannot disagree about where they meet.
    bool sky = d0 >= SKY_DEPTH;
    float strength = sky ? denoiseInfo.Params.w : denoiseInfo.Params.z;
    // Either half can be switched off on its own, and then its pixels must come
    // out BIT-IDENTICAL rather than merely similar: with the geometry half at 0
    // this is the whole screen except the sky, and a filter that "does almost
    // nothing" over the whole screen is exactly the kind of cost nobody can find
    // later.
    if (strength <= 0.0) {
        fragColor = vec4(c0, 1.0);
        return;
    }

    // ============================ THE TAP PATTERN ============================
    //
    // Thirteen taps, and the shape of them is where this pass spends its budget,
    // so it is worth stating what each group buys.
    //
    //   the full inner 3x3   catches speckle, and is what keeps the result from
    //                        looking like a box blur wherever the outer taps are
    //                        rejected. All eight are needed: dropping the
    //                        diagonals makes the filter anisotropic on exactly
    //                        the diagonal block edges Minecraft is full of.
    //   four axis taps at 2  reach across a blotch, which is what ambient
    //                        occlusion and reflection noise actually look like.
    //                        The DIAGONALS of that ring are the ones dropped:
    //                        they are the farthest taps, the most likely to be
    //                        rejected on depth anyway, and the inner ring
    //                        already covers their direction.
    //
    // That is 26 texture fetches where the first draft took 38 -- the four outer
    // diagonals, and four depth reads of the axis neighbours that had already
    // been read to build the gradient.
    ivec2 left  = ivec2(max(centre.x - 1, 0), centre.y);
    ivec2 right = ivec2(min(centre.x + 1, maxCoord.x), centre.y);
    ivec2 down  = ivec2(centre.x, max(centre.y - 1, 0));
    ivec2 up    = ivec2(centre.x, min(centre.y + 1, maxCoord.y));

    float lzL = linearDepth(flipDepth(texelFetch(DepthSampler, left, 0).r));
    float lzR = linearDepth(flipDepth(texelFetch(DepthSampler, right, 0).r));
    float lzD = linearDepth(flipDepth(texelFetch(DepthSampler, down, 0).r));
    float lzU = linearDepth(flipDepth(texelFetch(DepthSampler, up, 0).r));
    vec2 grad = vec2(lzR - lzL, lzU - lzD) * 0.5;

    float level = dot(c0, vec3(0.25, 0.5, 0.25));

    // FETCHED ONCE, HERE, rather than inline in the four addTap calls below:
    // the structure guard needs them and so do the taps, and reading them twice
    // would be four texture fetches per pixel spent on numbers already held.
    // The tap calls are unchanged in every other respect.
    vec3 cL = texelFetch(ColorSampler, left,  0).rgb;
    vec3 cR = texelFetch(ColorSampler, right, 0).rgb;
    vec3 cD = texelFetch(ColorSampler, down,  0).rgb;
    vec3 cU = texelFetch(ColorSampler, up,    0).rgb;

    // THE OUTER AXIS RING, LIFTED OUT OF THE TAP LOOP. These four are taps in
    // their own right and were always fetched; hoisting them lets the coherence
    // test below read them for free, and the loop underneath takes them back as
    // arguments rather than re-fetching. The fetch count is UNCHANGED.
    ivec2 left2  = ivec2(max(centre.x - 2, 0), centre.y);
    ivec2 right2 = ivec2(min(centre.x + 2, maxCoord.x), centre.y);
    ivec2 down2  = ivec2(centre.x, max(centre.y - 2, 0));
    ivec2 up2    = ivec2(centre.x, min(centre.y + 2, maxCoord.y));
    vec3 c2L = texelFetch(ColorSampler, left2,  0).rgb;
    vec3 c2R = texelFetch(ColorSampler, right2, 0).rgb;
    vec3 c2D = texelFetch(ColorSampler, down2,  0).rgb;
    vec3 c2U = texelFetch(ColorSampler, up2,    0).rgb;

    // IS THIS REALLY SKY, OR IS IT DISTANT HORIZONS? See the note above -- both
    // land at depth 1.0 and only structure tells them apart.
    //
    // Measured on the five-point cross, in RELATIVE terms, so it means the same
    // thing in a bright noon sky and in a dim one: stochastic fog grain is a few
    // percent of the local level, a terrain boundary is tens of percent.
    //
    // The guard is a SETTING (Params2.z, 0 disables it and restores the old
    // behaviour exactly), because where fog ends and a hillside begins depends on
    // the pack and on the view distance.
    float skySigma = SKY_COLOUR_FLOOR + SKY_COLOUR_SLOPE * level;
    float geoSigma = COLOUR_FLOOR + COLOUR_SLOPE * level;
    float baseSigma = geoSigma;
    if (sky) {
        float guard = denoiseInfo.Params2.z;
        if (guard <= 0.0) {
            baseSigma = skySigma;
        } else {
            // DOES THE SPREAD GROW WITH THE NEIGHBOURHOOD? That is the whole
            // test -- see the note at SKY_COHERENCE_RAMP for why the amplitude
            // version of it failed in game.
            float lumaL = dot(cL, vec3(0.25, 0.5, 0.25));
            float lumaR = dot(cR, vec3(0.25, 0.5, 0.25));
            float lumaD = dot(cD, vec3(0.25, 0.5, 0.25));
            float lumaU = dot(cU, vec3(0.25, 0.5, 0.25));
            float lo1 = min(min(lumaL, lumaR), min(min(lumaD, lumaU), level));
            float hi1 = max(max(lumaL, lumaR), max(max(lumaD, lumaU), level));

            float luma2L = dot(c2L, vec3(0.25, 0.5, 0.25));
            float luma2R = dot(c2R, vec3(0.25, 0.5, 0.25));
            float luma2D = dot(c2D, vec3(0.25, 0.5, 0.25));
            float luma2U = dot(c2U, vec3(0.25, 0.5, 0.25));
            // The OUTER range is taken over both rings, so it can only be wider
            // than the inner one and the ratio stays in [0,1] by construction --
            // no clamp, and no case where a lucky outer sample inverts the test.
            float lo2 = min(lo1, min(min(luma2L, luma2R), min(luma2D, luma2U)));
            float hi2 = max(hi1, max(max(luma2L, luma2R), max(luma2D, luma2U)));

            float range1 = hi1 - lo1;
            float range2 = hi2 - lo2;
            // A dead-flat neighbourhood has no answer to give and must not be
            // handed a loud one: both ranges are then quantisation noise, and
            // their ratio is arbitrary. Below one eight-bit level the pixel is
            // treated as plain sky, which is what it looks like.
            float coherence = range2 > (1.0 / 255.0) ? range1 / range2 : 1.0;
            // 1 = the spread stopped growing (noise), 0.5 = it doubled (a ramp).
            // So STRUCTURE is the LOW end, and the ramp runs backwards.
            float structure = guard * (1.0 - smoothstep(SKY_COHERENCE_RAMP, SKY_COHERENCE_NOISE, coherence));
            baseSigma = mix(skySigma, geoSigma, structure);
        }
    }

    float colourSigma = strength * baseSigma;
    float rcpColour = 1.0 / max(colourSigma, 1.0e-5);

    vec3 acc = c0;
    float wsum = 1.0;

    // Inner ring, axis: depth already in hand from the gradient above.
    addTap(cL, lzL, ivec2(-1,  0), 1.0, c0, lz0, grad, rcpColour, acc, wsum);
    addTap(cR, lzR, ivec2( 1,  0), 1.0, c0, lz0, grad, rcpColour, acc, wsum);
    addTap(cD, lzD, ivec2( 0, -1), 1.0, c0, lz0, grad, rcpColour, acc, wsum);
    addTap(cU, lzU, ivec2( 0,  1), 1.0, c0, lz0, grad, rcpColour, acc, wsum);

    // Inner ring, diagonals -- the only taps whose colour is not already held.
    for (int k = 0; k < 4; k++) {
        ivec2 offset = REMAINING_TAPS[k];
        ivec2 tap = clamp(centre + offset, ivec2(0), maxCoord);
        vec3 ct = texelFetch(ColorSampler, tap, 0).rgb;
        float lzt = linearDepth(flipDepth(texelFetch(DepthSampler, tap, 0).r));
        addTap(ct, lzt, offset, 1.0, c0, lz0, grad, rcpColour, acc, wsum);
    }

    // Outer axis ring at half weight -- the a-trous B3 weighting reduced to what
    // two rings of it need. WRITTEN OUT rather than looped because the coherence
    // test above already holds these four colours; only their depth is new, so
    // this is the same four colour fetches the loop used to make, moved earlier.
    addTap(c2L, linearDepth(flipDepth(texelFetch(DepthSampler, left2,  0).r)), ivec2(-2,  0), 0.5, c0, lz0, grad, rcpColour, acc, wsum);
    addTap(c2R, linearDepth(flipDepth(texelFetch(DepthSampler, right2, 0).r)), ivec2( 2,  0), 0.5, c0, lz0, grad, rcpColour, acc, wsum);
    addTap(c2D, linearDepth(flipDepth(texelFetch(DepthSampler, down2,  0).r)), ivec2( 0, -2), 0.5, c0, lz0, grad, rcpColour, acc, wsum);
    addTap(c2U, linearDepth(flipDepth(texelFetch(DepthSampler, up2,    0).r)), ivec2( 0,  2), 0.5, c0, lz0, grad, rcpColour, acc, wsum);

    vec3 filtered = acc / wsum;

    fragColor = vec4(filtered, 1.0);
}
