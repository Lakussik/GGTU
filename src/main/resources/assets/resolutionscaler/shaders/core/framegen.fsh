#version 330

// Frame generation, FULL-RESOLUTION composite: synthesize the temporal MIDPOINT
// between the previous and current world frames, so it can be presented just
// before the real current frame (see FrameGenerator.java for the surrounding
// design + why this is not the reverted frame-SKIPPING work -- every real frame
// still renders in full, this only adds an extra synthetic present).
//
// ---------------------------------------------------------------------------
// WHAT RUNS WHERE, AND WHY THE SPLIT PRESERVES SHARPNESS
//
// This shader is now the last of five passes, and deliberately the only one at
// full resolution that touches colour:
//
//   handmask.fsh        full res  - hand/held-item silhouette, from depth
//   uimask.fsh          full res  - the three "drawn on top of world" signals
//                                   collapsed into one byte per pixel
//   uidilate.fsh        HALF res  - that mask dilated into a safety margin
//   framegenreject.fsh  HALF res  - motion + disagreement -> how much of each
//                                   region must fall back to the real frame
//   framegen.fsh (here) full res  - reconstruct motion, gather colour, compose
//
// The tempting version of "make generation cheaper" is to render the whole
// synthetic frame at half resolution and upscale it. That is NOT done, because
// the synthetic frame alternates with real frames dozens of times a second: a
// softer synthetic frame does not look slightly softer, it looks like the image
// pulsing between sharp and blurry. So every quantity that carries DETAIL --
// the two colour gathers, the UI decision at the hand's edge -- stays at full
// resolution here, and only the quantities that are smooth by construction (a
// multi-pixel safety margin; a disagreement measured over a +/-3 px blur) were
// moved to half resolution.
//
// The MOTION VECTOR is reconstructed here, per full-res pixel, at full
// precision -- it was NOT moved to the half-res pass even though that would
// have been cheaper. Motion vector fields are DISCONTINUOUS at silhouettes (the
// entire reason the closest-depth dilation below exists), and bilinearly
// interpolating one across a silhouette smears the foreground's motion onto the
// background, which is exactly the artifact being guarded against.
// ---------------------------------------------------------------------------
//
// Motion vectors are reconstructed exactly the way accumulate.fsh does it, from
// the low-res depth buffer + the camera matrices -- same validated
// camera-reprojection math, no separate motion-vector pass or texture:
//   InvViewProjCurr unprojects this pixel's depth -> camera-relative position,
//   + DeltaCam (between-frame camera translation),
//   ViewProjPrev projects it as the previous camera saw it,
//   mv = uv - prevUv   (i.e. mv maps CURRENT -> PREVIOUS)
//
// PHASE WARP: a surface at position p in a synthetic frame at phase f was at
// p - f*mv in the previous frame and p + (1-f)*mv in the current one, so we
// gather from both and mix them by f. At f = 0.5 that is the midpoint average
// this pass did for its whole life before 3x generation; the generalisation is
// what lets two synthetic frames sit at 1/3 and 2/3 between the same pair.
//
// ---------------------------------------------------------------------------
// TWO CORRECTNESS GUARDS, both standard TAA/FSR technique, both added after
// the first cut showed artifacts across the world (not just the hand):
//
// 1. MOTION VECTOR DILATION (closest-depth). The gather above gets ONE motion
//    vector per output pixel, but at any depth discontinuity -- block edges,
//    foliage, anything near the camera against a far background -- adjacent
//    pixels genuinely move by very different amounts. Using the centre
//    pixel's own vector tears such edges apart, because background pixels
//    right next to a moving foreground edge get gathered from where the
//    background was, while the edge itself moved elsewhere. The standard fix
//    is to take the motion vector of the CLOSEST (nearest-camera) sample in a
//    small neighbourhood, so a whole edge region warps coherently with the
//    foreground object that dominates it.
//
// 1b. THE VECTOR MUST BE TAKEN WHERE THE SURFACE IS -- 2026-09-05. The gather
//    above reads the motion vector at THIS pixel, but this pixel belongs to the
//    SYNTHETIC frame, and the vector field is only defined on the grid of the
//    CURRENT one. The surface shown here sits at uv + (1-f)*mv of ITSELF in that
//    frame, so the vector has to be solved for rather than sampled -- two
//    fixed-point steps do it. See the block at the refinement below for the
//    measurement, which says this is the single largest error in the pass at
//    low frame rates and no error at all at high ones.
//
// 2. DISAGREEMENT REJECTION. Interpolation is only meaningful where the same
//    surface is visible in BOTH source frames. Where something got occluded
//    or revealed between them, the two gathers land on genuinely different
//    surfaces and averaging them produces the classic semi-transparent
//    ghost/double image. It also catches translucent/reflective content, whose
//    colour does not follow the geometry its motion vector describes: animated
//    wave normals, screen-space reflections and refraction are view-dependent,
//    and under many shaderpacks the readable depth belongs to the OPAQUE
//    geometry BEHIND the surface anyway. Not interpolating a pixel is
//    invisible; doubling a reflection is not.
//    That measurement now lives in framegenreject.fsh (half res) and arrives
//    here as RejectSampler; see that file for why it downsamples losslessly.
// ---------------------------------------------------------------------------
//
// HAND AND HUD ARE NEVER WARPED. Warping them is the single ugliest artifact
// naive interpolation produces: the crosshair, hotbar and held item smear on
// every camera movement, because their pixels inherit motion from whatever
// world geometry is behind them. Same problem FSR3 solves with a dedicated UI
// composition step.

uniform sampler2D WorldPrevSampler;  // world-only, frame N-1
uniform sampler2D WorldCurrSampler;  // world-only, frame N
uniform sampler2D FullSampler;       // finished frame N (world + hand + HUD)
// Low-res DEPTH32 attachment of the world target. MUST be sampled with
// texture(uv) (normalized) and bound NEAREST -- depth is low-res while this
// pass draws at full res, so full-res pixel coords would not line up. Same
// pitfall documented in accumulate.fsh.
uniform sampler2D DepthSampler;
// This pixel's OWN exact UI verdict (uimask.fsh), full res, one byte, 0 or 1.
// MUST be bound NEAREST: the hand's silhouette is pixel-exact and interpolating
// it would push the "all real frame" region half a pixel outward.
uniform sampler2D UiMaskSampler;
// The same mask dilated into a safety margin (uidilate.fsh), HALF res. Bound
// LINEAR, unlike the raw mask: since 2026-08-30 this is a RAMP -- how much of
// the real frame this pixel needs, 1 at the silhouette and 0 at the edge of the
// margin -- so a smooth upsample is exactly what is wanted, and quantising it
// back to half-res steps would put the outline straight back.
uniform sampler2D UiNearbySampler;
// The hand's silhouette in each of the two source frames, full res, one byte.
// Bound LINEAR, unlike UiMaskSampler, because these are read at the GATHER
// positions rather than at this pixel: a hard 0/1 answer there would leave a
// one-pixel step between "averaged both sides" and "took one side" running right
// around the hand, and one texel of bilinear ramp is all that step needs.
uniform sampler2D HandCurrSampler;
uniform sampler2D HandPrevSampler;
// How much of this region must fall back to the real frame (framegenreject.fsh),
// HALF res, 0 = interpolate fully, 1 = real frame. Bound LINEAR: this one IS an
// intensity, and a smooth upsample is exactly what is wanted.
uniform sampler2D RejectSampler;
// The entity motion field (EntityVelocity.java): one true screen-space vector
// per moving entity, splatted over its screen box, RG = 16-bit x, BA = 16-bit y,
// all-zero = no entity. Any resolution, bound NEAREST. Only read when Flags.z
// says it holds this frame's field; otherwise something else is bound here.
uniform sampler2D EntityVelSampler;
// Frame N-1's depth, same grid and binding as DepthSampler (a copy kept from the
// previous frame, FrameGenerator#prevDepthView). Only read when PrevInfo.z says
// it is that frame's -- see solveVisibility.
uniform sampler2D PrevDepthSampler;

layout(std140) uniform FrameGenInfo {
    vec4 Params;           // xy = full-res size, zw = the half-res passes' size
    mat4 InvViewProjCurr;  // inverse(projCurr * viewRotCurr), unjittered
    mat4 ViewProjPrev;     // projPrev * viewRotPrev, unjittered
    vec4 DeltaCam;         // xyz = camPosCurr - camPosPrev; w = hasPrev ? 1 : 0
    // z = PHASE: where this synthetic frame sits between the two real ones.
    //     0 = the previous frame exactly, 1 = the current one. 0.5 is the
    //     midpoint, which is the only value that existed before 3x generation.
    // w = HAND DEPTH CUTOFF: with a shaderpack, Iris draws the hand into our own
    //     low-res world target squashed to a near window depth, so anything
    //     closer than this in DepthSampler is the hand and not the world. 0 with
    //     no pack, where the hand never reaches that buffer at all.
    vec4 Jitter;           // xy = jitter added to the current projection, z = phase, w = hand cutoff
    // x = 1 when this Minecraft's depth buffer is REVERSED (1 near, 0 far),
    // y = 1 when its CLIP SPACE runs z from 0 to 1 rather than -1 to 1.
    // Two independent facts, and 26.2 changed both at once -- see flipDepth()
    // and depthToNdcZ(). APPENDED at the end of the block, the only place a
    // std140 block can gain a field without moving every offset before it.
    // FrameGenerator#INFO_BYTES grew with it.
    // z = 1 when EntityVelSampler holds this frame's entity field,
    // w = its encoding range (EntityVelocity.MV_RANGE). Both were free slots
    // of this vec4, so the block did not change size.
    vec4 Flags;
    // THE SMOOTH HAND -- 2026-09-26, appended like Flags. HandDelta takes a point
    // of the hand from its view position in frame N to where it was in N-1
    // (B(N-1) * inverse(B(N)), see HandMotion). HandParams: x = 1 when that is
    // valid this cycle, y = tan of half the hand's vertical FOV, z = aspect,
    // w = the distance the hand is unprojected at. FrameGenerator#INFO_BYTES
    // grew by 80 with them.
    mat4 HandDelta;
    vec4 HandParams;
    // THE CAMERA OF THE SYNTHETIC INSTANT -- 2026-09-27, appended like the rest.
    // projection x view rotation of a camera Jitter.z of the way from the
    // previous real frame to the current one (rotation slerped, projection
    // lerped; FrameGenerator#viewProjAt). Camera-relative to its own position,
    // which sits (1 - phase) * DeltaCam behind the current one. INFO_BYTES 336.
    mat4 ViewProjMid;
    // VISIBILITY -- 2026-09-27, appended. The previous frame's unprojection
    // (inverse of ViewProjPrev) and the current frame's projection (inverse of
    // InvViewProjCurr), and PrevInfo: xy = the jitter frame N-1 was rendered
    // with, z = 1 when PrevDepthSampler holds its depth. INFO_BYTES 480.
    mat4 InvViewProjPrev;
    mat4 ViewProjCurr;
    vec4 PrevInfo;
    // 2026-09-30, appended (INFO_BYTES 608): the unproject-then-project chain
    // of each solve at a fixed depth, as one matrix -- see midJacobian.
    mat4 MidFromCurr;
    mat4 MidFromPrev;
} fgInfo;

layout(location = 0) out vec4 fragColor;

/**
 * THE DEPTH CONVENTION. Minecraft 26.2 renders REVERSED -- 1.0 at the near
 * plane, 0.0 in the sky -- and every comparison here is written for the ordinary
 * one: the dilation picks the SMALLEST depth as the nearest, and the hand sits
 * BELOW the cutoff. `1.0 - raw` is exact; see VersionCompat#isReversedDepth.
 *
 * <p>An involution, and used in both directions: the unprojection needs the raw
 * value back, because it goes through the real projection matrix.
 */
float flipDepth(float d) {
    return fgInfo.Flags.x > 0.5 ? 1.0 - d : d;
}

/**
 * THE OTHER HALF OF THE DEPTH CONVENTION, AND A DIFFERENT QUESTION. flipDepth
 * is about which END of the range is near; this is about how WIDE the range is.
 * 26.2 on OpenGL calls glClipControl(GL_LOWER_LEFT, GL_ZERO_TO_ONE) and builds
 * its projection with zZeroToOne = true, so its clip z runs 0..1 and the window
 * depth sampled here IS the ndc z; everywhere else the two differ by the usual
 * affine map. Only the unprojection below may ask -- every comparison in this
 * file works on canonical window depth, which is 0..1 on every version. See
 * VersionCompat#isZeroToOneDepth.
 */
float depthToNdcZ(float rawDepth) {
    return fgInfo.Flags.y > 0.5 ? rawDepth : rawDepth * 2.0 - 1.0;
}

// Above this screen-space motion (fraction of the screen per frame) the
// midpoint gather degenerates -- neighbouring pixels' true motion diverges too
// much from the single mv sampled here -- so fall back to the real frame.
// Must stay in step with framegenreject.fsh's copy.
//
// 0.25 -> 1.0 ON 2026-09-27, AND IT WAS THE "SMOOTH ONLY IN THE MIDDLE" REPORT.
// A turn moves the screen edge ~2.5x faster than the centre (sec^2 of the
// ~51 degrees the edge sits at on the game's 102-degree horizontal FOV), so at
// 10-20 real fps the edges crossed 0.25 long before the centre did and fell
// back to the real frame: tools/Interp.java "края", 10 fps, 180 deg/s -- 93 %
// of the edges and 7 % of the centre. The reason the limit existed -- the
// vector sampled at the wrong point -- is gone twice over now (the solve
// below), and with it the limit only ever hurt: at every speed measured, no
// limit gave the same or a lower error. 1.0 is kept as a guard for a teleport,
// where both gathers leave the screen anyway.
const float MAX_MOTION = 1.0;
// Where that fallback STARTS, as a fraction of MAX_MOTION. It used to be a hard
// cut at the limit, and a hard cut is what made it visible: motion varies
// smoothly across the screen, so the limit is a CONTOUR LINE through the image,
// and either side of that line came from a different instant in time. On elytra
// -- where a large part of the screen sits near the limit -- that contour swept
// across the picture as an outline. Fading over the last quarter costs a little
// interpolation that would have been honest, and removes the edge.
const float MOTION_FADE_START = 0.75;
// Width, in pixels, of the crossfade at the frame border. A gather that lands
// just outside is clamped to the edge texel, which is very nearly right for one
// or two pixels and completely wrong beyond that -- so its weight is ramped out
// over exactly that distance instead of being switched off at the boundary.
const float EDGE_FEATHER_PX = 2.0;

// Neighbourhood radius, in pixels, for closest-depth motion vector dilation.
const float MV_DILATE_RADIUS = 2.0;
// How far the centre depth may deviate from its neighbours' average, as a
// fraction of their own spread, before this counts as a silhouette rather than
// a smoothly receding surface. Higher = dilate less often.
const float MV_DILATE_CURVATURE = 0.25;
// Newton steps of the solve for the surface this pixel shows (see solveCamera
// below). Two, measured with tools/Interp.java "края": plain fixed-point steps
// needed four to reach what two Newton steps reach at the screen edge, and two
// plain ones left the edge error at 42-70 against Newton's 23-31. Must stay in
// step with framegenreject.fsh's copy.
const int MV_SOLVE_STEPS = 2;
// The straight-line path kept for the frameGenCameraSolve A/B, with the limit
// and the step count it had.
const int MV_REFINE_STEPS = 2;
const float MAX_MOTION_LINEAR = 0.25;
// framegenreject.fsh's blur radius, needed here for the entity arbitration
// below, which has to measure what that pass measures.
const float DISAGREEMENT_BLUR_RADIUS = 3.0;
// How clearly the entity vector has to beat the camera one. accumulate.fsh's
// value and for its reason: a plain "smaller wins" flips on 8-bit noise where
// both candidates are equally right, and the camera vector is the one that is
// exactly correct everywhere except on the entity itself.
const float ENTITY_WIN_MARGIN = 0.8;

// Screen-space motion of the surface at p (with the given depth), mapping the
// current frame back to the previous one.
vec2 motionAt(vec2 p, float depth) {
    if (fgInfo.DeltaCam.w < 0.5) {
        return vec2(0.0);
    }

    // THE FAR PLANE STILL MOVES ON SCREEN. The guard here used to also return
    // zero for depth >= 1.0 as a way of skipping the sky. A point at infinity
    // does not move when the camera translates, but it sweeps across the screen
    // when the camera TURNS -- and Distant Horizons draws its LOD terrain beyond
    // the vanilla far plane, so that detailed terrain lands at exactly 1.0 here
    // and was being treated as sky. Every generated frame therefore left the
    // whole distant landscape standing still while the near world moved under
    // it. Same bug, same fix, as accumulate.fsh (2026-08-14): unproject just
    // short of the plane, which gives the rotational component exactly and gets
    // only the parallax wrong, and parallax at the far plane is nothing.
    depth = min(depth, 0.999999);

    // BOTH ENDS OF THE SUBTRACTION BELOW MUST BE IN THE SAME SPACE.
    //
    // The depth buffer was rendered WITH jitter, so the texel at p holds the
    // geometry belonging at the unjittered position p + Jitter.xy * 0.5 (in UV
    // units; Jitter is in NDC). That is what adding the jitter to the NDC below
    // corrects for -- so the unprojected point is the one at p + Jitter/2, and
    // subtracting the raw p leaves a residual of exactly -jitter/2.
    //
    // That residual is a fresh sub-pixel offset EVERY FRAME, and here it is
    // worse than it was in the accumulator: the midpoint warp gathers at
    // p +/- mv/2, so with a perfectly still camera the synthesised frame is
    // pulled a random fraction of a pixel away from the real one it sits
    // between. Half the frames on screen are synthetic, so that reads as a
    // constant shimmer, and in motion it adds to the real vector as a random
    // error that grows with the frame time -- i.e. exactly the "artifacts and
    // trails below 150 fps" that survived the accumulator fixes.
    vec2 ndcXY = p * 2.0 - 1.0 + fgInfo.Jitter.xy;
    // BACK TO RAW, AND INTO THE PLATFORM'S OWN CLIP RANGE, for the unprojection:
    // InvViewProjCurr is the matrix the frame was really rendered with --
    // reversed where the platform is, 0..1 where the platform is. Everything else
    // here works in the canonical convention -- see flipDepth() and depthToNdcZ().
    float ndcZ = depthToNdcZ(flipDepth(depth));

    vec4 posH = fgInfo.InvViewProjCurr * vec4(ndcXY, ndcZ, 1.0);
    vec3 camRelPos = posH.xyz / posH.w;

    vec3 prevRelPos = camRelPos + fgInfo.DeltaCam.xyz;
    vec4 prevClip = fgInfo.ViewProjPrev * vec4(prevRelPos, 1.0);
    if (prevClip.w <= 0.0) {
        return vec2(0.0);
    }
    vec2 prevUv = (prevClip.xy / prevClip.w) * 0.5 + 0.5;
    vec2 currUnjittered = p + fgInfo.Jitter.xy * 0.5;
    return currUnjittered - prevUv;
}

// ==================================================================
// THE CAMERA OF THE SYNTHETIC INSTANT -- 2026-09-27
// ==================================================================
//
// Everything before this placed a synthetic pixel on the STRAIGHT LINE between
// where its surface stands in the two real frames: p = q - (1-f) * mv. That is
// right for a camera that slides and wrong for one that TURNS, because a turn
// moves a point across the screen as the tangent of its angle, not linearly.
// Halfway through the turn in time is not halfway along the line on screen,
// and the miss grows toward the edges: 1028 px of focal length, the edge at 51
// degrees, 9 degrees of turn in half a frame -- about 14 px. It was the other
// half of "only the middle of the screen is smooth at 10-20 fps" (the first
// half was MAX_MOTION), and it was not only at the edges:
//
//   tools/Interp.java "края", RMSE in 8-bit levels, centre third / outer sixths
//                            straight line     this camera     ceiling
//   20 fps, turn 180 deg/s   52.5 / 70.9       12.2 / 23.1     11.9 / 26.6
//   15 fps, turn 180 deg/s   59.2 / 69.0       12.5 / 26.3     11.2 / 31.5
//   10 fps, turn 180 deg/s   60.3 / 70.0       16.6 / 24.1     12.2 / 36.3
//   10 fps, walk + turn      59.7 / 67.8       15.7 / 49.8     12.5 / 35.9
//   (the real frame repeated, i.e. no generation at all: ~70 / ~72)
//
// So the synthetic frame is now what it is supposed to be: a picture taken by
// a camera partway between the two -- ViewProjMid -- and the pixel shows the
// surface X that camera sees there. X is found by Newton on
// Pmid(X(q)) = uv, q being where the surface sits in the current frame's
// depth; the gathers are then q itself and Pprev(X). For the static world this
// is exact wherever the solve converges, which is why the centre lands on the
// ceiling.
//
// NEWTON, NOT THE PLAIN FIXED POINT the old loop was. Where a turn stretches
// the screen unevenly the plain step overshoots by the stretch, and at the
// edge that is 40 %: four plain steps reached what two Newton steps do. The
// derivative is taken by finite difference with the depth FROZEN, so it costs
// two projections and no texture fetch.

// Camera-relative position, in the CURRENT frame, of the surface whose depth
// texel is read at p -- motionAt's unprojection, jitter correction included.
vec3 unprojectCurr(vec2 p, float depth) {
    vec2 ndcXY = p * 2.0 - 1.0 + fgInfo.Jitter.xy;
    float ndcZ = depthToNdcZ(flipDepth(min(depth, 0.999999)));
    vec4 posH = fgInfo.InvViewProjCurr * vec4(ndcXY, ndcZ, 1.0);
    return posH.xyz / posH.w;
}

// Where the camera of the synthetic instant sees a point given relative to the
// CURRENT camera; false when the point is behind it.
// d(projectMid(unproject(q, depth)))/dq, analytic. At a fixed depth that chain
// is one homography H (FrameGenerator puts it in MidFromCurr/MidFromPrev), and
// the derivative of p = c.xy / c.w * 0.5 + 0.5 with c = H * (q * 2 - 1 + jitter,
// z, 1) is two columns of H. It replaced two more projected points per Newton
// step (the one-texel difference); Interp measured the same error either way.
mat2 midJacobian(bool prevSide, vec2 q, float depth) {
    mat4 H = prevSide ? fgInfo.MidFromPrev : fgInfo.MidFromCurr;
    vec2 jitter = prevSide ? fgInfo.PrevInfo.xy : fgInfo.Jitter.xy;
    vec4 c = H * vec4(q * 2.0 - 1.0 + jitter, depthToNdcZ(flipDepth(min(depth, 0.999999))), 1.0);
    float w2 = c.w * c.w;
    return mat2((H[0].xy * c.w - c.xy * H[0].w) / w2, (H[1].xy * c.w - c.xy * H[1].w) / w2);
}

bool projectMid(vec3 rel, out vec2 p) {
    vec4 clip = fgInfo.ViewProjMid * vec4(rel + (1.0 - fgInfo.Jitter.z) * fgInfo.DeltaCam.xyz, 1.0);
    p = (clip.xy / max(clip.w, 1e-6)) * 0.5 + 0.5;
    return clip.w > 0.0;
}

// The two gather positions for the static world at synthetic pixel uv.
// {@code mv0} is the dilated vector the solve starts from. A step that lands on
// the hand is not taken, exactly as in the loop this replaces: the answer stays
// at the last position that was world.
void solveCamera(vec2 uv, vec2 mv0, float handCutoff, vec2 texel, out vec2 uvPrev, out vec2 uvCurr) {
    float phase = fgInfo.Jitter.z;
    uvPrev = uv - mv0 * phase;
    uvCurr = uv + mv0 * (1.0 - phase);
    if (fgInfo.DeltaCam.w < 0.5) {
        return;
    }

    // frameGenCameraSolve OFF (DeltaCam.w == 1): the straight-line fixed point
    // this replaced, step for step -- the A/B of 2026-09-27.
    if (fgInfo.DeltaCam.w < 1.5) {
        vec2 mv = mv0;
        for (int i = 0; i < MV_REFINE_STEPS; i++) {
            vec2 q = uv + mv * (1.0 - phase);
            float zq = flipDepth(texture(DepthSampler, q).r);
            if (zq < handCutoff) {
                break;
            }
            mv = motionAt(q, zq);
        }
        uvPrev = uv - mv * phase;
        uvCurr = uv + mv * (1.0 - phase);
        return;
    }

    vec2 q = uvCurr;
    vec2 qWorld = q;
    float zWorld = -1.0;
    for (int i = 0; i <= MV_SOLVE_STEPS; i++) {
        float zq = flipDepth(texture(DepthSampler, q).r);
        if (zq < handCutoff) {
            break;
        }
        qWorld = q;
        zWorld = zq;
        if (i == MV_SOLVE_STEPS) {
            break;
        }

        vec2 pm;
        if (!projectMid(unprojectCurr(q, zq), pm)) {
            break;
        }
        vec2 step = uv - pm;
        mat2 jac = midJacobian(false, q, zq);
        if (determinant(jac) > 0.05) {
            step = inverse(jac) * step;
        }
        q += step;
    }

    // Never reached the world (the start sat on the hand): the dilated vector
    // as it was, which is what the old loop left in place too.
    if (zWorld < 0.0) {
        return;
    }

    vec4 prevClip = fgInfo.ViewProjPrev * vec4(unprojectCurr(qWorld, zWorld) + fgInfo.DeltaCam.xyz, 1.0);
    uvCurr = qWorld + fgInfo.Jitter.xy * 0.5;
    uvPrev = prevClip.w > 0.0 ? (prevClip.xy / prevClip.w) * 0.5 + 0.5 : uvCurr;
}

// ==================================================================
// WHICH SURFACE IS VISIBLE AT THE SYNTHETIC INSTANT -- 2026-09-27
// ==================================================================
//
// "At a low frame rate the edges of blocks shake and double." At a silhouette
// the background behind the edge is uncovered or covered between the frames,
// so it is visible in only ONE of them. Everything above decides the surface
// from the CURRENT frame's depth alone and gathers colour from both sides;
// where the two sides see different surfaces it either averaged them (the
// double edge) or fell back to the real frame N, whose edge stands somewhere
// else (the shake).
//
// Frame interpolators proper reason about visibility instead, and this does
// with the one thing that was missing, the previous frame's depth: solve the
// surface on EACH frame's depth, the nearer of the two that converged is what
// the synthetic camera sees, and it is then tested against the other frame's
// depth -- visible there: gather both sides; hidden there: gather only its own.
// A one-sided pixel has nothing to disagree with, so the rejection pass leaves
// it alone (its `both` is 0), which is exactly right: it is not a guess.
//
//   tools/Interp.java "грани", RMSE within +/-16 px of depth edges / share of
//   that band thrown back to the real frame, game FOV:
//                          camera solve     visibility    ceiling
//   20 fps strafe          53.3 / 41 %      13.6 / 2 %    23.0
//   15 fps sprint-strafe   58.0 / 48 %      13.3 / 3 %    30.4
//   10 fps walk + turn     50.9 / 31 %      22.4 / 3 %    25.7
//   10 fps strafe + turn   53.0 / 2 %       46.0 / 30 %   37.2  (worst case)
// (below the ceiling because the ceiling blends both sides even where one is
// hidden). Turns alone are unchanged or better: the prev side also covers what
// enters from the screen edge.

// Relative + absolute tolerance, in blocks along the view axis, for "the same
// surface" and "not hidden". Interp's values.
const float VIS_REL = 0.02;
const float VIS_ABS = 0.05;
// How close, in full-res pixels, a solve must land to count as converged.
const float SOLVE_TOL_PX = 1.0;

float depthOn(bool prevSide, vec2 p) {
    return flipDepth(prevSide ? texture(PrevDepthSampler, p).r : texture(DepthSampler, p).r);
}

// Position relative to the CURRENT camera of the surface in that frame's depth
// at p. Frame N-1's jitter and camera: prev-relative minus DeltaCam.
vec3 unprojectOn(bool prevSide, vec2 p, float depth) {
    if (!prevSide) {
        return unprojectCurr(p, depth);
    }
    vec2 ndcXY = p * 2.0 - 1.0 + fgInfo.PrevInfo.xy;
    float ndcZ = depthToNdcZ(flipDepth(min(depth, 0.999999)));
    vec4 posH = fgInfo.InvViewProjPrev * vec4(ndcXY, ndcZ, 1.0);
    return posH.xyz / posH.w - fgInfo.DeltaCam.xyz;
}

// Distance along the synthetic camera's view axis.
float midDistance(vec3 rel) {
    return (fgInfo.ViewProjMid * vec4(rel + (1.0 - fgInfo.Jitter.z) * fgInfo.DeltaCam.xyz, 1.0)).w;
}

// Newton on Pmid(X(q)) = uv over one frame's depth, from `start`. False when it
// did not land within SOLVE_TOL_PX or met the hand.
bool solveOn(bool prevSide, vec2 uv, vec2 start, float handCutoff, vec2 texel, out vec2 q, out vec3 x) {
    q = start;
    x = vec3(0.0);
    for (int i = 0; i < MV_SOLVE_STEPS; i++) {
        float z = depthOn(prevSide, q);
        vec2 pm;
        if (z < handCutoff || !projectMid(unprojectOn(prevSide, q, z), pm)) {
            return false;
        }
        vec2 step = uv - pm;
        mat2 jac = midJacobian(prevSide, q, z);
        if (determinant(jac) > 0.05) {
            step = inverse(jac) * step;
        }
        q += step;
    }

    float z = depthOn(prevSide, q);
    x = unprojectOn(prevSide, q, z);
    vec2 pm;
    return z >= handCutoff && projectMid(x, pm) && length((pm - uv) / texel) < SOLVE_TOL_PX;
}

// Whether the point x (relative to the current camera) is visible in frame N
// or N-1, and where it lands there (unjittered). Off screen, behind the camera
// or behind that frame's depth -- including the hand -- is not visible.
bool visibleIn(bool prevSide, vec3 x, out vec2 at) {
    vec4 clip = prevSide ? fgInfo.ViewProjPrev * vec4(x + fgInfo.DeltaCam.xyz, 1.0) : fgInfo.ViewProjCurr * vec4(x, 1.0);
    at = (clip.xy / max(clip.w, 1e-6)) * 0.5 + 0.5;
    if (clip.w <= 0.0 || any(lessThan(at, vec2(0.0))) || any(greaterThan(at, vec2(1.0)))) {
        return false;
    }
    // The depth texel at p holds what sits at p + jitter/2 -- see motionAt.
    vec2 p = at - (prevSide ? fgInfo.PrevInfo.xy : fgInfo.Jitter.xy) * 0.5;
    vec3 xb = unprojectOn(prevSide, p, depthOn(prevSide, p));
    float wb = prevSide ? (fgInfo.ViewProjPrev * vec4(xb + fgInfo.DeltaCam.xyz, 1.0)).w : (fgInfo.ViewProjCurr * vec4(xb, 1.0)).w;
    return wb >= clip.w * (1.0 - VIS_REL) - VIS_ABS;
}

// The camera solve's gathers, re-decided by visibility. `sides` = weights of
// the (prev, curr) gathers: 1 both, or 0 on the side that cannot see it.
void solveVisibility(vec2 uv, vec2 mv0, float handCutoff, vec2 texel, out vec2 uvPrev, out vec2 uvCurr, out vec2 sides) {
    solveCamera(uv, mv0, handCutoff, texel, uvPrev, uvCurr);
    sides = vec2(1.0);
    if (fgInfo.DeltaCam.w < 1.5 || fgInfo.PrevInfo.z < 0.5) {
        return;
    }

    // The current side: solveCamera's answer, checked for convergence.
    vec2 qc = uvCurr - fgInfo.Jitter.xy * 0.5;
    float zc0 = depthOn(false, qc);
    vec3 xc = unprojectCurr(qc, zc0);
    vec2 pmc;
    bool okC = zc0 >= handCutoff && projectMid(xc, pmc) && length((pmc - uv) / texel) < SOLVE_TOL_PX;
    // The previous side, started where the current surface stood in N-1.
    vec2 qp;
    vec3 xp;
    bool okP = solveOn(true, uv, uvPrev - fgInfo.PrevInfo.xy * 0.5, handCutoff, texel, qp, xp);
    if (!okC && !okP) {
        return;
    }

    if (okC && okP) {
        float dc = midDistance(xc);
        float dp = midDistance(xp);
        if (abs(dc - dp) <= VIS_REL * min(dc, dp) + VIS_ABS) {
            uvPrev = qp + fgInfo.PrevInfo.xy * 0.5;
            return;
        }
        okC = dc < dp;
        okP = !okC;
    }

    vec2 other;
    if (okC) {
        if (visibleIn(true, xc, other)) {
            uvPrev = other;
        } else {
            uvPrev = uvCurr;
            sides = vec2(0.0, 1.0);
        }
    } else {
        uvPrev = qp + fgInfo.PrevInfo.xy * 0.5;
        if (visibleIn(false, xp, other)) {
            uvCurr = other;
        } else {
            uvCurr = uvPrev;
            sides = vec2(1.0, 0.0);
        }
    }
}

// How much a gather at `p` can be trusted: 1 well inside the frame, falling to
// 0 once it is EDGE_FEATHER_PX outside it. Separable, because the two axes are
// independent and a corner should be as weak as the product says.
//
// The ramp starts AT the border rather than inside it, so nothing that is fully
// on screen is ever weakened -- this only replaces a hard reject with a fade,
// it never throws away a valid sample.
float edgeWeight(vec2 p, vec2 feather) {
    vec2 d = min(p, vec2(1.0) - p);
    vec2 w = clamp(d / feather + 1.0, 0.0, 1.0);
    return w.x * w.y;
}

// Four bilinear taps at the corners of the radius, ~4x4 texels of average --
// framegenreject.fsh's disagreement blur, shared so the two cannot drift.
vec3 blurAt(sampler2D s, vec2 p, vec2 bl) {
    return (texture(s, p + vec2( bl.x,  bl.y)).rgb
          + texture(s, p + vec2(-bl.x,  bl.y)).rgb
          + texture(s, p + vec2( bl.x, -bl.y)).rgb
          + texture(s, p + vec2(-bl.x, -bl.y)).rgb) * 0.25;
}

// Decodes the entity field at p; false where no moving entity was splatted.
// The same decode as accumulate.fsh: the encoder never writes an all-zero
// texel, so all-zero is the "nothing here" the RGBA8 format has no channel for.
bool entityVectorAt(vec2 p, out vec2 mvEnt) {
    vec4 ev = textureLod(EntityVelSampler, p, 0.0);
    if (!any(greaterThan(ev, vec4(0.0)))) {
        mvEnt = vec2(0.0);
        return false;
    }
    vec2 unit = vec2(
        dot(ev.rg, vec2(255.0 * 256.0, 255.0)) * (1.0 / 65535.0),
        dot(ev.ba, vec2(255.0 * 256.0, 255.0)) * (1.0 / 65535.0)
    );
    mvEnt = (unit * 2.0 - 1.0) * fgInfo.Flags.w;
    return true;
}

// ==================================================================
// MOBS GET THEIR OWN MOTION -- 2026-09-23
// ==================================================================
//
// Everything above reconstructs motion from depth and the CAMERA, which is
// exact for anything nailed to the world and simply false for a mob, a player,
// a dropped item or a minecart: those pixels were handed the motion of the
// background behind them, the two gathers landed on different things, and the
// disagreement test threw the entity back to the real frame. So a mob walking
// past a still camera moved at the REAL frame rate while everything around it
// moved at the generated one -- the one case the removed static-camera gate
// was supposed to have opened up. The comment in FrameGenerator#generate had
// been claiming otherwise since A1; the field was simply never bound here.
//
// The field is one rigid vector per entity over its screen BOX, which is
// fatter than the silhouette and knows nothing about limbs. So, exactly as in
// accumulate.fsh, it is a CANDIDATE and has to earn the pixel: each vector is
// scored by how well its two gathers agree, on the same blur the rejection
// pass uses, and the entity one wins only by a clear margin. On the body the
// camera vector gathers two unrelated backgrounds and loses; on the rim of the
// box it gathers the same background twice and wins.
//
// Like the depth, the field lives on the CURRENT frame's grid, and the entity
// shown at this synthetic pixel is at uv + (1-f)*mv of itself there. The field
// is piecewise constant, so one step of the same fixed-point solve is exact.
//
// COST: one fetch per pixel when the field is live, and the 16-tap arbitration
// only inside an entity's box. Nothing at all when nothing moves on its own.
//
// Takes and returns GATHER POSITIONS since 2026-09-27: the camera candidate is
// no longer a straight-line vector (see solveCamera). The entity one still is
// -- a mob's own motion has no camera to be shot from.
void chooseEntityGathers(vec2 uv, float phase, vec2 bl, inout vec2 uvPrev, inout vec2 uvCurr) {
    if (fgInfo.Flags.z < 0.5) {
        return;
    }
    vec2 mvEnt;
    if (!entityVectorAt(uv, mvEnt)) {
        return;
    }
    vec2 refined;
    if (entityVectorAt(uv + mvEnt * (1.0 - phase), refined)) {
        mvEnt = refined;
    }
    vec2 entPrev = uv - mvEnt * phase;
    vec2 entCurr = uv + mvEnt * (1.0 - phase);
    vec3 dCam = abs(blurAt(WorldPrevSampler, uvPrev, bl) - blurAt(WorldCurrSampler, uvCurr, bl));
    vec3 dEnt = abs(blurAt(WorldPrevSampler, entPrev, bl) - blurAt(WorldCurrSampler, entCurr, bl));
    if (dot(dEnt, vec3(1.0)) < dot(dCam, vec3(1.0)) * ENTITY_WIN_MARGIN) {
        uvPrev = entPrev;
        uvCurr = entCurr;
    }
}

// The world at this pixel for this phase. {@code full} is what to fall back to
// wherever interpolation is not credible -- the real frame, except under a hand
// that has moved away (see main). {@code uiWeight} is how much of it to take for
// being next to something drawn over the world.
vec3 synthWorld(vec2 uv, vec2 size, vec3 full, float uiWeight) {
    // (The UI test that used to open this function lives in main now: which
    // mask it reads depends on whether the hand is drawn separately.)

    // --- Guard 1: motion vector dilation, ONLY at real depth discontinuities ---
    //
    // Closest-depth dilation borrows a NEIGHBOUR's motion vector for this
    // pixel. At a silhouette that is exactly right -- the edge region should
    // move with the foreground object. On a continuous surface it is simply
    // wrong, and the error is worst precisely where depth changes fastest: a
    // floor seen at a grazing angle. A neighbour 2 px away then sits at a
    // noticeably different depth, so its motion vector sends the gather several
    // pixels off, and across fine texture detail that produces a large colour
    // disagreement -- which the guard below then rejects. Colour-coding the
    // synthetic frame showed exactly this: sky (no depth variation) clean,
    // grazing floor almost entirely rejected, buildings in between.
    //
    // So dilate only where there is an actual discontinuity. On a smooth
    // surface -- however steeply it recedes -- depth varies almost linearly
    // across these taps, so the centre sits close to the average of each
    // opposing pair; at a silhouette it does not. Measuring that deviation
    // against the pair's own spread keeps the test free of any absolute depth
    // scale, so it needs NO linearization -- which matters, because
    // linearizing depth is what broke the reverted depth features under
    // Distant Horizons' differing far plane.
    vec2 md = MV_DILATE_RADIUS / size;
    vec2 c1 = uv + vec2(-md.x, -md.y);
    vec2 c2 = uv + vec2( md.x, -md.y);
    vec2 c3 = uv + vec2(-md.x,  md.y);
    vec2 c4 = uv + vec2( md.x,  md.y);

    float dc = flipDepth(texture(DepthSampler, uv).r);
    float z1 = flipDepth(texture(DepthSampler, c1).r);
    float z2 = flipDepth(texture(DepthSampler, c2).r);
    float z3 = flipDepth(texture(DepthSampler, c3).r);
    float z4 = flipDepth(texture(DepthSampler, c4).r);

    float deviation = max(abs(dc - (z1 + z4) * 0.5), abs(dc - (z2 + z3) * 0.5));
    float spread = max(abs(z1 - z4), abs(z2 - z3));

    // THE HAND MUST NOT WIN THIS ARBITRATION, AND THAT IS THE HALO -- 2026-08-30.
    //
    // Closest-depth dilation hands a pixel the motion vector of the nearest
    // sample around it, which is right at a silhouette. But with a shaderpack the
    // hand sits in this very depth buffer at a near window depth, so it is the
    // closest sample by an enormous margin, and EVERY world pixel within the
    // dilation radius of the hand was being warped with the HAND'S motion. The
    // hand swings fast -- running, jumping, and worst of all on elytra -- so
    // those pixels were gathered from somewhere unrelated, and the result was a
    // rim of wrong world tracking the hand's outline. Feathering the mask on
    // 2026-08-30 softened that rim without removing it, because the rim was never
    // the mask's edge: it was this.
    //
    // Excluding hand samples costs one compare per tap and no fetches. It is
    // exactly right rather than a mitigation -- a world pixel's motion is the
    // world's, whatever happens to be floating in front of it -- and it is a
    // no-op without a shaderpack, where the cutoff is 0 and the hand was never in
    // this buffer.
    float handCutoff = fgInfo.Jitter.w;
    vec2 bestPos = uv;
    float bestDepth = dc;
    if (deviation > MV_DILATE_CURVATURE * spread + 1e-6) {
        if (z1 < bestDepth && z1 >= handCutoff) { bestDepth = z1; bestPos = c1; }
        if (z2 < bestDepth && z2 >= handCutoff) { bestDepth = z2; bestPos = c2; }
        if (z3 < bestDepth && z3 >= handCutoff) { bestDepth = z3; bestPos = c3; }
        if (z4 < bestDepth && z4 >= handCutoff) { bestDepth = z4; bestPos = c4; }
    }

    vec2 mv = motionAt(bestPos, bestDepth);
    float phase = fgInfo.Jitter.z;

    // ==================================================================
    // Guard 1b: SOLVE for the vector instead of sampling it -- 2026-09-05
    // ==================================================================
    //
    // THE ERROR THIS REMOVES IS FIRST ORDER AND IT IS THE BIGGEST ONE IN THE
    // PASS. Everything above hands this pixel the motion vector sampled AT this
    // pixel. But this pixel belongs to the synthetic frame at phase f, while the
    // vector field is only defined on the grid of the CURRENT frame -- and the
    // surface that shows up here is not the one standing here in the current
    // frame, it is the one at q = uv + (1-f)*mv(q). Sampling mv(uv) instead of
    // mv(q) is therefore wrong by (dmv/dx) * (1-f) * mv, i.e. by an amount that
    // grows with the SQUARE of the frame time: the vector grows as the frame
    // gets longer, and so does the distance over which the field is being
    // extrapolated. Nothing about it needs a discontinuity or a moving object;
    // it is there on a perfectly smooth field, and perspective alone makes the
    // field vary across the screen by tens of percent.
    //
    // WHY IT SHOWED UP AS "GENERATION IS FINE AT 165 AND MUSH AT 22". That
    // square is the whole story, and tools/Interp.java prints it against a
    // rendered ground-truth midpoint (RMSE in 8-bit levels, and how much of the
    // screen the disagreement test had to throw away):
    //
    //   real fps    before          after
    //      165      7.01 / 0.1 %    7.01 / 0.1 %     <- identical, nothing to fix
    //       60      9.94 / 1.4 %    8.01 / 0.3 %
    //       40     18.48 / 7.0 %    9.67 / 0.2 %
    //       22     43.74 / 32.2 %  22.25 / 0.1 %
    //       15     56.85 / 48.8 %  36.88 / 0.2 %
    //
    // The second number is the one that was visible: at 22 fps a THIRD of the
    // screen was failing the disagreement test and falling back to the real
    // frame, and at 3x's first phase 40 %. Not because interpolation was
    // impossible there -- because the two gathers were being placed on opposite
    // sides of the true surface, by half the extrapolation error each, so they
    // disagreed with each other by the whole of it. That is the same fallback
    // whose cost is written out below: real-frame content sitting unwarped
    // inside a picture of another instant.
    //
    // The fix is the standard fixed-point solve, and it converges instantly
    // here because the field is nearly affine: |(1-f) * dmv/dx| is a few percent
    // even at 15 fps. Two steps; a third moves nothing (measured).
    //
    // THE HAND IS EXCLUDED THE SAME WAY THE ARBITRATION ABOVE EXCLUDES IT. A
    // step that lands on the hand would hand this world pixel the hand's motion,
    // which is exactly the halo fixed on 2026-08-30 -- so a step onto the hand
    // is not taken at all, and the vector stays whatever the last honest step
    // made it.
    //
    // The dilation above is untouched on purpose: it answers a different
    // question (which of several surfaces near a silhouette owns this pixel),
    // and measurement says the two do not overlap -- starting the refinement
    // from the dilated vector or from the raw one gives the same answer to two
    // decimals in every case tested, so the dilation's guarantees are kept for
    // free.
    //
    // SUPERSEDED 2026-09-27 by solveCamera, which keeps this block's reasoning
    // and replaces its straight line: the fixed point above was solved for
    // q = uv + (1-f)*mv(q), i.e. with the synthetic pixel on the line between
    // the two real positions, and for a turning camera that line is not where
    // the surface is at the synthetic instant. Same start, same hand exclusion.
    vec2 uvPrev;
    vec2 uvCurr;
    vec2 sides;
    solveVisibility(uv, mv, handCutoff, 1.0 / size, uvPrev, uvCurr, sides);

    // AFTER the solve, and with framegenreject.fsh's own blur: that pass makes
    // the same choice, and the two have to agree or it judges a gather this one
    // never makes. See chooseEntityGathers.
    // A one-sided pixel was decided by depth, not by a vector, and its two
    // gathers are one position: there is nothing for the entity test to compare.
    if (sides.x * sides.y > 0.5) {
        chooseEntityGathers(uv, phase, DISAGREEMENT_BLUR_RADIUS / size, uvPrev, uvCurr);
    }

    // Too much motion to interpolate credibly -> fade back to the real frame.
    // A RAMP, not a cut: see MOTION_FADE_START. The whole motion between the
    // two real frames, as the vector it replaced measured it.
    float maxMotion = fgInfo.DeltaCam.w > 1.5 ? MAX_MOTION : MAX_MOTION_LINEAR;
    float motionFade = smoothstep(maxMotion * MOTION_FADE_START, maxMotion, length(uvCurr - uvPrev));
    if (motionFade >= 1.0) {
        return full;
    }

    // A gather leaving the screen has no data behind it (disocclusion at the
    // frame edge); clamp-to-edge smears a border stripe if it is simply used.
    //
    // Rejecting the pixel whenever EITHER side falls off was needlessly harsh,
    // and it showed: turning the view lit the screen edges up, which is
    // precisely where and when the smoothness is wanted. During a pan the two
    // gathers travel in OPPOSITE directions, so at any given edge usually only
    // one of them leaves the screen -- the other is still a valid, correctly
    // warped sample of that surface at the midpoint.
    //
    // WHAT CHANGED 2026-08-30: that decision was still BINARY, so along the
    // border there was a line, one pixel wide, where the output jumped from
    // (a+b)/2 to b alone. The two differ by half the parallax between the
    // frames, i.e. by more the faster the view turns, and a step of that size
    // reads as a bright seam framing the picture -- the "edges" half of the
    // report. Both sides are weights now, ramped out over EDGE_FEATHER_PX, and
    // the composite is their weighted mean: the seam becomes a two-pixel
    // crossfade, and where both weights die the pixel lands on the real frame
    // continuously instead of snapping to it.
    //
    // THE PHASE RIDES IN THE SAME WEIGHTS. A synthetic frame at phase f is
    // (1-f) of the previous frame and f of the current one, so the phase is
    // just another factor on each side's weight -- which means the border
    // crossfade and the phase mix are ONE division rather than two blends that
    // could disagree about what to do when a side is missing.
    // ==================================================================
    // A GATHER THAT LANDS ON THE HAND IS THE HALO -- 2026-08-31
    // ==================================================================
    //
    // With a shaderpack the hand is BAKED INTO BOTH WORLD SNAPSHOTS (Iris draws
    // it inside renderLevel, into our own target). So a world pixel whose gather
    // travels far enough to reach where the hand is -- or where it WAS -- comes
    // back with hand colour, and that is a rim of hand around the hand. Its width
    // is the gather distance, i.e. the frame's motion, which is why it grew as
    // the frame rate fell: exactly the report, twice over.
    //
    // The previous two attempts both treated a SYMPTOM. Feathering the UI margin
    // softened the rim; excluding the hand from the closest-depth arbitration
    // stopped world pixels inheriting the hand's motion VECTOR. Neither touched
    // the colour actually being fetched.
    //
    // WHY THIS IS NOT ANOTHER FALLBACK TO THE REAL FRAME. Pinning such a pixel to
    // the real frame is what every earlier guard did, and it is the other half of
    // the same artifact: real-frame content is the scene at time N sitting
    // unwarped inside a picture of time N-f, so it is displaced from its
    // surroundings by f*mv -- a ring that gets brighter the faster the view moves.
    // Killing the offending SIDE's weight instead leaves the other gather, which
    // is the same surface warped to the same instant, so the transition is
    // invisible: the two gathers of a correctly tracked surface differ only by
    // what changed between the frames, not by the parallax between them.
    //
    // Two fetches, and the branch is on a uniform -- no pack, no hand in these
    // buffers, no cost.
    float handPrev = 0.0;
    float handCurr = 0.0;
    if (handCutoff > 0.0) {
        handPrev = texture(HandPrevSampler, uvPrev).r;
        handCurr = texture(HandCurrSampler, uvCurr).r;
    }

    vec2 feather = EDGE_FEATHER_PX / size;
    float wPrev = edgeWeight(uvPrev, feather) * (1.0 - phase) * (1.0 - handPrev) * sides.x;
    float wCurr = edgeWeight(uvCurr, feather) * phase * (1.0 - handCurr) * sides.y;
    float wTotal = wPrev + wCurr;

    if (wTotal <= 0.0) {
        return full;
    }

    // FULL-RESOLUTION gathers: this is the sharpness of the synthetic frame, and
    // the reason nothing about the colour path was moved to half res.
    vec3 a = texture(WorldPrevSampler, uvPrev).rgb;
    vec3 b = texture(WorldCurrSampler, uvCurr).rgb;
    vec3 warped = (a * wPrev + b * wCurr) / wTotal;

    // --- Guard 2: disagreement rejection, measured in framegenreject.fsh ---
    // Soft rather than a hard cut: a pixel that disagrees slightly is partly
    // interpolated instead of thrown away outright. The binary version wasted
    // every borderline pixel, and borderline is where most of the screen sat.
    //
    // Three reasons to prefer the real frame, combined by taking the strongest:
    // the disagreement test, the motion fade, and the UI margin. All three are
    // continuous, which is the whole point -- every one of them used to be a
    // hard edge somewhere on screen.
    float rejected = max(max(texture(RejectSampler, uv).r, motionFade), uiWeight);
    return mix(warped, full, rejected);
}

// Where a hand point seen at uv in frame N was in frame N-1, as a UV offset.
// Unprojected onto the plane the hand sits on, moved by the pose delta, and
// projected back with the hand's own projection (see HandMotion).
vec2 handMotion(vec2 uv) {
    float t = fgInfo.HandParams.y;
    float aspect = fgInfo.HandParams.z;
    float dist = fgInfo.HandParams.w;
    vec2 ndc = uv * 2.0 - 1.0;
    vec4 v = vec4(ndc.x * t * aspect * dist, ndc.y * t * dist, -dist, 1.0);
    vec4 p = fgInfo.HandDelta * v;
    float w = max(-p.z, 1e-3);
    vec2 ndcPrev = vec2(p.x / (w * t * aspect), p.y / (w * t));
    return (ndcPrev - ndc) * 0.5;
}

void main() {
    vec2 size = fgInfo.Params.xy;
    vec2 uv = gl_FragCoord.xy / size;

    vec3 full = texture(FullSampler, uv).rgb;
    vec4 uiHere = texture(UiMaskSampler, uv);
    vec4 uiNear = texture(UiNearbySampler, uv);

    // --- Hand / HUD: keep sharp, straight from the real frame ---
    // Two fetches, where this used to walk 17 taps over four textures: the
    // pixel's own exact verdict (full res, so the hand's edge stays pixel
    // accurate and gets ALL of the real frame) and the precomputed nearby-UI
    // margin (half res, because a multi-pixel safety margin has no pixel-scale
    // detail to lose).
    //
    // The margin arrives as a RAMP now rather than a flag -- see uidilate.fsh
    // for why the hard version drew an outline around the hand -- so it is
    // carried to the end of the shader as a blend weight instead of being an
    // early return. Only a pixel that is fully UI can leave now, and that one is
    // free: it skips the gathers entirely.
    if (fgInfo.HandParams.x < 0.5) {
        float uiWeight = max(uiHere.r, uiNear.r);
        if (uiWeight >= 0.999) {
            fragColor = vec4(full, 1.0);
            return;
        }

        fragColor = vec4(synthWorld(uv, size, full, uiWeight), 1.0);
        return;
    }

    // ======================================================================
    // THE SMOOTH HAND -- 2026-09-26
    // ======================================================================
    //
    // Only the HUD (G channels) is still pinned to the real frame. The hand is
    // drawn here, from the real frame, at (1 - phase) of the way back to where
    // it was one real frame earlier -- see HandMotion for where that motion
    // comes from. The offset is evaluated at this pixel rather than solved for
    // its source: the hand's motion field varies by a fraction of a pixel across
    // the offset itself, which is far below what a solve would correct.
    float hud = max(uiHere.g, uiNear.g);
    if (hud >= 0.999) {
        fragColor = vec4(full, 1.0);
        return;
    }

    float phase = fgInfo.Jitter.z;
    // THE ARM CONTINUES PAST THE EDGE OF THE SCREEN -- 2026-09-27. A point of
    // the hand drawn here comes from uvHand in the real frame, and when the hand
    // stands HIGHER in the synthetic frame than in the real one (the bob on the
    // way up), the bottom rows come from below the screen, where the real frame
    // has nothing. That used to count as "no hand" and the arm ended in a gap
    // above the screen edge: "the hand just hangs on the screen instead of
    // coming out from behind it". Clamping to the last row/column continues the
    // arm by its own edge, which is what an arm running off screen looks like
    // over the few pixels one frame of bob moves it.
    vec2 uvHand = clamp(uv - (1.0 - phase) * handMotion(uv), 0.5 / size, 1.0 - 0.5 / size);
    // LINEAR-bound: the mask's one-texel ramp is the hand's antialiased edge
    // carried along with it, so the moved hand keeps a soft silhouette.
    float cover = texture(HandCurrSampler, uvHand).r;
    vec3 handColour = texture(FullSampler, uvHand).rgb;

    // WHERE THE HAND STOOD IN THE REAL FRAME AND NO LONGER STANDS HERE, the
    // real frame is the wrong fallback: it is the hand. Without a shaderpack the
    // world snapshot never saw the hand and is the world here. With one, both
    // snapshots carry it, and the previous one is clean wherever the previous
    // hand was not -- which, for a hand moving away from here, is exactly here.
    // Where neither is clean the real frame stays; that sliver is as wide as the
    // hand moved in one real frame, times (1 - phase).
    vec3 fallback = full;
    float handHere = texture(HandCurrSampler, uv).r;
    if (handHere > 0.01) {
        bool pack = fgInfo.Jitter.w > 0.0;
        vec3 behind = pack ? texture(WorldPrevSampler, uv).rgb : texture(WorldCurrSampler, uv).rgb;
        float clean = pack ? 1.0 - texture(HandPrevSampler, uv).r : 1.0;
        fallback = mix(full, behind, handHere * clean);
    }

    vec3 world = cover >= 0.999 ? handColour : synthWorld(uv, size, fallback, 0.0);
    vec3 composed = mix(world, handColour, cover);
    fragColor = vec4(mix(composed, full, hud), 1.0);
}
