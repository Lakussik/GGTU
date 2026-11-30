#version 330

// MCAS -- Minecraft-tuned Contrast Adaptive Sharpening, replacing AMD FSR1's
// RCAS as the final sharpen pass (runs after MEASU upscale + optional FXAA).
//
// Same overall shape as RCAS (contrast-adaptive unsharp mask, clamped to the
// local neighbourhood's own min/max so the result can never overshoot past
// what the source pixels already contain -- that clamp math below is kept
// verbatim from RCAS, it isn't the problem). What changes is the sharpen
// *gain*: RCAS derives it from one local-contrast noise ratio over a 5-pixel
// cross, which isn't enough to tell apart Minecraft's two dominant failure
// cases -- flat-shaded block edges (a clean, single-direction step; there's
// no real extra detail to recover from a 1px-wide edge, so sharpening it
// just adds a visible halo) and busy foliage/water/particle textures
// (already high-frequency; sharpening mostly amplifies their noise instead
// of adding perceptible clarity). MCAS samples a 3x3 neighbourhood and
// scores those two cases separately (edgeGain, noiseGain) before applying
// the unsharp mask.
//
// Guard thresholds are supplied per-preset/per-GPU-tier from Java (see
// McasTuning.java) rather than hardcoded here -- a heavier downscale makes
// upscale artifacts coarser and more visible, so weaker presets/GPU tiers
// pass in lower Low thresholds (guards kick in sooner) and higher
// suppression amounts (guards can cut sharpening further).
//
// Also applies procedural color grading (saturation/contrast/brightness +
// tint) as the very last step, folded in from what used to be a separate
// full-screen "ColorGrade" pass reading a scratch texture -- grading is a
// pure per-pixel transform with no neighbour sampling, and MCAS already has
// the final sharpened color in hand, so doing it here removes one whole
// render pass + one whole scratch render target whenever grading is on.
// When grading is off, ColorGradeParams.IDENTITY (1,1,0,1,1,1,...) makes this
// block a no-op, so it's applied unconditionally rather than branching.
//
// CINEMATIC/NEON (see ColorGradeParams/ColorGrader) add a luminance-zone
// split-tone (shadows vs. midtones+highlights -- teal&orange / purple&cyan),
// an optional soft S-curve, an optional ACES filmic tonemap, and a "glow"
// that reuses the SAME 3x3 neighbourhood already fetched above for
// sharpening (b/d/f/h/tl/tr/bl/br) -- so NEON's bloom-like look costs zero
// extra texture fetches and zero extra passes. The two costlier ops (ACES'
// divides, the glow neighbourhood average) are skipped via a uniform branch
// when their preset doesn't use them (filmic/glowStrength == 0), since a
// branch on a per-pass UBO constant is free (no thread divergence).

uniform sampler2D InSampler;
// The low-res frame the upscaler was given, for the before/after split (Alt+U,
// see CompareView). Read only left of the line; bound to InSampler otherwise.
uniform sampler2D CompareSampler;

layout(std140) uniform McasInfo {
    vec4 Sharpness;          // .x = exp2(-sharpnessStops); .yz = 1 / output size;
                             // .w = glow strength
    vec4 EdgeParams;         // .x = edgeLow, .y = edgeHigh, .z = edgeSuppression, .w = glow threshold
    vec4 NoiseParams;        // .x = noiseLow, .y = noiseHigh, .z = noiseSuppression, .w = noise dead zone (luma units)
    vec4 GradeParams;        // .x = saturation, .y = contrast, .z = brightness, .w = grading active (1/0)
    vec4 GradeTint;          // .rgb = per-channel tint multiplier, .a unused
    vec4 GradeShadowTint;    // .rgb = additive shadow-zone tint, .a = S-curve amount
    vec4 GradeHighlightTint; // .rgb = additive midtone/highlight-zone tint, .a = ACES filmic amount
    vec4 Compare;            // .x = split line x in output pixels (0 = no split), .yz = UV offset
                             // undoing the jitter, .w = line half-width in pixels
} mcasInfo;

layout(location = 0) out vec4 fragColor;

const float FSR_RCAS_LIMIT = 0.25 - (1.0 / 16.0);

void main() {
    // THE BORDER IS HANDLED BY THE SAMPLER, NOT BY ARITHMETIC. This used to be
    // nine texelFetch calls, each with its own clamp() against a per-pixel
    // textureSize() -- eighteen integer min/max plus a size query on every one of
    // 3.7 million pixels, to reproduce behaviour the clamp-to-edge sampler
    // FsrUpscaler already binds gives for free. A NEAREST sample at the texel
    // centre plus an integer offset addresses exactly the same texel as
    // texelFetch, and out-of-range offsets clamp instead of being undefined, so
    // this is the same picture with the address maths deleted.
    vec2 uv = gl_FragCoord.xy * mcasInfo.Sharpness.yz;

    vec3 e  = textureLod(InSampler, uv, 0.0).rgb;
    vec3 b  = textureLodOffset(InSampler, uv, 0.0, ivec2( 0, -1)).rgb;
    vec3 d  = textureLodOffset(InSampler, uv, 0.0, ivec2(-1,  0)).rgb;
    vec3 f  = textureLodOffset(InSampler, uv, 0.0, ivec2( 1,  0)).rgb;
    vec3 h  = textureLodOffset(InSampler, uv, 0.0, ivec2( 0,  1)).rgb;
    vec3 tl = textureLodOffset(InSampler, uv, 0.0, ivec2(-1, -1)).rgb;
    vec3 tr = textureLodOffset(InSampler, uv, 0.0, ivec2( 1, -1)).rgb;
    vec3 bl = textureLodOffset(InSampler, uv, 0.0, ivec2(-1,  1)).rgb;
    vec3 br = textureLodOffset(InSampler, uv, 0.0, ivec2( 1,  1)).rgb;

    float bL  = b.b  * 0.5 + (b.r  * 0.5 + b.g);
    float dL  = d.b  * 0.5 + (d.r  * 0.5 + d.g);
    float eL  = e.b  * 0.5 + (e.r  * 0.5 + e.g);
    float fL  = f.b  * 0.5 + (f.r  * 0.5 + f.g);
    float hL  = h.b  * 0.5 + (h.r  * 0.5 + h.g);
    float tlL = tl.b * 0.5 + (tl.r * 0.5 + tl.g);
    float trL = tr.b * 0.5 + (tr.r * 0.5 + tr.g);
    float blL = bl.b * 0.5 + (bl.r * 0.5 + bl.g);
    float brL = br.b * 0.5 + (br.r * 0.5 + br.g);

    // Hard-edge guard: a real block boundary shows up as one dominant
    // axis-aligned or diagonal step, not a spread of differences.
    float gx = abs(dL - fL);
    float gy = abs(bL - hL);
    float gd1 = abs(tlL - brL);
    float gd2 = abs(trL - blL);
    float edgeMag = max(max(gx, gy), max(gd1, gd2));

    // Busy-texture guard: foliage/water/particles vary in every direction
    // at once rather than showing one clean step.
    float meanL = (bL + dL + fL + hL + tlL + trL + blL + brL) * 0.125;
    float variance =
          (bL - meanL) * (bL - meanL)
        + (dL - meanL) * (dL - meanL)
        + (fL - meanL) * (fL - meanL)
        + (hL - meanL) * (hL - meanL)
        + (tlL - meanL) * (tlL - meanL)
        + (trL - meanL) * (trL - meanL)
        + (blL - meanL) * (blL - meanL)
        + (brL - meanL) * (brL - meanL);
    variance *= 0.125;

    float edgeGain = 1.0 - mcasInfo.EdgeParams.z * smoothstep(mcasInfo.EdgeParams.x, mcasInfo.EdgeParams.y, edgeMag);
    float noiseGain = 1.0 - mcasInfo.NoiseParams.z * smoothstep(mcasInfo.NoiseParams.x, mcasInfo.NoiseParams.y, variance);

    // DEAD ZONE -- the denoise. A contrast-adaptive sharpen has its HIGHEST gain
    // exactly where the image is flat, and on a flat surface the only signal
    // present is the source's own quantisation. The normalisation below works out
    // to 1 / (1 - 4 * 0.1875) = 4x on the centre pixel at full strength, so a
    // shaderpack's +/-0.5 LSB sky dither, or the 8-bit history's rounding, comes
    // out as +/-2 LSB of visible speckle -- measured on a 2026-08-17 screenshot:
    // 2.7 LSB rms in a smooth patch of sky, peaks near 9, and strongly
    // channel-asymmetric (R 3.96 against B 1.08), which is the signature of
    // amplified dither rather than of scene detail.
    //
    // MCAS's existing noise guard cannot catch this: it keys off the 3x3 VARIANCE
    // with a threshold tuned for foliage (0.012), and LSB-scale noise sits around
    // 5e-4, three orders of magnitude below it. So this is a separate test on the
    // AMPLITUDE rather than on the structure: if the whole neighbourhood spans
    // less than a few LSB, there is nothing in it worth amplifying.
    //
    // The cost is honest and worth stating: genuine detail whose contrast is also
    // only a few LSB stops being sharpened. At the default width that is under 2%
    // of the luma range, i.e. below what survives an 8-bit display anyway.
    float lumaMin = min(min(min(bL, dL), min(fL, hL)), min(min(tlL, trL), min(blL, brL)));
    float lumaMax = max(max(max(bL, dL), max(fL, hL)), max(max(tlL, trL), max(blL, brL)));
    float localRange = max(lumaMax, eL) - min(lumaMin, eL);
    float dead = mcasInfo.NoiseParams.w;
    float floorGain = dead <= 0.0 ? 1.0 : smoothstep(dead * 0.5, dead * 1.5, localRange);

    float gain = clamp(edgeGain * noiseGain * floorGain, 0.0, 1.0);

    vec3 mn4 = min(min(b, d), min(f, h));
    vec3 mx4 = max(max(b, d), max(f, h));

    // Same anti-overshoot clamp as RCAS: solve for the strongest sharpen
    // lobe that won't push the result past the neighbourhood's own
    // min/max, then scale it by our edge/noise gain instead of RCAS's
    // single local-contrast noise term.
    //
    // ============ THE TWO DENOMINATORS HAVE OPPOSITE SIGNS ==============
    //
    // Found 2026-08-25, and it had switched this entire pass off.
    //
    // `4 * mx4` is non-negative, so max(.., +1e-8) is the right divide-by-zero
    // guard for it. `4 * mn4 - 4` is the opposite: mn4 lives in [0,1], so the
    // expression lives in [-4, 0] and is NEVER positive. max(.., +1e-8) does not
    // guard it, it REPLACES it -- the denominator becomes +1e-8, hitMax comes out
    // a large POSITIVE number instead of the small negative one RCAS derives,
    // lobeRGB follows it positive, and the `min(.., 0.0)` below then clamps the
    // lobe to exactly zero. On every pixel, at every sharpness setting.
    //
    // The result was an identity: `(0 * cross + e) / 1`. MEASURED, not argued --
    // `tools/Ratchet.java kernel` runs this pass over the accumulator's output
    // and the sharpened row came back bit-identical to the unsharpened one
    // (0.826 / 0.246 both ways on the Gaussian). The sharpness slider, the four
    // presets' sharpness values and the whole MCAS guard apparatus above were all
    // computing inputs to a multiply by zero.
    //
    // Correct guard for a non-positive denominator is min(.., -1e-8), which keeps
    // the sign and only bounds the magnitude.
    //
    // WHY IT WENT UNNOTICED, worth recording because the same trap is still open
    // elsewhere: the failure is silent and looks exactly like "the upscaler is a
    // bit soft", which is a complaint this project already had for other reasons.
    // Every A/B done on the sharpness knob after this landed compared two
    // identical images -- including the 2026-08-21 decision to lower the preset
    // sharpness to +0.03 to cure staircase artifacts on distant sea. That
    // decision cannot have done what it was credited with, and the sea will need
    // re-testing once the knob is connected again.
    //
    // ================== APPLIED 2026-08-27. WHAT DECIDED IT =================
    //
    // Held back for two days on "one cause, one build" -- correctly, since
    // connecting the sharpener changes the whole image at once. What overrode
    // that is a measurement the accumulator could not explain: the same smear
    // complaint is present on Solas and BSL and ABSENT on Bliss and
    // Complementary, and the split follows which packs sharpen the frame
    // themselves. A pass that multiplies its own sharpen by zero is exactly
    // what makes a shaderpack's sharpener the thing deciding whether the image
    // looks soft. So this is no longer a cleanup, it is the suspect.
    //
    // CALIBRATION IS NOT DONE, and shipping it that way is deliberate: the
    // slider is the control. Measured at scale 0.70 with the cubic kernel, 0.75
    // overshoots to a coarse-frequency response of 1.094 (halo), and about 0.51
    // lands on 1.000 -- so QUALITY at 100% is expected to ring slightly, and the
    // in-game sharpness percentage is what walks it back. BALANCED and
    // PERFORMANCE run at lower render scales, where the accumulator is softer
    // and more sharpening is right; they need their own sweep before any preset
    // default moves -- see tools/Ratchet.java kernel, the sharpen block.
    //
    // The acceptance test for this build is therefore NOT "is it sharper" but
    // "does Solas still smear once our own sharpener is connected".
    vec3 hitMin = min(mn4, e) / max(4.0 * mx4, vec3(1e-8));
    // min(.., -1e-8): the denominator is non-positive by construction, so the
    // guard has to bound the MAGNITUDE and keep the sign. See the note above.
    vec3 hitMax = (vec3(1.0) - max(mx4, e)) / min(4.0 * mn4 - 4.0, vec3(-1e-8));
    vec3 lobeRGB = max(-hitMin, hitMax);

    float lobe = max(-FSR_RCAS_LIMIT, min(max(lobeRGB.r, max(lobeRGB.g, lobeRGB.b)), 0.0));
    lobe *= mcasInfo.Sharpness.x * gain;

    // THE FILTER HAS A POLE AT lobe = -0.25 AND THE CLAMP ABOVE NO LONGER GUARDS
    // IT ONCE Sharpness.x CAN EXCEED 1.
    //
    // RCAS derives FSR_RCAS_LIMIT (0.1875) from the normalisation below: with a
    // sharpen multiplier in [0,1] the denominator 4*lobe+1 stays >= 0.25 and the
    // pass is a bounded unsharp mask. This mod's slider goes to 200%, which maps
    // to Sharpness.x = 1.84 -- and 4 * (-0.1875 * 1.84) + 1 = -0.38. Past
    // Sharpness.x = 1.333 the denominator crosses zero and CHANGES SIGN, so the
    // filter's high-frequency response inverts and is amplified (at 200% the gain
    // is -2.6x): an anti-aliased edge pixel gets pushed to the wrong side of the
    // edge and then clamped to black or white. That is a staircase being
    // MANUFACTURED at the last pass, on top of whatever the upscale produced, and
    // it looks identical on both the classic and the temporal path -- which is
    // exactly how the two came to look the same.
    //
    // Re-clamping after the multiply keeps the denominator >= 0.25 whatever the
    // Java side sends, including a hand-edited config.
    lobe = max(lobe, -FSR_RCAS_LIMIT);

    float rcpL = 1.0 / (4.0 * lobe + 1.0);
    vec3 result = (lobe * (b + d + f + h) + e) * rcpL;

    // BEFORE/AFTER SPLIT (Alt+U, see CompareView): left of the line, the frame
    // the upscaler was given, stretched by the bilinear sampler and NOT
    // sharpened; the grade below still applies, so both halves differ by the
    // upscale alone. Compare.x is 0 when the split is off, and no fragment has
    // x < 0.5, so the whole branch is dead then.
    if (gl_FragCoord.x < mcasInfo.Compare.x) {
        result = textureLod(CompareSampler, uv + mcasInfo.Compare.yz, 0.0).rgb;
    }

    // Color grading (see comment above): contrast around mid-gray, an
    // optional soft S-curve, luminance-zone split-toning, brightness,
    // saturation, flat tint, an optional cheap glow, then an optional ACES
    // filmic tonemap.
    //
    // Skipped outright when grading is off, which is the default and so the
    // common case. The identity parameters made every line below a mathematical
    // no-op, but the GPU still ran them -- two dot products, a mix, several
    // smoothsteps and a handful of multiply-adds on every pixel of the screen,
    // to arrive back at the colour it already had. The branch is on a value that
    // is constant for the whole pass, so it costs nothing.
    if (mcasInfo.GradeParams.w > 0.5) {
        result = (result - 0.5) * mcasInfo.GradeParams.y + 0.5;
        if (mcasInfo.GradeShadowTint.a > 0.0) {
            // Soft S-curve: deepens shadows / lifts highlights without ever
            // clipping (smoothstep saturates at 0/1 the same as the input).
            result = mix(result, smoothstep(vec3(0.0), vec3(1.0), result), mcasInfo.GradeShadowTint.a);
        }

        // Split-tone: shadows get GradeShadowTint, midtones+highlights get
        // GradeHighlightTint, blended by this pixel's own luminance. Both are
        // (0,0,0) for the flat-grade presets, so this is an inert add there.
        float zoneLuma = dot(result, vec3(0.2126, 0.7152, 0.0722));
        float shadowWeight = 1.0 - smoothstep(0.0, 0.5, zoneLuma);
        float highlightWeight = smoothstep(0.35, 1.0, zoneLuma);
        result += mcasInfo.GradeShadowTint.rgb * shadowWeight + mcasInfo.GradeHighlightTint.rgb * highlightWeight;

        result += mcasInfo.GradeParams.z;
        float gradeLuma = dot(result, vec3(0.2126, 0.7152, 0.0722));
        result = mix(vec3(gradeLuma), result, mcasInfo.GradeParams.x);
        result *= mcasInfo.GradeTint.rgb;

        if (mcasInfo.Sharpness.w > 0.0) {
            // Cheap "bloom": average of the same 3x3 neighbourhood already
            // sampled above for sharpening (zero extra fetches), added back in
            // proportion to how far that neighbourhood exceeds the glow
            // threshold -- bright neon signs/lights bleed a little color into
            // their surroundings without a real blur pass.
            vec3 neighAvg = (b + d + f + h + tl + tr + bl + br) * 0.125;
            float neighLuma = dot(neighAvg, vec3(0.2126, 0.7152, 0.0722));
            result += neighAvg * (mcasInfo.Sharpness.w * max(neighLuma - mcasInfo.EdgeParams.w, 0.0));
        }

        if (mcasInfo.GradeHighlightTint.a > 0.0) {
            // Narkowicz ACES filmic fit, blended in -- softens/rolls off bright
            // pixels for the "film" look instead of hard-clipping them.
            vec3 aces = clamp((result * (2.51 * result + 0.03)) / (result * (2.43 * result + 0.59) + 0.14), 0.0, 1.0);
            result = mix(result, aces, mcasInfo.GradeHighlightTint.a);
        }
    }

    // The split line itself, after the grade so a tint cannot hide it.
    if (mcasInfo.Compare.x > 0.0 && abs(gl_FragCoord.x - mcasInfo.Compare.x) < mcasInfo.Compare.w) {
        result = mix(clamp(result, 0.0, 1.0), vec3(1.0), 0.85);
    }

    fragColor = vec4(clamp(result, 0.0, 1.0), 1.0);
}
