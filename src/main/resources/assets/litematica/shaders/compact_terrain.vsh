#version 330

#moj_import <minecraft:fog.glsl>
#moj_import <minecraft:dynamictransforms.glsl>
#moj_import <minecraft:projection.glsl>
#moj_import <minecraft:sample_lightmap.glsl>

in uvec2 Packed;

uniform sampler2D Sampler2;

out float sphericalVertexDistance;
out float cylindricalVertexDistance;
out vec4 vertexColor;
out vec2 texCoord0;

void main() {
    uvec3 xyz = (uvec3(Packed.x) >> uvec3(0, 9, 18)) & 511u;
    vec3 pos = vec3(xyz) / 16.0 - 8.0 + ModelOffset;
    int slot = int(Packed.x >> 27u);
    vec4 pair = TextureMat[slot / 2];
    uvec2 entry = uvec2((slot & 1) == 0 ? pair.xy : pair.zw);
    vec4 Color = vec4(entry.x & 255u, (entry.x >> 8u) & 255u, entry.x >> 16u, entry.y & 255u) / 255.0;
    ivec2 UV2 = ivec2((entry.y >> 8u) & 255u, entry.y >> 16u);
    uvec2 AtlasUV = uvec2(Packed.y & 65535u, Packed.y >> 16u);
    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);

    sphericalVertexDistance = fog_spherical_distance(pos);
    cylindricalVertexDistance = fog_cylindrical_distance(pos);
    vertexColor = Color * sample_lightmap(Sampler2, UV2);
    texCoord0 = vec2(AtlasUV) / 65535.0;
}
