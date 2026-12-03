#version 150

in vec3 Position;

uniform mat4 ModelViewMat;
uniform mat4 ProjMat;
uniform mat4 PoseMat;
uniform vec2 ScreenSize;
uniform vec4 Bounds;

out vec2 local;

void main() {
    mat4 transform = ProjMat * ModelViewMat * PoseMat;
    vec2 axisX = transform[0].xy * (0.5 * ScreenSize);
    vec2 axisY = transform[1].xy * (0.5 * ScreenSize);
    float area = max(abs(axisX.x * axisY.y - axisX.y * axisY.x), 0.000001);
    // Convert a six-framebuffer-pixel margin to local coordinates, including pose scale.
    vec2 padding = 6.0 * vec2(length(axisY), length(axisX)) / area;
    local = Position.xy * (Bounds.zw + padding);
    gl_Position = transform * vec4(Bounds.xy + local, Position.z, 1.0);
}
