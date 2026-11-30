#version 330

// The whole pass is in entityvel.vsh -- the motion vector is constant across an
// entity's quad, so it is packed once per vertex and passed flat. This stage
// only writes it, which is why the quads cost essentially nothing however many
// pixels they cover.
//
// `flat` MUST match the vertex shader's qualifier. Interpolating the packed
// bytes would blend the high and low halves of the two axes independently, and
// the result would not be an approximation of any motion vector -- it would be
// noise, in the same way a linear filter on this target would be.

// Location only under Vulkan GLSL (Minecraft 26.3) -- see entityvel.vsh.
#ifdef VULKAN
#extension GL_ARB_separate_shader_objects : require
layout(location = 0) flat in vec4 vPacked;
#else
flat in vec4 vPacked;
#endif

layout(location = 0) out vec4 fragColor;

void main() {
    fragColor = vPacked;
}
