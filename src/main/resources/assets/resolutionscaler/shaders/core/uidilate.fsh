#version 330

// Dilates the UI mask (uimask.fsh) into a HALF-RESOLUTION "is there anything
// drawn on top of the world NEARBY" field, so framegen.fsh can answer that with
// one fetch instead of walking two 8-tap rings.
//
// WHY DILATION EXISTS AT ALL: the hand silhouette is pixel-exact (it comes from
// a depth buffer), but its ANTIALIASED boundary pixels are a blend of hand and
// world, and the HUD is detected by colour difference, which is exact only
// where the HUD actually differs from the world behind it. Both need a margin.
// The two error directions are not symmetric -- calling a world pixel "UI" just
// shows the real frame there (correct content, merely not interpolated), while
// calling a hand pixel "world" warps part of the hand away from the rest and is
// immediately visible -- so the margin is deliberately generous.
//
// WHY HALF RESOLUTION IS THE RIGHT PLACE FOR IT: this field is a safety margin
// several pixels wide by definition. It has no meaningful detail at the pixel
// scale, so computing it at half density and reading it back per full-res pixel
// costs nothing that matters, and the 25 taps below are paid for a quarter of
// the pixels. framegen.fsh went from 17 mask fetches per pixel to 2 (this
// field, plus the raw mask for its own pixel).
//
// COVERAGE, AND WHY IT SHRANK ON 2026-08-30. This was a 5x5 grid at stride 2,
// i.e. a margin of 4 full-res pixels, and the note here used to say the margin
// was "deliberately generous" because a world pixel next to the hand warps with
// the hand's motion and that is immediately visible.
//
// That was true, and it was a symptom rather than a reason: the world pixel
// inherited the hand's motion vector because the hand won the closest-depth
// arbitration in framegen.fsh. Excluding hand samples from that arbitration
// fixes the cause, and then the margin only has to cover what it was always
// nominally for -- the antialiased boundary pixels of the hand's silhouette,
// which blend hand and world, and the HUD's colour test, which is exact only
// where the HUD actually differs from the world behind it. Both are about a
// pixel wide.
//
// So: 3x3 at stride 2, a margin of 2 full-res pixels, 9 taps instead of 25. A
// narrower margin is also a BETTER one -- every pixel inside it shows the real
// frame instead of the interpolated one, so the margin is the region where
// generation does nothing.
//
// ==========================================================================
// A RAMP, NOT A FLAG -- 2026-08-30, AND THIS IS THE HALO FIX
// ==========================================================================
//
// This field used to carry max(reason): a pixel was either inside the margin or
// outside it, and framegen.fsh returned the real frame for everything inside.
// So a blob several pixels wider than the hand showed the world at time N while
// everything around it showed the world at time N-0.5, with a HARD boundary
// between the two. During a pan those two times are a few pixels apart on
// screen, and a step discontinuity between two shifted copies of the same
// texture is exactly an outline. It rode along with the hand, and it got worse
// the faster the view moved -- running, jumping, and worst of all on elytra,
// which is precisely what was reported.
//
// The margin is now a DISTANCE RAMP: 1.0 on the mask itself, falling to 0 at
// the edge of the neighbourhood, so the composite crossfades between the real
// frame and the interpolated one over those few pixels instead of cutting. The
// safety property is unchanged -- every pixel that used to read "UI nearby"
// still gets some real frame, and the mask's own pixels still get all of it --
// but the transition no longer has an edge for the eye to lock onto.
//
// The distance is measured to the TAP, not to the true silhouette, so the ramp
// is quantised to the 2 px tap stride. That is invisible after the bilinear
// upsample the composite reads this with, and a true distance transform would
// cost a second pass to remove a step nobody can see.

uniform sampler2D UiMaskSampler;  // full-res raw mask from uimask.fsh (RGBA8: R all, G HUD only)

layout(location = 0) out vec4 fragColor;

// Farthest a tap sits from the texel centre, in full-res pixels: the corner of
// the 3x3 stride-2 grid, plus the half-pixel between the two full-res pixels
// this half-res texel stands for.
const float MARGIN_RADIUS = 3.0;

void main() {
    ivec2 maxCoord = textureSize(UiMaskSampler, 0) - ivec2(1);
    // This pass draws at half res, so its integer fragment coord IS the half-res
    // texel index; the covered full-res pixels are 2*i and 2*i+1.
    ivec2 base = ivec2(gl_FragCoord.xy) * 2 + ivec2(1);

    // R: the margin around everything drawn over the world, as always.
    // G: the same margin around the HUD alone -- see uimask.fsh's G. Same taps,
    // one more compare each.
    float nearby = 0.0;
    float nearbyHud = 0.0;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            ivec2 offset = ivec2(x, y) * 2;
            ivec2 p = clamp(base + offset, ivec2(0), maxCoord);
            vec2 m = texelFetch(UiMaskSampler, p, 0).rg;
            float falloff = max(1.0 - length(vec2(offset)) * (1.0 / MARGIN_RADIUS), 0.0);
            nearby = max(nearby, (m.r > 0.5 ? 1.0 : 0.0) * falloff);
            nearbyHud = max(nearbyHud, (m.g > 0.5 ? 1.0 : 0.0) * falloff);
        }
    }

    fragColor = vec4(nearby, nearbyHud, 0.0, 1.0);
}
