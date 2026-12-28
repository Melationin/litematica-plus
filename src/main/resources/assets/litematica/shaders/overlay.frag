#version 330 core
flat in vec4 tint;
in vec2 uv;
uniform float lineWidth;
uniform bool fill;
out vec4 fragColor;

void shadeFace(float lineWidth, bool fill);

void main() {
    shadeFace(lineWidth, fill);
}
