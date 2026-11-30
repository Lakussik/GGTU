#version 330

// A LOW-RES RECORD OF THIS FRAME'S GEOMETRY AND SHADING, KEPT FOR THE NEXT ONE.
//
// ======================== WHY THIS PASS EXISTS =========================
//
// The accumulator has never been able to answer the one question every
// temporal upsampler is built around: WAS THE SURFACE UNDER THIS PIXEL
// ACTUALLY VISIBLE LAST FRAME? Without it, a pixel that has just come out from
// behind a block reads history belonging to the block, and no clip box can
// reliably tell that apart from a thin resolved feature -- which is exactly the
// trade the clip gamma has been tuned back and forth on for a week. FSR2 gives
// the question its own pass (`depth clip`) for the same reason.
//
// Answering it needs the PREVIOUS frame's depth, and Minecraft's depth
// attachment is overwritten in place every frame. So one small pass copies what
// the next frame will need, ping-ponged between two targets.
//
// FSR2 cannot do this: it does not keep the previous depth buffer, so it
// RECONSTRUCTS an estimate of it by scattering the current depth backwards with
// atomics (`reconstructed previous nearest depth`). Keeping the real thing is
// both cheaper and strictly more accurate, and it needs no atomics -- which
// matters here, because image atomics are GL 4.2 and this mod targets 3.3.
//
// ============================ THE LAYOUT ===============================
//
//   RG  16-bit RAW depth of THIS texel, log-encoded (see packDepth16)
//   B   band-limited luma, for the shading-change test in accumulate.fsh
//   A   two small integers packed as (slopeQ * 10 + code) / 255:
//         code    0 = the hand, 1..9 = world and WHICH of the 3x3 won dilation
//         slopeQ  0..24, the local depth slope, sqrt-encoded
//
// THE A CHANNEL IS A PER-TEXEL ANSWER CACHE, and every field in it replaces
// work accumulate.fsh was doing PER OUTPUT PIXEL on data that only varies per
// LOW-RES TEXEL. At a render scale of 0.7 that work was being repeated twice
// for every texel, at 0.5 four times. Both fields are free here: this pass
// already fetches the 3x3 and already knows both answers.
//
//   code    (2026-08-28) the dilation winner. Was eight depth fetches and
//           eight comparisons in the accumulator; now one fetch of an answer.
//   slopeQ  (2026-08-28, second revision) the local surface slope, which the
//           disocclusion tolerance is proportional to. Was four axial depth
//           fetches in the accumulator, and they were fetched on the moving
//           path whether or not the tolerance was ever consulted.
//
// The code is (index + 1) with the index running 0..8 in row-major order over
// the 3x3, so 5 means "the centre won" and 0 stays free for the hand. The
// slope is quantised to 25 levels of sqrt(min(slope, 1)) -- sqrt because the
// tolerance that consumes it starts at 0.010 and the resolution is needed at
// the bottom of the range, and 1.0 because past that the tolerance is already
// wider than any difference the test can report. The pair lands on exact
// integers 0..249 in unorm8 and comes back through int(a * 255 + 0.5) with no
// rounding case anywhere.
//
// DEPTH IS RAW, NOT DILATED -- CHANGED 2026-08-28, and the reason is a
// measurement. The dilated depth is still what the disocclusion test needs
// (the accumulator reprojects with the DILATED motion vector, so the
// previous-frame side of that comparison has to describe the same surface),
// and it is still available: `code` says which neighbour won, so one fetch at
// that offset returns the winner's raw depth, which IS the dilated depth, bit
// for bit.
//
// What dilation destroys, and what storing it destroyed, is COVERAGE FLICKER.
// Dilation is a min filter: on a wall of alpha-tested leaves every 3x3
// contains a needle, so the dilated depth is that needle's depth in every
// texel and every frame, perfectly steady, while the raw depth under each
// texel flips between needle and sky as the jitter moves the sample. The
// coverage test in accumulate.fsh was comparing two dilated depths and
// therefore reading zero everywhere -- CONFIRMED IN GAME 2026-08-28: at 100%
// strength diagnostic 10 left the foliage black, which is exactly the failure
// the diagnostic's own note predicted. Raw on both sides is the signal.
//
// THE LOG ENCODING IS THE POINT OF THE 16 BITS. Raw window depth is wildly
// non-linear -- most of its range is spent within a few blocks of the camera --
// so an eight-bit copy of it would collapse the entire far half of a Minecraft
// view distance into one or two levels, and the disocclusion test would fire
// everywhere or nowhere out there. log2 of the LINEAR depth is uniform in
// RELATIVE error, which is the only currency the test uses: 16 bits over 20
// stops resolves depth to 0.02%, two orders below the thresholds involved.
uniform sampler2D DepthSampler;
uniform sampler2D ColorSampler;

layout(std140) uniform GeomInfo {
    vec4 Params;   // xy = low-res size, z = depth below which a texel is the
                   //      HAND rather than the world (0 without a shaderpack,
                   //      where the hand never reaches this buffer),
                   // w = 1 when this Minecraft's depth buffer is REVERSED
                   //      (1 near, 0 far). See VersionCompat#isReversedDepth.
} geomInfo;

layout(location = 0) out vec4 fragColor;

// Luma row of rgb2ycocg in accumulate.fsh. The two MUST agree: the shading
// change is a difference between a luma written here and a luma computed there,
// and a different weighting would show up as a constant bias that looks exactly
// like a shading change on every pixel at once.
const vec3 LUMA_W = vec3(0.25, 0.5, 0.25);
// Stops of linear depth the 16-bit encoding spans. 2^20 near-plane units is far
// past any Minecraft view distance, and spending the range is nearly free
// because the encoding is logarithmic.
const float DEPTH_LOG_RANGE = 20.0;

// Linear depth up to a scale factor. Minecraft's far plane is thousands of
// times the near plane, so f - n ~ f and the exact projection constants cancel
// out of a RELATIVE comparison -- which is the only kind made of it. Identical
// to linearDepth() in accumulate.fsh, deliberately: the slope written from here
// is consumed there and a different linearisation would be a silent bias.
float linearDepth(float d) {
    return 1.0 / (1.0 - min(d, 0.999999));
}

/**
 * THE ONE PLACE THIS SHADER TOUCHES THE DEPTH BUFFER, so that the convention is
 * fixed once. Minecraft 26.2 renders with a REVERSED depth buffer -- 1.0 at the
 * near plane, 0.0 in the sky -- while 1.21.11, 26.1.2 and 1.20.1 use the
 * ordinary one, and every comparison below (the dilation's `<`, the hand's
 * cutoff, the log encoding) is written for the ordinary one.
 *
 * <p>`1.0 - raw` is EXACT, not an approximation: for the same planes the two
 * mappings are complements term by term. See VersionCompat#isReversedDepth.
 */
float depthAt(ivec2 p) {
    float raw = texelFetch(DepthSampler, p, 0).r;
    return geomInfo.Params.w > 0.5 ? 1.0 - raw : raw;
}

vec2 packDepth16(float d) {
    float lin = linearDepth(d);
    float t = clamp(log2(max(lin, 1.0)) * (1.0 / DEPTH_LOG_RANGE), 0.0, 1.0);
    // Both halves have to leave here as EXACT integers in 0..255, or the unorm8
    // conversion rounds the low byte up to 256 and it wraps to zero without a
    // carry -- a full-scale depth error on a scattering of pixels, which reads
    // as sparkle in the disocclusion mask rather than as an obvious bug.
    float v = floor(t * 65535.0 + 0.5);
    float hi = floor(v * (1.0 / 256.0));
    return vec2(hi, v - hi * 256.0) * (1.0 / 255.0);
}

void main() {
    ivec2 q = ivec2(gl_FragCoord.xy);
    ivec2 maxCoord = ivec2(geomInfo.Params.xy) - ivec2(1);
    float handMax = geomInfo.Params.z;

    float centre = depthAt(q);
    bool isHand = centre < handMax;

    // Closest-to-camera depth in the 3x3, excluding the hand for the same
    // reason accumulate.fsh excludes it: with a shaderpack loaded Iris parks the
    // held item at a squashed depth no world geometry can reach, and letting it
    // win the dilation would hand every world texel within one texel of the
    // silhouette the hand's meaningless reprojection.
    //
    // WRITTEN OUT RATHER THAN LOOPED, because the four axial neighbours are
    // needed twice: once as dilation candidates and once as the two one-sided
    // differences the slope is built from. The order and the strict `<` are the
    // loop's, row-major from the top-left, so the winner on a tie is the same
    // texel it has always been.
    float depth = centre;
    // 4 = the centre, in the row-major indexing the A channel is written with.
    int winner = 4;
    float slope = 0.0;
    if (!isHand) {
        float dNW = depthAt(clamp(q + ivec2(-1, -1), ivec2(0), maxCoord));
        float dN  = depthAt(clamp(q + ivec2( 0, -1), ivec2(0), maxCoord));
        float dNE = depthAt(clamp(q + ivec2( 1, -1), ivec2(0), maxCoord));
        float dW  = depthAt(clamp(q + ivec2(-1,  0), ivec2(0), maxCoord));
        float dE  = depthAt(clamp(q + ivec2( 1,  0), ivec2(0), maxCoord));
        float dSW = depthAt(clamp(q + ivec2(-1,  1), ivec2(0), maxCoord));
        float dS  = depthAt(clamp(q + ivec2( 0,  1), ivec2(0), maxCoord));
        float dSE = depthAt(clamp(q + ivec2( 1,  1), ivec2(0), maxCoord));

        if (dNW < depth && dNW >= handMax) { depth = dNW; winner = 0; }
        if (dN  < depth && dN  >= handMax) { depth = dN;  winner = 1; }
        if (dNE < depth && dNE >= handMax) { depth = dNE; winner = 2; }
        if (dW  < depth && dW  >= handMax) { depth = dW;  winner = 3; }
        if (dE  < depth && dE  >= handMax) { depth = dE;  winner = 5; }
        if (dSW < depth && dSW >= handMax) { depth = dSW; winner = 6; }
        if (dS  < depth && dS  >= handMax) { depth = dS;  winner = 7; }
        if (dSE < depth && dSE >= handMax) { depth = dSE; winner = 8; }

        // ONE-SIDED DIFFERENCES, AND THE MINIMUM OF THE TWO SIDES. A central
        // difference straddles a silhouette and reports the JUMP as the slope,
        // which would inflate the tolerance to infinity at exactly the edges
        // the disocclusion test exists for. Taking the smaller of the two sides
        // picks the one still on this surface. (Standard in SVGF-family
        // filters, and the same reasoning as the dilation right above.) This is
        // the expression accumulate.fsh used to evaluate per output pixel from
        // four fetches of its own; it is character for character the same.
        float linC = linearDepth(centre);
        float gx = min(abs(linearDepth(dE) - linC), abs(linC - linearDepth(dW)));
        float gy = min(abs(linearDepth(dS) - linC), abs(linC - linearDepth(dN)));
        slope = max(gx, gy) / max(linC, 1.0e-4);
    }

    // BAND-LIMITED LUMA, and the band limiting is what makes the shading-change
    // test possible at all. A single texel's luma changes from frame to frame
    // for two completely different reasons -- the shading changed, or the jitter
    // moved and a different part of the texture landed under the sample. The
    // second is ALIASING, it lives above the low-res Nyquist, and it is the very
    // signal this whole pass chain exists to accumulate into detail. A five-tap
    // cross knocks it down without touching the low frequencies a real shading
    // change moves. accumulate.fsh forms the same average from taps it already
    // holds, so the two sides are the same filter.
    vec3 sum = texelFetch(ColorSampler, q, 0).rgb * 2.0;
    sum += texelFetch(ColorSampler, clamp(q + ivec2(-1, 0), ivec2(0), maxCoord), 0).rgb;
    sum += texelFetch(ColorSampler, clamp(q + ivec2( 1, 0), ivec2(0), maxCoord), 0).rgb;
    sum += texelFetch(ColorSampler, clamp(q + ivec2( 0, -1), ivec2(0), maxCoord), 0).rgb;
    sum += texelFetch(ColorSampler, clamp(q + ivec2( 0,  1), ivec2(0), maxCoord), 0).rgb;

    // Both fields leave as EXACT integers, and the packing is chosen so that
    // they stay exact: 0..249 in a unorm8 round-trips through
    // int(a * 255 + 0.5) with no case where the division and the multiplication
    // land on opposite sides of a half. Same discipline as packDepth16 above,
    // and for the same reason -- a single wrong level here is a full-scale
    // slope or a wrong dilation neighbour on a scattering of pixels, which
    // reads as sparkle rather than as an obvious bug.
    float code = isHand ? 0.0 : float(winner + 1);
    float slopeQ = floor(sqrt(clamp(slope, 0.0, 1.0)) * 24.0 + 0.5);
    // DEPTH IS RAW HERE. `depth` above is the dilation winner and is written
    // ONLY into `code`; what goes in RG is this texel's own depth, so that the
    // accumulator can see coverage flicker at all. See the layout note.
    fragColor = vec4(
        packDepth16(centre),
        dot(sum * (1.0 / 6.0), LUMA_W),
        (slopeQ * 10.0 + code) * (1.0 / 255.0)
    );
}
