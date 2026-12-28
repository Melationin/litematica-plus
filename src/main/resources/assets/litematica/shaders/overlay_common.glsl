// Local address = x + z*16 + y*256. Six 16x16 planes follow the tile.
uniform usampler2D cells;
uniform bool reduceSides;

uint stateAt(int p) {
    return texelFetch(cells, ivec2(p & 63, p >> 6), 0).r;
}

ivec3 localPos(int p) {
    return ivec3(p & 15, p >> 8, (p >> 4) & 15);
}

uint surface(int p, uint kind) {
    if (kind == 0u) return 0u;
    if (!reduceSides) return 63u;
    ivec3 q = localPos(p);
    int xz = q.x + 16*q.z, xy = q.x + 16*q.y, zy = q.z + 16*q.y;
    uint m = 0u;
    if (kind > stateAt(q.y == 0  ? 4096+xz : p-256)) m |= 1u;
    if (kind > stateAt(q.y == 15 ? 4352+xz : p+256)) m |= 2u;
    if (kind > stateAt(q.z == 0  ? 4608+xy : p-16))  m |= 4u;
    if (kind > stateAt(q.z == 15 ? 4864+xy : p+16))  m |= 8u;
    if (kind > stateAt(q.x == 0  ? 5120+zy : p-1))   m |= 16u;
    if (kind > stateAt(q.x == 15 ? 5376+zy : p+1))   m |= 32u;
    return m;
}
