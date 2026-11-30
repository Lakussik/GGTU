#version 330

// What the simple frame generation must NOT turn with the camera -- 2026-09-28.
// One flag per pixel: the HUD, menus, the first-person hand and anything else
// drawn over the world after the level render.
//
// The hand gets into the picture two ways, so this runs in two steps:
//  - STEP 1, at the end of the level render (Params.w = 1): Iris draws the hand
//    INSIDE the level render, where only depth tells it apart -- Iris squashes
//    it below a fixed value (the cutoff the accumulator and the quality mode
//    use). It must be read now: without the upscaler Minecraft clears that
//    depth before the frame is shown.
//  - STEP 2, at present (Params.w = 0): vanilla draws its hand, and everyone
//    the GUI, AFTER the level render, so the finished frame differs from the
//    snapshot taken then. Exact: where nothing was drawn on top the two are the
//    same bytes. Step 1's verdict is folded in.

uniform sampler2D FullSampler;        // step 2: finished frame -- world, hand, GUI; step 1: only its size
uniform sampler2D LevelSampler;       // step 2: the frame at the end of the level render
uniform sampler2D WorldDepthSampler;  // step 1: depth of the world render (low-res when upscaling)
uniform sampler2D HandSampler;        // step 2: step 1's result

layout(std140) uniform SimpleMaskInfo {
    vec4 Params;  // x = colour epsilon, y = Iris hand depth cutoff (0 = off), z = reversed depth, w = step 1
} maskInfo;

layout(location = 0) out vec4 fragColor;

void main() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    bool pinned;
    if (maskInfo.Params.w > 0.5) {
        pinned = false;
        if (maskInfo.Params.y > 0.0) {
            vec2 uv = gl_FragCoord.xy / vec2(textureSize(FullSampler, 0));
            float depth = texture(WorldDepthSampler, uv).r;
            if (maskInfo.Params.z > 0.5) {
                depth = 1.0 - depth;
            }

            pinned = depth < maskInfo.Params.y;
        }
    } else {
        vec3 delta = abs(texelFetch(FullSampler, px, 0).rgb - texelFetch(LevelSampler, px, 0).rgb);
        pinned = max(max(delta.r, delta.g), delta.b) > maskInfo.Params.x
            || texelFetch(HandSampler, px, 0).r > 0.5;
    }

    fragColor = vec4(pinned ? 1.0 : 0.0, 0.0, 0.0, 1.0);
}
