#version 330

layout(std140) uniform Overlay {
    mat4 ViewProjection;
    vec4 Colors[6];
    vec4 OriginWidth;
    vec4 Settings;
};

in uint Cell;
flat out vec4 tint;
out vec2 uv;

#moj_import <litematica:overlay_shape.glsl>

void main() {
    int side = gl_VertexID / 6;
    if ((Cell & (4096u << side)) == 0u) {
        gl_Position = vec4(2,2,2,1);
        return;
    }
    tint = Colors[Cell >> 18];
    projectFace(side, int(Cell & 4095u), OriginWidth.xyz, ViewProjection);
}
