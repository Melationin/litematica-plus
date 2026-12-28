#version 330

layout(std140) uniform Overlay {
    mat4 ViewProjection;
    vec4 Colors[6];
    vec4 OriginWidth;
    vec4 Settings;
};

flat in vec4 tint;
in vec2 uv;
out vec4 fragColor;

#moj_import <litematica:overlay_color.glsl>

void main() {
    shadeFace(OriginWidth.w, Settings.x > 0.5);
}
