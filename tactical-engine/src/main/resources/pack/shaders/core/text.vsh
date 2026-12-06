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

// Minimap: glyphs whose colour has red & 15 == 5 and green == 0xBB are drawn on the fourth boss bar line (top at
// y 60, starting at the screen's centre: the line's text has no width) and moved to MINIMAP_X, MINIMAP_Y from the
// top-left corner, blue px further down. red >> 4 picks their real colour. GUI pixels: follows the GUI scale.
const float MINIMAP_X = %MINIMAP_X%;
const float MINIMAP_Y = %MINIMAP_Y%;
const float MINIMAP_LINE_Y = 60.0;
// colour index 14: a player head (8 px), shrunk by MINIMAP_HEAD_SHRINK px towards its top-left corner (glyph quads
// are drawn top-left, bottom-left, bottom-right, top-right) and not tinted
const float MINIMAP_HEAD_SHRINK = %MINIMAP_HEAD_SHRINK%;

void main() {
    vec3 pos = Position;
    vec4 color = Color;
#ifdef IS_GUI
    ivec3 c = ivec3(round(Color.rgb * 255.0));
    if ((c.r & 15) == 3 && (c.g & 15) == 13) {
        pos.y += float(c.b & 7) * ROW_STEP - FEED_LIFT;
    } else if ((c.r & 15) == 5 && c.g == 187) {
        float guiWidth = 2.0 / ProjMat[0][0];
        pos.x += MINIMAP_X - floor(guiWidth * 0.5);
        pos.y += MINIMAP_Y - MINIMAP_LINE_Y + float(c.b);
        int idx = c.r >> 4;
        if (idx == 14) {
            int corner = gl_VertexIndex % 4;
            if (corner == 1 || corner == 2) pos.y -= MINIMAP_HEAD_SHRINK;
            if (corner == 2 || corner == 3) pos.x -= MINIMAP_HEAD_SHRINK;
        }
        vec3 rgb = vec3(1.0);
        if (idx == 0) rgb = vec3(1.0, 0.89, 0.36);       // you
        else if (idx == 1) rgb = vec3(1.0, 0.42, 0.42);  // team A
        else if (idx == 2) rgb = vec3(0.42, 0.62, 1.0);  // team B
        else if (idx == 3) rgb = vec3(1.0, 0.62, 0.10);  // the bomb
        color = vec4(rgb, Color.a);
    }
#endif
    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);

#if !defined(IS_GUI) && !defined(IS_SEE_THROUGH)
    sphericalVertexDistance = fog_spherical_distance(Position);
    cylindricalVertexDistance = fog_cylindrical_distance(Position);
    vertexColor = Color * sample_lightmap(Sampler2, UV2);
#else
    vertexColor = color;
#endif
    texCoord0 = UV0;
}
