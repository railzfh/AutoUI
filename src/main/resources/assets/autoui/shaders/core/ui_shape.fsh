#version 150

in vec2 local;

uniform vec4 Bounds;
uniform vec2 Shape;
uniform vec4 FillColor;
uniform vec4 EdgeColor;
uniform vec4 ColorModulator;

out vec4 fragColor;

const float FRAME = 1.0;
const float CRISP_FRAME = 2.0;
const float DOT = 3.0;
const float PULSE = 4.0;

float roundedBox(vec2 point, vec2 halfSize, float radius) {
    vec2 q = abs(point) - halfSize + radius;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
}

float coverage(float distanceToEdge, float feather) {
    return 1.0 - smoothstep(-0.5 * feather, 0.5 * feather, distanceToEdge);
}

vec4 tinted(vec4 color, float mask) {
    float alpha = color.a * mask;
    return vec4(color.rgb * alpha, alpha);
}

void main() {
    float kind = Shape.y;
    vec4 color;
    if (kind == PULSE) {
        float radial = length(local);
        float feather = max(fwidth(radial), 0.0001);
        vec4 core = tinted(FillColor, coverage(radial - 2.5, feather));
        vec4 glow = tinted(EdgeColor, 1.0 - smoothstep(0.5, Shape.x, radial));
        color = core + (1.0 - core.a) * glow;
    } else {
        float distanceToEdge = kind == DOT ? length(local) - Shape.x : roundedBox(local, Bounds.zw, Shape.x);
        float feather = max(fwidth(distanceToEdge), 0.0001);
        float outer = coverage(distanceToEdge, feather);
        if (kind == FRAME || kind == CRISP_FRAME) {
            // The gradient's L2 length gives one pixel normal to the edge, even on a diagonal.
            float pixel = max(length(vec2(dFdx(distanceToEdge), dFdy(distanceToEdge))), 0.0001);
            float inner = coverage(distanceToEdge + pixel, feather);
            vec4 surface = FillColor;
            float shadow = 0.0;
            if (kind == FRAME) {
                vec2 downSample = local + 1.25 * dFdy(local);
                float shadowDistance = roundedBox(downSample, Bounds.zw, Shape.x);
                shadow = 0.20 * FillColor.a * (1.0 - outer)
                        * (1.0 - smoothstep(0.0, 4.0, shadowDistance / pixel));
                float verticalPixel = max(length(vec2(dFdx(local.y), dFdy(local.y))), 0.0001);
                float gloss = 0.045 * (1.0 - smoothstep(0.0, 5.0, (local.y + Bounds.w) / verticalPixel));
                surface.rgb = mix(surface.rgb, vec3(1.0), gloss);
            }
            color = tinted(surface, inner) + tinted(EdgeColor, outer - inner);
            color.a += (1.0 - color.a) * shadow;
        } else {
            color = tinted(FillColor, outer);
        }
    }
    if (color.a <= 0.0) discard;
    fragColor = vec4(color.rgb / color.a, color.a) * ColorModulator;
}
