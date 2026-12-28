void shadeFace(float lineWidth, bool fill) {
    if (tint.a < 0.0) discard;
    vec2 pixel = min(uv, 1.0-uv) / max(fwidth(uv), vec2(1e-6));
    float edge = lineWidth > 0.0 ? clamp(0.5 * lineWidth + 0.5 - min(pixel.x,pixel.y), 0.0, 1.0) : 0.0;
    float a = mix(fill ? tint.a : 0.0, 1.0, edge);
    if (a <= 0.0) discard;
    fragColor = vec4(tint.rgb, a);
}
