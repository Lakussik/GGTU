#version 330

// Builds, ONCE per frame, the "is something drawn on top of the world here"
// mask that framegen.fsh needs -- so that shader can answer the question with a
// single one-byte fetch instead of recomputing it from four textures at every
// tap of its dilation rings.
//
// WHY THIS PASS EXISTS (it is the single biggest cost saving in frame
// generation). framegen.fsh tests the UI condition at 17 positions per pixel:
// the pixel itself plus two 8-tap dilation rings. Each of those tests used to
// read FOUR textures (this frame's hand mask, the previous frame's hand mask,
// the finished frame, the world-only snapshot) -- 68 texture fetches per output
// pixel, against roughly 24 for everything else the shader does. World pixels
// far from any UI paid all 68, every frame, because nothing short-circuits when
// the answer is "no". At 1080p that is ~140 million fetches per synthetic frame
// for a question whose answer is identical for every tap that lands on the same
// texel.
//
// Computing it once into a RED8 texture costs 4 fetches per pixel here and
// turns each of those 17 tests into 1 fetch of one byte: 68 -> 17+4 = 21.
// AMD's FSR3 frame interpolation is structured the same way -- its disocclusion
// masks are their own pass writing a texture, not a gather repeated inside the
// interpolation shader.
//
// The RESULT IS IDENTICAL, not an approximation: every signal below is a
// per-texel test, and framegen samples this mask NEAREST with clamp-to-edge,
// which resolves to exactly the texel the old clamped texelFetch read.
//
// The signals are unioned into ONE flag, 0 or 1. Which of them fired used
// to be preserved as reason * 0.25, purely so the frame-generation debug view
// could colour-code by cause; that diagnostic is gone, and carrying a label
// nothing reads would only be a trap for the next person to touch uidilate.fsh
// -- which now takes a MAXIMUM over this field and would silently rank
// "HUD" above "hand".
//
// THE COLOUR TEST USES texelFetch ON BOTH INPUTS, AND BOTH ARE BOUND NEAREST.
// This is load-bearing and cost several rounds of debugging before: in
// framegen.fsh the world snapshot must be bound LINEAR (the warp gathers from
// it at fractional offsets), and comparing a LINEAR-filtered sample against a
// NEAREST one differs by a lot across any texture, which made the test fire all
// over the screen. Here the pass has no other job, so the snapshot is bound
// NEAREST and the two images -- which are byte-identical wherever nothing was
// drawn on top -- compare exactly as intended.

uniform sampler2D FullSampler;          // finished frame N (world + hand + HUD)
uniform sampler2D WorldCurrSampler;     // world-only snapshot of frame N
uniform sampler2D HandMaskSampler;      // hand/held item/screen effects, this frame
// Frame N as it stood the instant before the GUI: world AND hand, nothing over
// them (FrameGenerator#handFrame). Only read for G; when the smooth hand is off
// nobody reads G, and the world snapshot is bound here instead.
uniform sampler2D HandFrameSampler;

layout(std140) uniform UiMaskInfo {
    vec4 Params;  // x = HUD colour-difference epsilon, yzw unused
} uiInfo;

layout(location = 0) out vec4 fragColor;

// The colour test: the finished frame differs from {@code s} here by more than
// 8-bit noise, i.e. something was drawn over it afterwards.
bool differs(sampler2D s, ivec2 p) {
    vec3 delta = abs(texelFetch(FullSampler, p, 0).rgb - texelFetch(s, p, 0).rgb);
    return max(max(delta.r, delta.g), delta.b) > uiInfo.Params.x;
}

void main() {
    // Every input here is full resolution, exactly like this pass, so integer
    // pixel coordinates line up. (The LOW-res depth textures elsewhere in this
    // pipeline are the opposite case and must use normalized UVs -- the pitfall
    // documented in framegen.fsh and accumulate.fsh.)
    ivec2 px = ivec2(gl_FragCoord.xy);

    // WHERE THE HAND *WAS* IS NO LONGER PINNED HERE -- 2026-08-31.
    //
    // This used to union in the previous frame's mask, on the grounds that the
    // old hand still sits in the previous world snapshot and would otherwise be
    // averaged into the current background as a trail. The reasoning was right
    // and the cure was in the wrong place, twice over:
    //
    //  - it never actually ran. The flag it depended on was cleared earlier in
    //    the same frame, so the "previous" mask handed to this pass was the
    //    current one (fixed in FrameGenerator).
    //  - pinning is what leaves a ring. A pinned pixel shows the scene at time N
    //    inside a picture of time N-f, displaced from its neighbours by f*mv, and
    //    the pinned region here is as wide as the hand's motion -- so the faster
    //    things moved, the brighter the outline. That is the reported halo.
    //
    // framegen.fsh now drops the WEIGHT of whichever gather lands on the hand, in
    // either frame, and keeps the other one: same protection, no pinned region,
    // no ring. This pass is back to its own pixel's own verdict.
    float flag = texelFetch(HandMaskSampler, px, 0).r > 0.5 || differs(WorldCurrSampler, px) ? 1.0 : 0.0;

    // ======================================================================
    // G: WHAT WAS DRAWN OVER THE WORLD *AND* THE HAND -- 2026-09-27
    // ======================================================================
    //
    // With the smooth hand (HandMotion) framegen.fsh draws the hand itself,
    // shifted, and only the HUD may still be pinned to the real frame. G is that
    // HUD. It was derived from R, and two builds in a row it was wrong where the
    // hand and the HUD meet, because R cannot tell them apart there:
    //
    //  - 2026-09-26 cleared G on the hand and two pixels around it (the hand's
    //    antialiased rim fails the world-only colour test and would read as
    //    HUD). Anything drawn over the hand then went with it: "the hotbar
    //    floats when the hand goes behind it", and a menu's dark backdrop over
    //    the hand's rim was rebuilt from the undimmed world -- a bright outline.
    //  - the same day's patch looked a few pixels away for an overlay. It
    //    fixed the backdrop and not the hotbar.
    //
    // The question is not "does this differ from the world" but "does this
    // differ from the world AND the hand", and that picture exists: the main
    // target at the tail of the level render, after the hand and before the GUI.
    // FrameGenerator copies it there, and the test is exact -- the hand, its rim
    // and everything under it are equal in both, only what the GUI drew is not.
    float hudOnly = differs(HandFrameSampler, px) ? 1.0 : 0.0;

    fragColor = vec4(flag, hudOnly, 0.0, 1.0);
}
