#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>
#include <minecraft:sample_lightmap.glsl>

// Tactical: vanilla particle shader + "steady" dust colours. Vanilla dust darkens every particle by a random 0-40% and
// shifts each channel by up to 20%; a colour that is one of the plugin's effect colours is pulled back to that colour
// (with a little of the variation kept). The fragment shader only uses it for the dust textures (marked blue = 254).

layout(location = 0) in vec3 Position;
layout(location = 1) in vec2 UV0;
layout(location = 2) in vec4 Color;
layout(location = 3) in ivec2 UV2;

uniform sampler2D Sampler2;

layout(location = 0) out float sphericalVertexDistance;
layout(location = 1) out float cylindricalVertexDistance;
layout(location = 2) out vec2 texCoord0;
layout(location = 3) out vec4 vertexColor;
layout(location = 4) out vec4 steadyColor;

const int PALETTE_SIZE = %PALETTE_SIZE%;
const vec3 PALETTE[PALETTE_SIZE] = vec3[](%PALETTE%);

vec3 steady(vec3 c) {
    float best = 1.0e9;
    vec3 pick = c;
    for (int i = 0; i < PALETTE_SIZE; i++) {
        vec3 p = PALETTE[i];
        float k = dot(c, p) / max(dot(p, p), 1.0e-6);
        if (k < 0.4 || k > 1.06) continue;
        float err = length(c - k * p) / max(length(c), 1.0e-3);
        if (err < best) {
            best = err;
            pick = p;
        }
    }
    return best < 0.14 ? mix(pick * 0.8, c, 0.3) : c;
}

void main() {
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);

    sphericalVertexDistance = fog_spherical_distance(Position);
    cylindricalVertexDistance = fog_cylindrical_distance(Position);
    texCoord0 = UV0;
    vec4 light = sample_lightmap(Sampler2, UV2);
    vertexColor = Color * light;
    steadyColor = vec4(steady(Color.rgb), Color.a) * light;
}
