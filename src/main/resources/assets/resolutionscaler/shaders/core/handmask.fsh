#version 330

// Marks every pixel covered by the hand / held item / screen effects, from
// depth alone. Frame generation must never warp those, and detecting them by
// colour cannot work: Minecraft shades the hand per polygon, so a face that
// happens to match the world behind it fails the test as a whole block.
//
// TWO SOURCES, because the hand is drawn in two entirely different places
// depending on whether a shaderpack is active:
//
// 1. VANILLA -- the real main render target's depth. Verified in this version's
//    GameRenderer#renderLevel:
//      L765  levelRenderer.renderLevel(...)      <- world, into OUR low-res target
//      L775  clearDepthTexture(main, 1.0)        <- main depth wiped
//      L776  renderItemInHand(...)               <- hand draws, writes depth
//      L779  renderScreenEffect(...)             <- overlays draw
//            ... renderLevel returns ...
//      L512  clearDepthTexture(main, 1.0)        <- wiped AGAIN before the GUI
//    So at the tail of renderLevel this buffer is 1.0 everywhere except where
//    those post-world things drew. That narrow window is why this pass runs
//    there and nowhere else -- by present time the information is gone.
//
// 2. IRIS -- the LOW-RES world depth. With a pack active, Iris cancels
//    vanilla's hand rendering (MixinItemInHandRenderer) and draws the hand
//    itself from inside LevelRenderer#renderLevel (MixinLevelRenderer ->
//    HandRenderer), so source 1 stays empty and the hand lands in our own world
//    target instead. Iris squashes it with a 0.125 z-scale
//    (HandRenderer.DEPTH), parking it at a window depth no world geometry can
//    reach; HandDepthMax is that cutoff, and is 0 when no pack is in use.
//
// Both are baked into ONE mask here rather than being tested separately in
// framegen.fsh, so that the mask can be kept for two frames and consulted for
// the previous frame too -- see FrameGenerator. Without that, the region the
// hand occupied LAST frame is unmasked, its old pixels survive in the previous
// world snapshot, and averaging them against the current background smears a
// trail behind the moving hand.

uniform sampler2D DepthSampler;     // real main target depth, full res (vanilla path)
uniform sampler2D LowDepthSampler;  // our low-res world depth (Iris path)

layout(std140) uniform HandMaskInfo {
    // x = HandDepthMax (0 disables the Iris path),
    // y = 1 when this Minecraft's depth buffer is REVERSED (1 near, 0 far),
    // zw unused
    vec4 Params;
} maskInfo;

layout(location = 0) out vec4 fragColor;

/**
 * THE DEPTH CONVENTION. Both tests below are "is this nearer than X", written
 * for the ordinary buffer; 26.2 renders reversed and would answer both of them
 * backwards -- marking the whole world as hand and the hand as world. See
 * VersionCompat#isReversedDepth.
 */
float flipDepth(float d) {
    return maskInfo.Params.y > 0.5 ? 1.0 - d : d;
}

void main() {
    // This pass and the main depth buffer are both full resolution, so exact
    // integer pixel coordinates line up. (The low-res depth below is the
    // opposite case and must use normalized UVs -- same pitfall documented in
    // framegen.fsh and accumulate.fsh.)
    ivec2 px = ivec2(gl_FragCoord.xy);
    // Slightly below 1.0 so float imprecision in the clear value cannot read as
    // geometry across the whole screen.
    bool hand = flipDepth(texelFetch(DepthSampler, px, 0).r) < 0.9999;

    if (!hand && maskInfo.Params.x > 0.0) {
        vec2 uv = gl_FragCoord.xy / vec2(textureSize(DepthSampler, 0));
        hand = flipDepth(texture(LowDepthSampler, uv).r) < maskInfo.Params.x;
    }

    fragColor = vec4(hand ? 1.0 : 0.0, 0.0, 0.0, 1.0);
}
