#version 330

// SIMPLE FRAME GENERATION -- CAMERA TURN, 2026-09-28.
//
// The first version blended the previous and the current frame. A blend adds
// no position between the two: a moving thing shows in both old places at once,
// and the eye still sees the step at the real frame rate -- measured in game as
// "the generated frames feel no different from the real ones".
//
// This version turns both frames to the camera orientation of the image's own
// moment, then blends. A mouse turn -- the motion that shows judder most -- is
// then genuinely in between, and the two frames line up instead of doubling.
// Rotation only: no depth is needed, because turning about the eye moves every
// point along the same homography whatever its distance. Walking and moving
// mobs are not corrected; that is what the quality mode is for.
//
// What is pinned to the screen (HUD, hand, menus -- simplemask.fsh) is not
// turned: it is taken from the current frame where it is. Where a turned sample
// lands off screen or on something pinned, the other frame fills in.

uniform sampler2D PrevSampler;      // previous real frame, GUI included
uniform sampler2D CurrSampler;      // current real frame, GUI included
uniform sampler2D PrevMaskSampler;  // what was pinned in the previous frame
uniform sampler2D CurrMaskSampler;  // what is pinned in the current frame

layout(std140) uniform BlendInfo {
    mat4 CurrFromT;  // NDC of this image's camera -> clip of the current frame's camera
    mat4 PrevFromT;  // the same for the previous frame
    vec4 Params;     // x = phase (share of the current frame), y = previous mask valid
} blendInfo;

layout(location = 0) out vec4 fragColor;

// Where this pixel's viewing direction lands in a source frame. Any NDC depth
// inside the frustum does: a pure rotation moves all depths alike. 0.5 is inside
// for the -1..1, 0..1 and reversed conventions alike.
bool turned(mat4 m, vec2 ndc, out vec2 uv) {
    vec4 c = m * vec4(ndc, 0.5, 1.0);
    if (c.w <= 1.0e-6) {
        uv = vec2(0.0);
        return false;
    }

    uv = c.xy / c.w * 0.5 + 0.5;
    return all(greaterThanEqual(uv, vec2(0.0))) && all(lessThanEqual(uv, vec2(1.0)));
}

void main() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    vec3 here = texelFetch(CurrSampler, px, 0).rgb;
    if (texelFetch(CurrMaskSampler, px, 0).r > 0.5) {
        fragColor = vec4(here, 1.0);
        return;
    }

    vec2 ndc = gl_FragCoord.xy / vec2(textureSize(CurrSampler, 0)) * 2.0 - 1.0;
    vec2 uvC;
    vec2 uvP;
    bool okC = turned(blendInfo.CurrFromT, ndc, uvC) && textureLod(CurrMaskSampler, uvC, 0.0).r < 0.5;
    bool okP = blendInfo.Params.y > 0.5
        && turned(blendInfo.PrevFromT, ndc, uvP)
        && textureLod(PrevMaskSampler, uvP, 0.0).r < 0.5;

    vec3 color = here;
    if (okC && okP) {
        color = mix(textureLod(PrevSampler, uvP, 0.0).rgb, textureLod(CurrSampler, uvC, 0.0).rgb, blendInfo.Params.x);
    } else if (okC) {
        color = textureLod(CurrSampler, uvC, 0.0).rgb;
    } else if (okP) {
        color = textureLod(PrevSampler, uvP, 0.0).rgb;
    }

    fragColor = vec4(color, 1.0);
}
