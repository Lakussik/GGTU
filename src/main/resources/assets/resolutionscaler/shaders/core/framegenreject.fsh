#version 330

// HALF-RESOLUTION half of frame generation: decides HOW MUCH of each region can
// be interpolated honestly, and nothing else. The colour that actually reaches
// the screen is gathered at full resolution by framegen.fsh.
//
// ---------------------------------------------------------------------------
// WHY THIS SPLIT, AND WHY IT COSTS NO SHARPNESS
//
// The obvious way to make frame generation cheaper is to generate the whole
// synthetic frame at half resolution and upscale it. That is NOT what this
// does, and it would be the wrong trade here: the synthetic frame alternates
// with real frames several dozen times a second, so a softer synthetic frame
// does not read as "slightly softer" -- it reads as the image pulsing between
// sharp and blurry. Sharpness has to be full resolution.
//
// What genuinely can be computed at half resolution is the DECISION. This
// shader produces one number per half-res texel: how much this neighbourhood
// disagrees between the two source frames, i.e. how much of it must fall back
// to the real frame. That quantity is already measured over a +/-3 pixel blur
// (see DISAGREEMENT_BLUR_RADIUS), so it carries no detail finer than that by
// construction -- evaluating it on a half-density grid and interpolating loses
// essentially nothing, while the gathers and the blur behind it (10 of the 15
// texture fetches here) are paid for a quarter as many pixels.
//
// This is the same structure AMD's FSR3 and Lossless Scaling's "flow scale" use:
// a reduced-resolution flow/decision field driving a full-resolution
// interpolation pass.
//
// WHAT DELIBERATELY DID NOT MOVE HERE: the motion vector. Motion vector fields
// are DISCONTINUOUS at silhouettes -- that discontinuity is the entire reason
// the closest-depth dilation below exists -- and bilinearly interpolating a
// half-res motion field across a silhouette would smear the foreground's motion
// onto the background, which is precisely the artifact being guarded against.
// framegen.fsh therefore reconstructs its own motion vector per full-res pixel,
// at full precision. (There is also nowhere to put one: this Blaze3D version
// offers only RGBA8/RED8/DEPTH32, and 8 bits across the motion range quantizes
// to nearly 4 pixels of gather error.)
// ---------------------------------------------------------------------------
//
// Output: RED8, "fraction of this pixel that must come from the real frame".
//   0.0 = interpolate fully, 1.0 = show the real frame.
// Hard-fallback cases are written as 1.0 rather than 0.0 on purpose: the
// composite reads this with bilinear filtering, so neighbouring values bleed in,
// and the safe direction to bleed is toward NOT interpolating. Showing the real
// frame on a pixel that could have been interpolated is invisible; ghosting one
// that could not is not.

uniform sampler2D WorldPrevSampler;  // world-only, frame N-1 (full res)
uniform sampler2D WorldCurrSampler;  // world-only, frame N (full res)
// Low-res DEPTH32 attachment of the world target. MUST be sampled with
// texture(uv) (normalized) and bound NEAREST -- it is low-res while this pass
// draws at half res, so neither grid's pixel coords line up with it.
uniform sampler2D DepthSampler;
// The hand's silhouette in each source frame, full res, bound LINEAR. Read at
// the gather positions, exactly as in framegen.fsh -- see the long note there.
uniform sampler2D HandCurrSampler;
uniform sampler2D HandPrevSampler;
// The entity motion field (EntityVelocity.java), any resolution, bound NEAREST.
// Only read when Flags.z says it holds this frame's field -- see framegen.fsh.
uniform sampler2D EntityVelSampler;
// Frame N-1's depth, same grid and binding as DepthSampler (a copy kept from the
// previous frame, FrameGenerator#prevDepthView). Only read when PrevInfo.z says
// it is that frame's -- see solveVisibility.
uniform sampler2D PrevDepthSampler;

layout(std140) uniform FrameGenInfo {
    vec4 Params;           // xy = FULL-res size, zw = this pass's half-res size
    mat4 InvViewProjCurr;  // inverse(projCurr * viewRotCurr), unjittered
    mat4 ViewProjPrev;     // projPrev * viewRotPrev, unjittered
    vec4 DeltaCam;         // xyz = camPosCurr - camPosPrev; w = hasPrev ? 1 : 0
    vec4 Jitter;           // xy = jitter added to the current projection,
                           // z = phase of the synthetic frame this run is for,
                           // w = hand depth cutoff (see framegen.fsh for both)
    // x = 1 when this Minecraft's depth buffer is REVERSED (1 near, 0 far),
    // y = 1 when its CLIP SPACE runs z from 0 to 1 rather than -1 to 1.
    // Two independent facts, and 26.2 changed both at once -- see flipDepth()
    // and depthToNdcZ(). APPENDED at the end of the block, the only place a
    // std140 block can gain a field without moving every offset before it.
    // FrameGenerator#INFO_BYTES grew with it.
    // z = 1 when EntityVelSampler holds this frame's entity field,
    // w = its encoding range (EntityVelocity.MV_RANGE).
    vec4 Flags;
    // The smooth hand's pose delta and parameters -- read by framegen.fsh only,
    // declared here so the two blocks sharing one buffer stay the same block.
    mat4 HandDelta;
    vec4 HandParams;
    // The camera of the synthetic instant -- see framegen.fsh. Read here too:
    // this pass must solve for the same gathers the composite makes.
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
 * THE OTHER HALF OF THE DEPTH CONVENTION. Character for character framegen.fsh's
 * copy, and it has to stay that way: this pass decides which pixels that one is
 * allowed to warp, so the two must build the identical vector. The reasoning is
 * there; see also VersionCompat#isZeroToOneDepth.
 */
float depthToNdcZ(float rawDepth) {
    return fgInfo.Flags.y > 0.5 ? rawDepth : rawDepth * 2.0 - 1.0;
}

// All of these are kept IDENTICAL to framegen.fsh's, and every pixel-sized
// radius below is expressed against the FULL-res size, not this pass's own --
// so the test measures exactly the same neighbourhood it always did, merely on
// half as many sample points.
const float MAX_MOTION = 1.0;
const float MOTION_FADE_START = 0.75;
const float EDGE_FEATHER_PX = 2.0;
const float MV_DILATE_RADIUS = 2.0;
const float MV_DILATE_CURVATURE = 0.25;
const int MV_SOLVE_STEPS = 2;
// The straight-line path kept for the frameGenCameraSolve A/B, with the limit
// and the step count it had.
const int MV_REFINE_STEPS = 2;
const float MAX_MOTION_LINEAR = 0.25;
const float DISAGREEMENT_LIMIT = 0.09;
const float DISAGREEMENT_RELATIVE = 0.18;
const float DISAGREEMENT_SOFT_RANGE = 3.0;
const float DISAGREEMENT_BLUR_RADIUS = 3.0;
const float DISAGREEMENT_LUMA_FLOOR = 0.04;
const float ENTITY_WIN_MARGIN = 0.8;

// Must stay bit-for-bit in step with framegen.fsh's copy: this pass decides
// which pixels the generator is allowed to warp, so a vector that disagrees
// with the one the generator uses rejects the wrong pixels. Both the far-plane
// handling and the jitter-space correction below are explained there.
vec2 motionAt(vec2 p, float depth) {
    if (fgInfo.DeltaCam.w < 0.5) {
        return vec2(0.0);
    }

    depth = min(depth, 0.999999);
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

// Bit-for-bit framegen.fsh's three: the camera of the synthetic instant and the
// Newton solve for the surface it sees. The reasoning and the measurement are
// there. This pass has to place its two gathers where the composite places
// its own, or it measures the disagreement of a pair the composite never uses.
vec3 unprojectCurr(vec2 p, float depth) {
    vec2 ndcXY = p * 2.0 - 1.0 + fgInfo.Jitter.xy;
    float ndcZ = depthToNdcZ(flipDepth(min(depth, 0.999999)));
    vec4 posH = fgInfo.InvViewProjCurr * vec4(ndcXY, ndcZ, 1.0);
    return posH.xyz / posH.w;
}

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

// Bit-for-bit the composite's edgeWeight -- the two have to agree, or this pass
// declares a pixel one-sided while the composite is still averaging both.
float edgeWeight(vec2 p, vec2 feather) {
    vec2 d = min(p, vec2(1.0) - p);
    vec2 w = clamp(d / feather + 1.0, 0.0, 1.0);
    return w.x * w.y;
}

// Bit-for-bit framegen.fsh's copy; the reasoning is there.
vec3 blurAt(sampler2D s, vec2 p, vec2 bl) {
    return (texture(s, p + vec2( bl.x,  bl.y)).rgb
          + texture(s, p + vec2(-bl.x,  bl.y)).rgb
          + texture(s, p + vec2( bl.x, -bl.y)).rgb
          + texture(s, p + vec2(-bl.x, -bl.y)).rgb) * 0.25;
}

// Bit-for-bit framegen.fsh's copy; the reasoning is there.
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

// Bit-for-bit framegen.fsh's copy; the reasoning is there. THIS pass has to make
// the same choice or it measures the disagreement of a gather the composite does
// not make -- which is exactly how moving mobs were being thrown back to the real
// frame before the entity field reached frame generation at all.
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

void main() {
    vec2 fullSize = fgInfo.Params.xy;
    // Normalized UV from THIS pass's own grid, so it addresses the same
    // normalized position the full-res composite will read this result back at.
    vec2 uv = gl_FragCoord.xy / fgInfo.Params.zw;

    // --- Closest-depth motion vector dilation, only at real discontinuities ---
    // Same test and same radii as framegen.fsh; see its comments for why the
    // curvature check is needed (dilating on a smoothly receding surface sends
    // the gather several pixels off and makes this very test reject it).
    vec2 md = MV_DILATE_RADIUS / fullSize;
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

    // Hand samples are excluded from the arbitration exactly as in the composite
    // -- see the long note there. These two have to agree bit for bit or this
    // pass judges a gather the composite never makes.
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
    // Same phase warp as the composite, and this pass is run ONCE PER SYNTHETIC
    // FRAME rather than once per cycle for exactly that reason: at 3x the two
    // phases gather a third of the motion apart, and where the motion is large
    // that is far more than the +/-3 px blur below can absorb. Sharing one
    // rejection field between the phases would reject the wrong pixels in
    // whichever of the two it was not measured for.
    float phase = fgInfo.Jitter.z;

    // The composite SOLVES for its vector rather than sampling it -- see the long
    // note in framegen.fsh -- and this pass has to solve for the same one. It is
    // not a refinement of a decision here, it IS the decision: the whole reason
    // the disagreement test was throwing away a third of the screen at 22 fps is
    // that the two gathers it compares were placed on opposite sides of the true
    // surface. Measure the old vector's gathers and this pass would keep
    // rejecting pixels the composite now reconstructs correctly. Bit for bit the
    // same solve, hand exclusion included (solveCamera since 2026-09-27).
    vec2 uvPrev;
    vec2 uvCurr;
    vec2 sides;
    solveVisibility(uv, mv, handCutoff, 1.0 / fullSize, uvPrev, uvCurr, sides);

    vec2 bl = DISAGREEMENT_BLUR_RADIUS / fullSize;
    if (sides.x * sides.y > 0.5) {
        chooseEntityGathers(uv, phase, bl, uvPrev, uvCurr);
    }

    // Beyond this the midpoint gather degenerates. The composite runs the same
    // ramp on its own full-precision vector; this copy only makes the bilinear
    // neighbourhood lean the same way.
    float maxMotion = fgInfo.DeltaCam.w > 1.5 ? MAX_MOTION : MAX_MOTION_LINEAR;
    float motionFade = smoothstep(maxMotion * MOTION_FADE_START, maxMotion, length(uvCurr - uvPrev));
    if (motionFade >= 1.0) {
        fragColor = vec4(1.0, 0.0, 0.0, 1.0);
        return;
    }

    // The same two-pixel border crossfade the composite uses, for the same
    // reason -- see framegen.fsh. `both` is how much of a two-sided comparison
    // this pixel actually has: at 0 there is only one gather, and a disagreement
    // measured against a clamped edge texel would reject the whole screen border
    // during a pan.
    // The composite kills the weight of any gather that lands on the hand -- see
    // the long note in framegen.fsh -- and this pass has to know, or it would
    // measure a disagreement between a world sample and a HAND sample, find it
    // enormous, and pin to the real frame the very pixels the composite is about
    // to reconstruct correctly from its other side. Bit for bit the same test.
    float handPrev = 0.0;
    float handCurr = 0.0;
    if (handCutoff > 0.0) {
        handPrev = texture(HandPrevSampler, uvPrev).r;
        handCurr = texture(HandCurrSampler, uvCurr).r;
    }

    vec2 feather = EDGE_FEATHER_PX / fullSize;
    // `sides` zeroes the gather the other frame cannot see (solveVisibility):
    // `both` is then 0 and the pixel is not judged by disagreement at all.
    float wPrev = edgeWeight(uvPrev, feather) * (1.0 - handPrev) * sides.x;
    float wCurr = edgeWeight(uvCurr, feather) * (1.0 - handCurr) * sides.y;
    float both = min(wPrev, wCurr);
    float either = max(wPrev, wCurr);

    if (either <= 0.0) {
        fragColor = vec4(1.0, 0.0, 0.0, 1.0);
        return;
    }

    // --- Disagreement, measured on a blurred pair (see framegen.fsh) ---
    // Four bilinear taps per side: both snapshots are bound LINEAR, so a tap
    // placed between texels already returns a 2x2 average, and four of them at
    // the corners of the radius cover ~4x4 texels for half the fetches.
    vec3 aBlur = blurAt(WorldPrevSampler, uvPrev, bl);
    vec3 bBlur = blurAt(WorldCurrSampler, uvCurr, bl);

    vec3 disagreement = abs(aBlur - bBlur);
    float maxDisagreement = max(max(disagreement.r, disagreement.g), disagreement.b);

    float luma = dot((aBlur + bBlur) * 0.5, vec3(0.2126, 0.7152, 0.0722));
    float limit = min(DISAGREEMENT_LIMIT, DISAGREEMENT_RELATIVE * (luma + DISAGREEMENT_LUMA_FLOOR));
    float disagree = smoothstep(limit, limit * DISAGREEMENT_SOFT_RANGE, maxDisagreement);

    // Weighted by how two-sided this pixel is, then faded to a full fallback as
    // the last valid gather runs out. Both ends are the hard cases the two early
    // returns above used to write as 0 and 1; expressing them as the ends of one
    // continuous expression is what removes the step between them.
    fragColor = vec4(mix(1.0, disagree * both, either), 0.0, 0.0, 1.0);
}
