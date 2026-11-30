#version 330
#extension GL_ARB_separate_shader_objects : require

// Tactical: vanilla 26.3 text.vsh plus kill feed rows. In the GUI, text (and inline heads / sprites, which take the
// text colour) whose colour has red & 15 == 3 and green & 15 == 13 is a kill feed row: blue & 7 is the row number.
// The feed is drawn on the third boss bar line; each row is moved up to the first line, ROW_STEP px apart.

#if !defined(IS_GUI) && !defined(IS_SEE_THROUGH)
#include <minecraft:fog.glsl>
#include <minecraft:sample_lightmap.glsl>
#endif

#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>

layout(location = 0) in vec3 Position;
layout(location = 1) in vec4 Color;
layout(location = 2) in vec2 UV0;
#if !defined(IS_GUI) && !defined(IS_SEE_THROUGH)
layout(location = 3) in ivec2 UV2;
#endif

#if !defined(IS_GUI) && !defined(IS_SEE_THROUGH)
uniform sampler2D Sampler2;
layout(location = 0) out float sphericalVertexDistance;
layout(location = 1) out float cylindricalVertexDistance;
#endif

layout(location = 2) out vec4 vertexColor;
layout(location = 3) out vec2 texCoord0;

const float FEED_LIFT = 38.0; // two boss bar lines (19 px each)
const float ROW_STEP = 12.0;  // 10 px box + 2 px gap

void main() {
    vec3 pos = Position;
#ifdef IS_GUI
    ivec3 c = ivec3(round(Color.rgb * 255.0));
    if ((c.r & 15) == 3 && (c.g & 15) == 13) {
        pos.y += float(c.b & 7) * ROW_STEP - FEED_LIFT;
    }
#endif
    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);

#if !defined(IS_GUI) && !defined(IS_SEE_THROUGH)
    sphericalVertexDistance = fog_spherical_distance(Position);
    cylindricalVertexDistance = fog_cylindrical_distance(Position);
    vertexColor = Color * sample_lightmap(Sampler2, UV2);
#else
    vertexColor = Color;
#endif
    texCoord0 = UV0;
}
