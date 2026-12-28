const vec3 normals[6] = vec3[6](
    vec3(0,-1,0), vec3(0,1,0), vec3(0,0,-1), vec3(0,0,1), vec3(-1,0,0), vec3(1,0,0)
);
const vec2 corner[6] = vec2[6](
    vec2(0,0), vec2(1,0), vec2(1,1), vec2(1,1), vec2(0,1), vec2(0,0)
);

void projectFace(int side, int p, vec3 origin, mat4 viewProjection) {
    ivec3 xyz = ivec3(p & 15, p >> 8, (p >> 4) & 15);
    uv = corner[gl_VertexID % 6];
    vec3 n = normals[side];
    vec3 u = side < 4 ? vec3(1,0,0) : vec3(0,0,1);
    vec3 v = cross(n, u);
    vec3 pos = origin + vec3(xyz) + 0.5 + n*0.5 + u*(uv.x-0.5) + v*(uv.y-0.5);
    gl_Position = viewProjection * vec4(pos, 1);
}
