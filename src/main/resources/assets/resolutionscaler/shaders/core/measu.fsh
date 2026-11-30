#version 330

// MEASU -- Minecraft Edge-Adaptive Spatial Upsample. Replaces AMD FSR1's
// EASU as ResolutionScaler's "FSR (quality)" upscale pass.
//
// Why EASU was replaced: AMD's own FSR1 documentation requires the input to
// already be "well anti-aliased ... noise free" before EASU runs. This
// mod's low-res world render is neither (raw, aliased Minecraft block
// edges) -- feeding EASU that violates its documented precondition. EASU's
// per-output-pixel CONTINUOUS gradient-reversal/direction estimate isn't
// stable across a hard, aliased step edge: neighbouring output pixels along
// the same real edge can get different direction estimates, and its
// anisotropic reconstruction then traces a visible zigzag. Confirmed via
// direct A/B test in-game: switching to plain bilinear removed the
// triangle artifacts entirely, isolating EASU (not MCAS, not FXAA) as the
// cause.
//
// MEASU takes a different approach, borrowed from pixel-art upscalers like
// xBR/xBRZ (designed for hard-edged, non-anti-aliased content -- unlike
// EASU/Lanczos-family algorithms, which assume continuous photographic
// input): instead of estimating a continuous direction per output pixel,
// it classifies the 2x2 input quad ONCE using discrete pattern matching.
// That classification depends only on the fixed input quad (f,g,j,k), not
// on the output pixel's sub-pixel position -- so EVERY output pixel sampling
// the same quad agrees on the edge's direction. No per-pixel flip-flopping,
// no triangles.
//
// FOUR edge orientations are tested against the same 2x2 quad, then the
// highest-contrast valid one wins (falling back to plain bilinear if none
// clears the contrast threshold):
//   - Horizontal  : top row {f,g} vs bottom row {j,k}
//   - Vertical    : left col {f,j} vs right col {g,k}
//   - Anti-diag "/": corner f vs corner k (g,j sit on the boundary line)
//   - Main-diag "\": corner g vs corner j (f,k sit on the boundary line)
// The two diagonal cases are the important addition over the original H/V-
// only classifier: Minecraft is FULL of oblique edges (staircases, angled
// block faces, foliage/leaf silhouettes) and single-corner steps, all of
// which the H/V-only version dumped into the soft bilinear fallback. Each
// diagonal partition also cleanly captures the "one corner differs" quads
// (e.g. A A / A B), reconstructing the corner cut instead of blurring it.
//
// Reconstruction is ALWAYS a convex blend of the 4 corner texels (each
// branch is a mix() of two corners, or bilinear), never a negative-lobe
// kernel like EASU/Lanczos, so it can mathematically never overshoot past
// their min/max -- no separate anti-ringing clamp needed. Only 4 texture
// fetches (vs EASU's 12), so this is also meaningfully cheaper on the GPU --
// a genuine win for a framerate-first mod. The extra diagonal tests are
// pure ALU on the four lumas already in hand: no additional texture fetches.
//
// Truly ambiguous quads (a real saddle / checkerboard where NO partition
// cleanly explains the 4 corners) and smooth/textured quads (no partition
// clears the contrast threshold) fall back to the BASE reconstruction below.
//
// THAT BASE USED TO BE PLAIN BILINEAR, AND IT WAS THE CLASSIC PATH'S LARGEST
// REMAINING SOURCE OF SOFTNESS -- 2026-08-21.
//
// The edge branches above only claim a quad when its four corners split cleanly
// into two agreeing sides. Minecraft textures do not: cobblestone, gravel, grass,
// foliage and every ore vein vary in all four corners at once, so partitionWeight
// is ~0 on them and MOST OF THE SCREEN went through the base. Bilinear is the
// worst reconstruction filter there is for that job -- its frequency response is
// sinc^2, so at a 0.75 render scale it has already thrown away roughly half the
// contrast at the low-res Nyquist before anything downstream sees the image. MCAS
// cannot give it back either: its noise guard deliberately SUPPRESSES sharpening
// on exactly this kind of busy neighbourhood (that is what noiseGain is for), so
// textures are the one place in the chain where nothing was working for them.
//
// Catmull-Rom is the standard answer and it is nearly free here. It is an
// INTERPOLATING cubic: it passes through the sample points unchanged and its
// negative lobes actively restore the high frequencies bilinear low-passes away.
// Evaluated as five BILINEAR taps rather than sixteen point fetches (Sigg &
// Hadwiger), so the whole upgrade costs five texture reads -- and it is skipped
// outright on quads flat enough that it provably cannot differ from bilinear by
// more than a couple of LSB, which is most of a sky or a solid block face.
//
// The result is clamped to the same 2x2 corner range the edge branches blend
// within, so MEASU keeps the property that made it safe to run without a
// separate anti-ringing pass: the output can never leave the range of the four
// texels it was built from, whichever branch produced it.
//
// WHERE THE EDGE IS, NOT JUST WHICH WAY IT RUNS -- DEPTH, 2026-09-02.
//
// Everything above classifies the quad from four COLOURS, and a colour quad can
// say which way an edge runs but not where between the two texel centres it
// actually lies. So the transition was always centred at 0.5, the quad midpoint,
// and an edge crossing a quad at any other position was reconstructed half a
// texel away from where it is. Along a shallow slope the true crossing walks
// steadily from one texel centre to the next while the drawn one stays pinned at
// the middle and then jumps a whole texel -- which is a staircase, produced by
// the anti-aliasing step itself, on top of the one it was fixing. That is the
// gap the classic path had left: right orientation, wrong position.
//
// The depth buffer already holds the missing half, it is rendered before this
// pass runs, and on the classic path nothing was reading it. TWO FACTS make it
// usable directly:
//
//   1. WINDOW DEPTH IS LINEAR IN SCREEN SPACE across a planar surface. The
//      perspective divide makes the stored depth an affine function of 1/z_view,
//      and 1/z_view is itself affine in screen coordinates -- that is the same
//      property hardware interpolators rely on. So no linearisation, no near/far
//      uniforms, no projection matrix: the raw depth values ARE the line.
//   2. Two texels either side of a silhouette belong to DIFFERENT lines. Fit one
//      line to the two texels on each side, intersect them, and the crossing is
//      the sub-texel position of the silhouette -- exact for a straight edge
//      between two planar surfaces, which is most of Minecraft.
//
// This is the DEAA family (depth-based edge AA), and it inherits DEAA's honest
// limitation: when both surfaces are FLAT-ON to the camera the two lines are
// parallel, they never cross, and depth genuinely does not contain the answer --
// a wall against the sky is the everyday case. There the centre falls back to
// 0.5 and the picture is exactly what it was before. Nothing here degrades: the
// fallback IS the old behaviour, so every pixel either improves or stays put.
//
// The depth taps are inside the edge branches, so a quad no partition claims --
// most of the screen, all the busy texture -- pays nothing for them.

uniform sampler2D InSampler;
// Low-res scene depth, the same size and the same texel grid as InSampler.
// Only read when EdgeAa.y says it is really bound (see below).
uniform sampler2D DepthSampler;

layout(std140) uniform UpscaleInfo {
    vec2 InputSize;
    vec2 OutputSize;
    // This frame's sub-pixel jitter, in LOW-RES pixels. See the note in main().
    vec2 JitterPix;
    // x = width of a detected edge's transition, in OUTPUT pixels.
    // y = 1 when DepthSampler holds this frame's depth, 0 when it does not.
    //     The classic path also runs when there is no depth attachment at all,
    //     and a sampler is still bound in that case (blaze3d requires one) --
    //     it just holds colour, so this flag is the difference between reading
    //     depth and reading nonsense.
    vec2 EdgeAa;
} upscaleInfo;

layout(location = 0) out vec4 fragColor;

float luma(vec3 c) {
    return c.b * 0.5 + (c.r * 0.5 + c.g);
}

// Same clamped integer addressing as the colour taps, so the depth read for a
// texel is the depth OF that texel and the two grids cannot drift apart.
float depthAt(ivec2 coord, ivec2 maxCoord) {
    return texelFetch(DepthSampler, clamp(coord, ivec2(0), maxCoord), 0).r;
}

// How equal two lumas must be to count as "the same side" of an edge, and the
// minimum contrast between the two sides for a partition to be a real edge at
// all. Both are now the UPPER end of a ramp rather than a hard cut -- see
// partitionWeight().
const float EQUAL_THRESHOLD = 0.04;
const float EDGE_CONTRAST_THRESHOLD = 0.06;
// Floor on the transition half-width, so a hand-edited EdgeAa of 0 degrades to
// the old crisp look instead of a literal 1-texel cut (which aliases by itself).
const float EDGE_HALF_WIDTH_MIN = 0.02;
// Below this per-channel range across the 2x2 quad the cubic base is skipped and
// the bilinear one is used instead. This is a BOUND, not a guess: the cubic is
// clamped to [cmin, cmax] before use, so on such a quad it cannot differ from
// bilinear -- which lies in the same interval -- by more than the interval's own
// width. Three LSB is below what an 8-bit display resolves, and it buys back the
// five taps on skies, solid faces and every other flat run of pixels.
const float CUBIC_MIN_RANGE = 3.0 / 255.0;

// WHY THE TRANSITION WIDTH IS DERIVED FROM THE SCALE RATHER THAN BEING A
// CONSTANT -- this is where the classic path's missing anti-aliasing lived.
//
// It used to be a fixed 0.12 in quad-local units (1.0 = one low-res pixel).
// At a 0.75 render scale one OUTPUT pixel is 0.75 of those units, so the whole
// transition spanned 0.24 / 0.75 = 0.32 of an output pixel: for the output grid
// that is still a step function, and a step function is exactly the signal the
// output grid cannot represent. Every classified edge therefore came out with
// full-amplitude staircasing, no matter how good the classification was.
//
// The comment that justified the 0.12 said the residue would be "cleaned up by
// the FXAA + temporal accumulation passes that run afterward". That stopped
// being true in 3.4.0, when FXAA was removed from the temporal path -- so on the
// temporal path nothing cleaned it up, and on the classic path only a
// coherence-gated FXAA did.
//
// A step edge band-limited to the output grid is a ramp one output pixel wide
// (the box footprint of an output pixel crossing the edge), which is what
// EdgeAa.x = 1.0 asks for. This is the same trick SMAA uses: classify the edge,
// then write its ANALYTIC COVERAGE instead of a hard cut. It costs nothing --
// the smoothstep was already there, only its width changes -- and it is the one
// place in the whole chain where anti-aliasing can be produced rather than
// approximated, because here the edge's position and orientation are KNOWN.
float axisHalfWidth(vec2 scale) {
    return max(EDGE_HALF_WIDTH_MIN, 0.5 * upscaleInfo.EdgeAa.x * 0.5 * (scale.x + scale.y));
}

// A partition's confidence, in 0..1. The old form was winner-take-all behind two
// hard thresholds (`diff < EQUAL && contrast > best`), and that is its own source
// of staircasing: two quads lying on the SAME edge can fall on opposite sides of
// a threshold, one reconstructing the edge and its neighbour dropping to
// bilinear, so the edge steps in quad-sized jumps that no downstream filter can
// tell from real geometry. Ramping both tests and BLENDING the candidates makes
// the classification continuous in the input, which is the property that was
// missing. On unambiguous quads the ramps saturate and the result is bit-for-bit
// the old winner-take-all choice.
float partitionWeight(float diff, float contrast) {
    float agree = 1.0 - smoothstep(EQUAL_THRESHOLD * 0.5, EQUAL_THRESHOLD, diff);
    float edge = smoothstep(EDGE_CONTRAST_THRESHOLD, EDGE_CONTRAST_THRESHOLD * 2.0, contrast);
    return agree * edge;
}

// Catmull-Rom over the 4x4 texel window around the sample, evaluated as FIVE
// bilinear taps instead of sixteen point fetches: the two inner weights on each
// axis are folded into one hardware-filtered read at a derived offset, and the
// four corner taps of the resulting 3x3 of taps are dropped.
//
// REQUIRES a LINEAR, clamp-to-edge sampler (FsrUpscaler binds one). texelFetch
// elsewhere in this shader is unaffected -- it ignores filter state entirely --
// and the clamp mode is what makes the off-screen taps at the frame border
// behave without any coordinate arithmetic here.
//
// THE DROPPED CORNERS ARE NORMALISED AWAY. Their combined weight is
// (w0.x + w3.x) * (w0.y + w3.y); both factors are 0.5*f*(f-1) <= 0, so the
// product is positive and the five kept weights sum to slightly UNDER one --
// 0.9375 at the f = 0.5 worst case. Left uncorrected that is a 6% darkening of
// every textured pixel on the screen, which would read as "the classic path got
// dimmer" rather than as a filter bug. w12 = 1 + 0.5f - 0.5f^2 is in [1, 1.125]
// over the whole range, so neither division below can be by zero.
//
// Sub-texel position of the boundary between texel 0 and texel 1, given the four
// depths along the axis at -1, 0, 1, 2. Surface A owns texels -1 and 0, surface
// B owns 1 and 2; each is a straight line in screen space (see the header), so
//
//   A(t) = d1 + (d1 - d0) * t          A(-1) = d0, A(0) = d1
//   B(t) = d2 + (d3 - d2) * (t - 1)    B(1)  = d2, B(2) = d3
//
// and they meet at t = (d2 - sB - d1) / (sA - sB).
//
// RETURNS 0.5 WHENEVER THE ANSWER IS NOT THERE, which is the old behaviour and
// therefore always safe: parallel surfaces (the denominator vanishes -- two
// flat-on faces, or a single continuous surface where the "edge" is a texture
// feature rather than geometry) and crossings that solve outside the texel pair,
// which mean the depth profile does not describe an edge here at all.
const float PARALLEL_EPSILON = 1.0e-7;

float edgeCentre(float d0, float d1, float d2, float d3) {
    float sA = d1 - d0;
    float sB = d3 - d2;
    float denom = sA - sB;
    if (abs(denom) < PARALLEL_EPSILON) {
        return 0.5;
    }

    float t = (d2 - sB - d1) / denom;
    // Outside the pair the two lines cross somewhere else entirely and this quad
    // is not where the silhouette is; snapping to the boundary would drag the
    // ramp fully onto one texel and make a hard cut out of an anti-aliased edge,
    // so the midpoint is the right answer rather than a clamp.
    if (t < 0.0 || t > 1.0) {
        return 0.5;
    }

    return t;
}

// `texPos1` is the centre of the texel the sample falls in, in TEXEL units;
// `frac` is the sample's position inside it, 0..1.
vec3 sampleCatmullRom(vec2 texPos1, vec2 frac, vec2 rcpSize) {
    vec2 w0 = frac * (-0.5 + frac * (1.0 - 0.5 * frac));
    vec2 w1 = 1.0 + frac * frac * (-2.5 + 1.5 * frac);
    vec2 w2 = frac * (0.5 + frac * (2.0 - 1.5 * frac));
    vec2 w3 = frac * frac * (-0.5 + 0.5 * frac);

    vec2 w12 = w1 + w2;
    vec2 offset12 = w2 / w12;

    vec2 texPos0 = (texPos1 - 1.0) * rcpSize;
    vec2 texPos3 = (texPos1 + 2.0) * rcpSize;
    vec2 texPos12 = (texPos1 + offset12) * rcpSize;

    float wA = w0.x  * w12.y;
    float wB = w12.x * w0.y;
    float wC = w12.x * w12.y;
    float wD = w3.x  * w12.y;
    float wE = w12.x * w3.y;

    vec3 result = vec3(0.0);
    result += texture(InSampler, vec2(texPos0.x,  texPos12.y)).rgb * wA;
    result += texture(InSampler, vec2(texPos12.x, texPos0.y )).rgb * wB;
    result += texture(InSampler, vec2(texPos12.x, texPos12.y)).rgb * wC;
    result += texture(InSampler, vec2(texPos3.x,  texPos12.y)).rgb * wD;
    result += texture(InSampler, vec2(texPos12.x, texPos3.y )).rgb * wE;
    return result / (wA + wB + wC + wD + wE);
}

void main() {
    vec2 scale = upscaleInfo.InputSize / upscaleInfo.OutputSize;

    // JITTER COMPENSATION -- without this the temporal pass downstream is a
    // blur, not a supersampler.
    //
    // The world is rendered through a projection whose m20/m21 have the jitter
    // added. For Minecraft's perspective matrix clip.w = -z, so
    // clip.x' = clip.x + j*z = clip.x - j*clip.w, hence ndc.x' = ndc.x - j:
    // the rendered image is SHIFTED by -j. Expressed in low-res pixels that
    // shift is exactly -JitterPix (which is why accumulate.fsh adds the jitter
    // back when it unprojects depth).
    //
    // So the texel at low-res position q holds the scene content that belongs
    // at unjittered position q + JitterPix, and to produce the output pixel at
    // unjittered position pp we must read the texture at pp - JitterPix.
    //
    // Skip it and MEASU's output slides by up to half a low-res pixel in a
    // different direction every frame. The accumulator then averages nine
    // mutually misaligned reconstructions of the same scene, which is a box
    // blur roughly a full output pixel wide -- and the lower the fresh weight,
    // the more frames get averaged and the worse it gets. With the shift
    // removed, the frames align while their underlying SAMPLES still sit at
    // different sub-pixel positions, which is precisely the shift-and-add
    // super-resolution the jitter exists to enable.
    vec2 pp = gl_FragCoord.xy * scale - 0.5 - upscaleInfo.JitterPix;
    vec2 fp = floor(pp);
    pp -= fp;
    ivec2 base = ivec2(fp);

    // InputSize is the same low-res target size textureSize() would report (it
    // is filled from input.width/height), so use the uniform we already have
    // instead of asking the texture unit once per pixel.
    ivec2 maxCoord = ivec2(upscaleInfo.InputSize) - ivec2(1);
    vec3 f = texelFetch(InSampler, clamp(base + ivec2(0, 0), ivec2(0), maxCoord), 0).rgb;
    vec3 g = texelFetch(InSampler, clamp(base + ivec2(1, 0), ivec2(0), maxCoord), 0).rgb;
    vec3 j = texelFetch(InSampler, clamp(base + ivec2(0, 1), ivec2(0), maxCoord), 0).rgb;
    vec3 k = texelFetch(InSampler, clamp(base + ivec2(1, 1), ivec2(0), maxCoord), 0).rgb;

    float fL = luma(f);
    float gL = luma(g);
    float jL = luma(j);
    float kL = luma(k);

    // Bilinear, still needed by the edge branches below: each of them is a mix()
    // between two of these convex blends, so they must stay bilinear even though
    // the BASE no longer is.
    vec3 top = mix(f, g, pp.x);
    vec3 bottom = mix(j, k, pp.x);
    vec3 bilinear = mix(top, bottom, pp.y);

    // Base for smooth/textured content and for ambiguous saddles no partition
    // explains -- i.e. for most of the screen. See the header: a clamped
    // Catmull-Rom instead of bilinear, skipped where the quad is flat enough
    // that the clamp provably makes the two agree to within CUBIC_MIN_RANGE.
    vec3 cmin = min(min(f, g), min(j, k));
    vec3 cmax = max(max(f, g), max(j, k));
    vec3 range = cmax - cmin;
    vec3 baseColour = bilinear;
    if (max(range.r, max(range.g, range.b)) > CUBIC_MIN_RANGE) {
        baseColour = clamp(sampleCatmullRom(fp + 0.5, pp, 1.0 / upscaleInfo.InputSize), cmin, cmax);
    }

    // Half-width of the transition band at a detected AXIS-ALIGNED boundary, in
    // quad-local units. The DIAGONAL boundary's across-edge coordinate advances
    // by sqrt(2) per unit of true distance (it is pp.x +/- pp.y, not a distance),
    // so covering the same footprint takes a band sqrt(2) wider.
    float halfAxis = axisHalfWidth(scale);
    float halfDiag = halfAxis * 1.41421356;
    bool hasDepth = upscaleInfo.EdgeAa.y > 0.5;

    vec3 sum = vec3(0.0);
    float wsum = 0.0;

    // Horizontal partition: {f,g} top vs {j,k} bottom.
    float diffH = abs(fL - gL) + abs(jL - kL);
    float contrastH = abs((fL + gL) - (jL + kL)) * 0.5;
    float wH = partitionWeight(diffH, contrastH);
    if (wH > 0.0) {
        // The depth column is the one this output pixel actually sits over: the
        // silhouette's position varies ALONG the edge, and reading it a texel
        // away is how the sub-texel answer would turn back into a staircase of
        // its own.
        float centreH = 0.5;
        if (hasDepth) {
            ivec2 col = base + ivec2(pp.x < 0.5 ? 0 : 1, 0);
            centreH = edgeCentre(
                depthAt(col + ivec2(0, -1), maxCoord),
                depthAt(col, maxCoord),
                depthAt(col + ivec2(0, 1), maxCoord),
                depthAt(col + ivec2(0, 2), maxCoord)
            );
        }

        sum += wH * mix(top, bottom, smoothstep(centreH - halfAxis, centreH + halfAxis, pp.y));
        wsum += wH;
    }

    // Vertical partition: {f,j} left vs {g,k} right.
    float diffV = abs(fL - jL) + abs(gL - kL);
    float contrastV = abs((fL + jL) - (gL + kL)) * 0.5;
    float wV = partitionWeight(diffV, contrastV);
    if (wV > 0.0) {
        float centreV = 0.5;
        if (hasDepth) {
            ivec2 row = base + ivec2(0, pp.y < 0.5 ? 0 : 1);
            centreV = edgeCentre(
                depthAt(row + ivec2(-1, 0), maxCoord),
                depthAt(row, maxCoord),
                depthAt(row + ivec2(1, 0), maxCoord),
                depthAt(row + ivec2(2, 0), maxCoord)
            );
        }

        vec3 left = mix(f, j, pp.y);
        vec3 right = mix(g, k, pp.y);
        sum += wV * mix(left, right, smoothstep(centreV - halfAxis, centreV + halfAxis, pp.x));
        wsum += wV;
    }

    // Anti-diagonal "/": boundary line pp.x+pp.y=1 passes through g and j,
    // separating corner f (top-left) from corner k (bottom-right). Valid when
    // the on-line corners g,j agree and f<->k step across.
    float diffD1 = abs(gL - jL);
    float contrastD1 = abs(fL - kL);
    float wD1 = partitionWeight(diffD1, contrastD1);
    if (wD1 > 0.0) {
        sum += wD1 * mix(f, k, smoothstep(-halfDiag, halfDiag, pp.x + pp.y - 1.0));
        wsum += wD1;
    }

    // Main-diagonal "\": boundary line pp.x=pp.y passes through f and k,
    // separating corner g (top-right, pp.x-pp.y>0) from corner j (bottom-left,
    // pp.x-pp.y<0). Valid when the on-line corners f,k agree and g<->j step.
    float diffD2 = abs(fL - kL);
    float contrastD2 = abs(gL - jL);
    float wD2 = partitionWeight(diffD2, contrastD2);
    if (wD2 > 0.0) {
        sum += wD2 * mix(j, g, smoothstep(-halfDiag, halfDiag, pp.x - pp.y));
        wsum += wD2;
    }

    // Unclaimed confidence goes to the base; if the partitions claim more than
    // 1.0 between them, normalise instead. Every edge candidate is a convex blend
    // of the four corner texels, and the base is clamped into their range, so the
    // result still cannot leave [cmin, cmax] -- the property that lets MEASU run
    // without a separate anti-ringing pass.
    vec3 result = (sum + max(0.0, 1.0 - wsum) * baseColour) / max(1.0, wsum);

    fragColor = vec4(result, 1.0);
}
