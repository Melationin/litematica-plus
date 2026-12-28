#version 330

#moj_import <minecraft:fog.glsl>
#moj_import <minecraft:dynamictransforms.glsl>
#moj_import <minecraft:projection.glsl>
#moj_import <minecraft:sample_lightmap.glsl>

in ivec4 LocalLight;
in ivec2 AtlasUV;
in vec4 Color;

uniform sampler2D Sampler2;

out float sphericalVertexDistance;
out float cylindricalVertexDistance;
out vec4 vertexColor;
out vec2 texCoord0;

void main() {
    vec3 pos = vec3(LocalLight.xyz) / 1024.0 + ModelOffset;
    ivec2 UV2 = ivec2(LocalLight.w & 255, (LocalLight.w >> 8) & 255);
    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);

    sphericalVertexDistance = fog_spherical_distance(pos);
    cylindricalVertexDistance = fog_cylindrical_distance(pos);
    vertexColor = Color * sample_lightmap(Sampler2, UV2);
    texCoord0 = vec2(AtlasUV & ivec2(65535)) / 65535.0;
}
