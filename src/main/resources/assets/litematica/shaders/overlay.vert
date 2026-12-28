#ifdef COMPACT
layout(std430, binding=0) readonly buffer Work {
    uint count, instances, first, baseInstance;
    uint entries[];
};
#else
layout(location=0) in uint cellId;
#endif
uniform mat4 viewProjection;
uniform vec3 origin;
uniform vec4 colors[6];
flat out vec4 tint;
out vec2 uv;

void projectFace(int side, int p, vec3 origin, mat4 viewProjection);

void main() {
    int side = (gl_VertexID / 6) % 6;
#ifdef COMPACT
    uint item = entries[gl_VertexID / 36];
    int p = int(item & 4095u);
    bool drawn = (item & (4096u << side)) != 0u;
#else
    int p = int(cellId);
    bool drawn = (surface(p, stateAt(p)) & (1u << side)) != 0u;
#endif
    if (!drawn) {
        gl_Position = vec4(2,2,2,1);
        return;
    }
    tint = colors[stateAt(p)];
    projectFace(side, p, origin, viewProjection);
}
