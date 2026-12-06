#version 450
#extension GL_GOOGLE_include_directive : require
// One circle of the touch controls over what is already in the target. Each step mixes the colour under it towards
// white or black, so the whole circle is an affine map of that colour: under * color.a + color.rgb, which the
// pipeline's blend applies (source ONE, destination SRC_ALPHA; the target's alpha is kept).
#include "overlay.glsl"
layout(location = 0) in vec2 up;
layout(location = 1) flat in int index;
layout(location = 0) out vec4 color;

// Glyph `g` at q (cells: x 0..5 left to right, y 0..7 top to bottom): 1 inside a lit cell.
float glyph(uint g, vec2 q) {
    if (g == 0u || g >= 35u || q.x < 0.0 || q.y < 0.0 || q.x >= 5.0 || q.y >= 7.0) return 0.0;
    uint f = g * 7u + uint(q.y);
    uint row = ov.font[f >> 2u][f & 3u];
    return float((row >> (4u - uint(q.x))) & 1u);
}

float label(uint g1, uint g2, vec2 q) {
    return max(glyph(g1, q), glyph(g2, q - vec2(6.0, 0.0)));
}

float mul = 1.0, add = 0.0;
void mix_to(float v, float t) { mul *= 1.0 - t, add = add * (1.0 - t) + v * t; }

// The jump button's picture (label 31): a full circle, drawn in icon units where 256 is the circle's radius, y down.
float px = 1.0;  // one target pixel in icon units
float cov(float sd) { return clamp(0.5 - sd / px, 0.0, 1.0); }
float line_cov(float sd, float half_width) { return cov(sd - max(half_width, px * 0.5)); }

// Two arms at 45 degrees with their top edge starting at y0, 28 thick vertically, 92 wide each way.
float chevron(vec2 c, float y0) {
    float t = abs(c.x);
    float yl = y0 + t;
    return cov(max(max((yl - c.y) * 0.7071, (c.y - yl - 28.0) * 0.7071), t - 92.0));
}

// Rgb (not premultiplied) in icon.rgb and the circle's coverage in icon.a.
vec4 jump_icon(vec2 c) {
    const vec3 beige = vec3(0.859, 0.839, 0.745);
    const vec3 dark = vec3(0.302, 0.286, 0.251);
    const vec3 mid = vec3(0.588, 0.565, 0.510);
    float r = length(c);
    vec3 col = beige;
    col = mix(col, dark, cov(abs(r - 245.0) - 11.0));                          // outer ring
    col = mix(col, dark, line_cov(abs(r - 214.0), 1.2));                       // thin ring
    float dash = step(0.5, fract(atan(c.y, c.x) * (90.0 / 6.2831853)));
    col = mix(col, dark, line_cov(abs(r - 190.0), 0.8) * dash);                // dashed ring
    col = mix(col, dark, cov(max(abs(c.x), abs(c.y + 127.0)) - 7.0));          // the small square
    col = mix(col, dark, chevron(c, -83.0));                                   // upper chevron
    col = mix(col, mid, chevron(c, -6.0));                                     // lower chevron
    col = mix(col, dark, cov(max(abs(c.x) - 56.0, abs(c.y - 152.0) - 3.0)));   // the bar
    return vec4(col, cov(r - 256.0));
}

// Alpha 0 with a label: the label alone, fully opaque (the FPS counter).
// Stats text (id >= 4096): three glyphs of 6 bits each, on a dark strip. A cell is 0.1 of the shape's radius; the group
// spans cells x 0..18 and y -1..8 (the glyphs sit on rows 0..6), so neighbouring groups and lines tile. The alpha
// field picks the tint: 0 white, .25 green, .5 yellow, .75 red.
void stats_text(uint t, float a, vec2 v, float r) {
    vec2 q = v / (r * 0.1) + vec2(9.0, 3.5);
    if (q.x < 0.0 || q.x >= 18.0 || q.y < -1.0 || q.y >= 8.0) discard;
    uint g1 = t & 63u, g2 = (t >> 6u) & 63u, g3 = (t >> 12u) & 63u;
    float tint = floor(a * 4.0 + 0.01);
    vec3 rgb = tint < 0.5 ? vec3(1.0) : tint < 1.5 ? vec3(0.45, 1.0, 0.5) : tint < 2.5 ? vec3(1.0, 0.85, 0.3) : vec3(1.0, 0.4, 0.35);
    vec2 qs = q - vec2(0.6);
    float lit = max(max(glyph(g1, q), glyph(g2, q - vec2(6.0, 0.0))), glyph(g3, q - vec2(12.0, 0.0)));
    float shade = max(max(glyph(g1, qs), glyph(g2, qs - vec2(6.0, 0.0))), glyph(g3, qs - vec2(12.0, 0.0)));
    float see = 0.5 * (1.0 - 0.8 * shade);  // what shows through the strip
    color = vec4(rgb * lit, see * (1.0 - lit));
}

void main() {
    vec4 s = ov.shape[index];
    float id = floor(s.w * 0.25);
    float a = s.w - id * 4.0;
    vec2 v = vec2((up.x - s.x) * p.off.w, up.y - s.y);
    if (id >= 4096.0) {
        stats_text(uint(id) - 4096u, a, v, s.z);
        return;
    }
    float d = length(v);
    vec2 c = v * (256.0 / s.z);
    px = max(fwidth(c.x), 0.0001);  // before any branch: derivatives need every pixel of the quad
    if ((uint(id) & 31u) == 31u) {
        vec4 icon = jump_icon(c);
        if (icon.a <= 0.0) discard;
        float pressed = smoothstep(0.21, 0.30, a);
        float op = clamp(0.35 + a * 3.5, 0.0, 1.0) * icon.a;
        vec3 rgb = icon.rgb * (1.0 - 0.2 * pressed);
        color = vec4(rgb * op, 1.0 - op);
        return;
    }
    if (d < s.z) {
        mix_to(1.0, a);
        uint g1 = uint(id) & 31u, g2 = uint(id) >> 5u;
        if (g1 != 0u) {
            vec2 q = v / (s.z * 0.1) + vec2(g2 != 0u ? 5.5 : 2.5, 3.5);
            float k = a > 0.0 ? min(1.0, a * 3.5) : 1.0;
            mix_to(0.0, 0.6 * k * label(g1, g2, q - vec2(0.35)));
            mix_to(1.0, k * label(g1, g2, q));
        }
    } else if (d < s.z + 0.005) {
        mix_to(1.0, min(1.0, a * 3.0));
    } else {
        discard;
    }
    color = vec4(vec3(add), mul);
}
