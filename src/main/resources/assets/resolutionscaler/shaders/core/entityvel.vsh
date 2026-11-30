#version 330

// ONE SCREEN-SPACE QUAD PER MOVING ENTITY, BUILT WITHOUT A VERTEX BUFFER.
//
// Every other pass in this mod draws a fullscreen triangle from
// DefaultVertexFormat.EMPTY, i.e. with no vertex attributes at all, deriving
// the corners from gl_VertexID. The same trick scales to a list of quads: six
// vertices per entity, the entity index is gl_VertexID / 6, and the corner is
// the remainder. That keeps this pass inside the pipeline machinery the mod
// already has instead of standing up a dynamic VBO and a second vertex format.
//
// The motion vector is constant across the quad, so it is packed HERE, once per
// vertex, and passed flat. The fragment shader then does nothing but write it,
// and never has to see the uniform block at all.
//
// TWO DIALECTS OF THE SAME SHADER -- 2026-09-23, the 26.3 port. Minecraft 26.3
// compiles every shader as VULKAN GLSL through shaderc (and back to GL through
// SPIRV-Cross), where the vertex index is gl_VertexIndex and every user in/out
// needs an explicit location. Every other line hands this file straight to a
// GL 3.3 driver, where neither is true -- a location on a varying is not core
// before 4.10. glslang defines VULKAN whenever it compiles for Vulkan, so the
// one file serves both. tools/Spv263.java checks the 26.3 side, Glsl.java the
// other.
#ifdef VULKAN
// What lets a #version 330 shader carry locations on its varyings -- vanilla
// 26.3's own core/screenquad.vsh declares the same.
#extension GL_ARB_separate_shader_objects : require
#define VERTEX_ID gl_VertexIndex
#define VARYING_LOCATION(n) layout(location = n)
#else
#define VERTEX_ID gl_VertexID
#define VARYING_LOCATION(n)
#endif

layout(std140) uniform EntityInfo {
    // x = quad count, y = half-range of the encoded motion vector in UV,
    // zw unused.
    vec4 Params;
    // Two vec4 per entity: [2i] = NDC bounds (minX, minY, maxX, maxY),
    // [2i + 1] = (mv.x, mv.y, unused, unused) in UV.
    //
    // 192 entities. std140 gives an array of vec4 a 16-byte stride with no
    // padding surprises, so this is exactly 6144 bytes, inside the 16384 GL 3.3
    // guarantees for a uniform block.
    vec4 Data[384];
} entityInfo;

VARYING_LOCATION(0) flat out vec4 vPacked;

// Splits a 0..1 value across two bytes, the same way geom.fsh splits its depth
// and for the same reason: BOTH HALVES MUST LEAVE AS EXACT INTEGERS IN 0..255.
// If the low byte is allowed to reach 256 the unorm8 conversion wraps it to
// zero WITHOUT carrying, which is a full-scale error on a scattering of texels.
//
// The value is also floored at 1, which reserves the all-zero texel. The target
// is cleared to zero and has no spare channel for a mask, so "every channel is
// zero" has to mean "no entity here" -- and a real entity must therefore never
// produce it. Costing at most one part in 65535 of range to buy the mask is a
// good trade.
vec2 pack16(float v) {
    float q = max(floor(clamp(v, 0.0, 1.0) * 65535.0 + 0.5), 1.0);
    float hi = floor(q * (1.0 / 256.0));
    return vec2(hi, q - hi * 256.0) * (1.0 / 255.0);
}

void main() {
    int quad = VERTEX_ID / 6;
    int corner = VERTEX_ID - quad * 6;

    vec4 rect = entityInfo.Data[quad * 2];
    vec2 mv = entityInfo.Data[quad * 2 + 1].xy;

    // Two triangles over the four corners: 0,1,2 and 2,1,3, where bit 0 selects
    // max-x and bit 1 selects max-y.
    int lut[6] = int[6](0, 1, 2, 2, 1, 3);
    int idx = lut[corner];
    vec2 p = vec2(
        (idx & 1) == 0 ? rect.x : rect.z,
        (idx & 2) == 0 ? rect.y : rect.w
    );

    // Signed motion mapped onto 0..1 around a mid-point, so a stationary
    // splat -- which cannot occur, it is filtered on the CPU -- would sit at
    // exactly half scale rather than at the reserved zero.
    float range = max(entityInfo.Params.y, 1.0e-6);
    vec2 unit = mv * (0.5 / range) + 0.5;
    vPacked = vec4(pack16(unit.x), pack16(unit.y));

    gl_Position = vec4(p, 0.0, 1.0);
}
