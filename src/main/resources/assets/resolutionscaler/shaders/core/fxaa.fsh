#version 330

// FXAA 3.11-style luma-edge anti-aliasing (Timothy Lottes' algorithm, the
// compact quality variant popularized by Simon Rodriguez's GLSL writeup).
// Уведомления об авторстве и тексты сторонних лицензий см. в THIRD_PARTY_NOTICES.md.
//
// Runs on the FULL-RES upscaled image, AFTER MEASU, BEFORE the MCAS sharpen
// (see FsrUpscaler's pass chain). It used to run pre-upscale on the low-res
// target, but that let the (old) EASU magnify FXAA's own endpoint-search
// wedges into clearly visible triangles; at full res the edges are coherent,
// the endpoint search behaves, and any residual artifact stays 1px instead of
// being upscaled. MEASU already reconstructs edges with a deliberately narrow
// ("crisp") band, so FXAA's job here is purely to clean the small residual
// aliasing that the crisp reconstruction leaves; MCAS then re-crisps texture
// detail afterward (its edge guard preserves FXAA's smoothing on the strong
// silhouette edges).
//
// Purely spatial: no history buffer, no motion vectors, no jitter -- so it
// sidesteps the whole "vanilla assumes renderLevel runs every frame" bug
// family that sank the earlier temporal experiments.
//
// REQUIRES a bilinear (LINEAR) input sampler -- it samples at fractional
// texel offsets during the edge-endpoint search.

uniform sampler2D InSampler;

layout(std140) uniform FxaaInfo {
    vec4 RcpFrame; // .xy = 1/inputResolution; .z = edgeThreshold; .w = subpixelQuality
    vec4 Search;   // .x = endpoint search step, in OUTPUT pixels; .yzw unused
} fxaaInfo;

layout(location = 0) out vec4 fragColor;

// Absolute minimum edge contrast worth touching (below this = flat area).
const float EDGE_THRESHOLD_MIN = 0.0312;

// Edge-endpoint search: how far along the edge we walk looking for its ends.
// Kept short (8, not the usual 12): Minecraft's block edges are short, so
// fewer steps suffice, it's cheaper, AND it caps how far a mis-detected edge
// can smear -- longer searches are what turn oblique edges into visible
// triangle/wedge artifacts.
const int ITERATIONS = 8;
const float QUALITY[8] = float[8](1.0, 1.0, 1.0, 1.0, 1.5, 2.0, 4.0, 8.0);

float rgb2luma(vec3 rgb) {
    // Perceptual-ish luma; sqrt keeps FXAA's contrast response in gamma space.
    return sqrt(dot(rgb, vec3(0.299, 0.587, 0.114)));
}

void main() {
    vec2 inverseScreenSize = fxaaInfo.RcpFrame.xy;
    float edgeThresholdMax = fxaaInfo.RcpFrame.z;
    float subpixelQuality = fxaaInfo.RcpFrame.w;

    // Derive the normalized UV from gl_FragCoord (texel center), matching how
    // EASU/MCAS/ColorGrade address these textures -- the shared screenquad
    // varying isn't relied on anywhere else in this pipeline.
    vec2 texCoord = gl_FragCoord.xy * inverseScreenSize;

    vec3 colorCenter = texture(InSampler, texCoord).rgb;

    // Luma at the current pixel and its 4-neighbourhood.
    float lumaCenter = rgb2luma(colorCenter);
    float lumaDown  = rgb2luma(textureOffset(InSampler, texCoord, ivec2( 0, -1)).rgb);
    float lumaUp    = rgb2luma(textureOffset(InSampler, texCoord, ivec2( 0,  1)).rgb);
    float lumaLeft  = rgb2luma(textureOffset(InSampler, texCoord, ivec2(-1,  0)).rgb);
    float lumaRight = rgb2luma(textureOffset(InSampler, texCoord, ivec2( 1,  0)).rgb);

    float lumaMin = min(lumaCenter, min(min(lumaDown, lumaUp), min(lumaLeft, lumaRight)));
    float lumaMax = max(lumaCenter, max(max(lumaDown, lumaUp), max(lumaLeft, lumaRight)));
    float lumaRange = lumaMax - lumaMin;

    // Not enough local contrast -> leave the pixel untouched.
    if (lumaRange < max(EDGE_THRESHOLD_MIN, lumaMax * edgeThresholdMax)) {
        fragColor = vec4(colorCenter, 1.0);
        return;
    }

    // Corner lumas for gradient estimation.
    float lumaDownLeft  = rgb2luma(textureOffset(InSampler, texCoord, ivec2(-1, -1)).rgb);
    float lumaUpRight   = rgb2luma(textureOffset(InSampler, texCoord, ivec2( 1,  1)).rgb);
    float lumaUpLeft    = rgb2luma(textureOffset(InSampler, texCoord, ivec2(-1,  1)).rgb);
    float lumaDownRight = rgb2luma(textureOffset(InSampler, texCoord, ivec2( 1, -1)).rgb);

    float lumaDownUp    = lumaDown + lumaUp;
    float lumaLeftRight = lumaLeft + lumaRight;
    float lumaLeftCorners  = lumaDownLeft + lumaUpLeft;
    float lumaDownCorners  = lumaDownLeft + lumaDownRight;
    float lumaRightCorners = lumaDownRight + lumaUpRight;
    float lumaUpCorners    = lumaUpRight + lumaUpLeft;

    // Is the edge horizontal or vertical?
    float edgeHorizontal = abs(-2.0 * lumaLeft + lumaLeftCorners)
                         + abs(-2.0 * lumaCenter + lumaDownUp) * 2.0
                         + abs(-2.0 * lumaRight + lumaRightCorners);
    float edgeVertical   = abs(-2.0 * lumaUp + lumaUpCorners)
                         + abs(-2.0 * lumaCenter + lumaLeftRight) * 2.0
                         + abs(-2.0 * lumaDown + lumaDownCorners);
    bool isHorizontal = (edgeHorizontal >= edgeVertical);

    // Pick the two lumas across the edge, and the step direction toward the
    // steeper side.
    float luma1 = isHorizontal ? lumaDown : lumaLeft;
    float luma2 = isHorizontal ? lumaUp : lumaRight;
    float gradient1 = luma1 - lumaCenter;
    float gradient2 = luma2 - lumaCenter;
    bool is1Steepest = abs(gradient1) >= abs(gradient2);
    float gradientScaled = 0.25 * max(abs(gradient1), abs(gradient2));

    float stepLength = isHorizontal ? inverseScreenSize.y : inverseScreenSize.x;
    float lumaLocalAverage;
    if (is1Steepest) {
        stepLength = -stepLength;
        lumaLocalAverage = 0.5 * (luma1 + lumaCenter);
    } else {
        lumaLocalAverage = 0.5 * (luma2 + lumaCenter);
    }

    // Shift half a texel onto the edge boundary.
    vec2 currentUv = texCoord;
    if (isHorizontal) {
        currentUv.y += stepLength * 0.5;
    } else {
        currentUv.x += stepLength * 0.5;
    }

    // Walk both directions along the edge looking for its endpoints.
    //
    // THE STEP IS ONE LOW-RES PIXEL, NOT ONE OUTPUT PIXEL. What FXAA is measuring
    // is the run length of a staircase step, and after a 0.75 upscale that step
    // is 1.33 output pixels long -- so a one-output-pixel walk spends most of its
    // iterations inside a single step, comparing lumas that were interpolated
    // from the same pair of low-res texels. The endpoint test then trips late or
    // not at all within the 8 iterations, the run comes out mismeasured, and the
    // blend that should smooth the staircase is too weak. Stepping at the
    // staircase's own period puts the search back in the units the aliasing
    // actually has. Search.x is 1 / renderScale, in output pixels.
    vec2 offset = (isHorizontal ? vec2(inverseScreenSize.x, 0.0) : vec2(0.0, inverseScreenSize.y)) * fxaaInfo.Search.x;
    vec2 uv1 = currentUv - offset;
    vec2 uv2 = currentUv + offset;

    float lumaEnd1 = rgb2luma(texture(InSampler, uv1).rgb) - lumaLocalAverage;
    float lumaEnd2 = rgb2luma(texture(InSampler, uv2).rgb) - lumaLocalAverage;
    bool reached1 = abs(lumaEnd1) >= gradientScaled;
    bool reached2 = abs(lumaEnd2) >= gradientScaled;
    bool reachedBoth = reached1 && reached2;

    if (!reached1) uv1 -= offset;
    if (!reached2) uv2 += offset;

    if (!reachedBoth) {
        for (int i = 2; i < ITERATIONS; i++) {
            if (!reached1) {
                lumaEnd1 = rgb2luma(texture(InSampler, uv1).rgb) - lumaLocalAverage;
                reached1 = abs(lumaEnd1) >= gradientScaled;
            }
            if (!reached2) {
                lumaEnd2 = rgb2luma(texture(InSampler, uv2).rgb) - lumaLocalAverage;
                reached2 = abs(lumaEnd2) >= gradientScaled;
            }
            if (!reached1) uv1 -= offset * QUALITY[i];
            if (!reached2) uv2 += offset * QUALITY[i];
            if (reached1 && reached2) break;
        }
    }

    // Distance to each endpoint -> which side we're closer to.
    float distance1 = isHorizontal ? (texCoord.x - uv1.x) : (texCoord.y - uv1.y);
    float distance2 = isHorizontal ? (uv2.x - texCoord.x) : (uv2.y - texCoord.y);
    bool isDirection1 = distance1 < distance2;
    float distanceFinal = min(distance1, distance2);
    float edgeThickness = (distance1 + distance2);
    float pixelOffset = -distanceFinal / edgeThickness + 0.5;

    // Only offset if the local luma variation is consistent with the edge.
    bool isLumaCenterSmaller = lumaCenter < lumaLocalAverage;
    bool correctVariation = ((isDirection1 ? lumaEnd1 : lumaEnd2) < 0.0) != isLumaCenterSmaller;
    float finalOffset = correctVariation ? pixelOffset : 0.0;

    // Sub-pixel anti-aliasing (blend a low-pass estimate for thin features).
    float lumaAverage = (1.0 / 12.0) * (2.0 * (lumaDownUp + lumaLeftRight) + lumaLeftCorners + lumaRightCorners);
    float subPixelOffset1 = clamp(abs(lumaAverage - lumaCenter) / lumaRange, 0.0, 1.0);
    float subPixelOffset2 = (-2.0 * subPixelOffset1 + 3.0) * subPixelOffset1 * subPixelOffset1;
    float subPixelOffsetFinal = subPixelOffset2 * subPixelOffset2 * subpixelQuality;
    finalOffset = max(finalOffset, subPixelOffsetFinal);

    // Sample the final anti-aliased color.
    vec2 finalUv = texCoord;
    if (isHorizontal) {
        finalUv.y += finalOffset * stepLength;
    } else {
        finalUv.x += finalOffset * stepLength;
    }
    fragColor = vec4(texture(InSampler, finalUv).rgb, 1.0);
}
