package fi.dy.masa.litematica.render.schematic;

import java.util.BitSet;
import java.util.EnumMap;
import java.util.Map;

import net.minecraft.client.renderer.chunk.ChunkSectionLayer;

import fi.dy.masa.litematica.world.Projection;

/** Sparse occupancy index shared by all placements of a geometry. */
final class MeshPlan
{
    record Layer(byte[] vertices, short[] owners, org.joml.Matrix4f palette) {}
    private final int width, height, count;
    private volatile boolean closed;
    private int total;
    private BitSet occupied;
    boolean indexing;
    final MeshStorage storage = new MeshStorage();

    MeshPlan(Projection.Geometry geometry)
    {
        var size = geometry.size();
        width = (size.getX() + 15) >> 4;
        height = (size.getY() + 15) >> 4;
        count = Math.multiplyExact(Math.multiplyExact(width, height), (size.getZ() + 15) >> 4);
    }

    // Every run maps to exactly one local tile, including reversed, non-aligned
    // source axes. Empty air still participates in the separate extra-block pass.
    BitSet index(Projection.Geometry geometry)
    {
        var blocks = geometry.blocks();
        var size = blocks.getSize();
        var dx = geometry.dx();
        var dz = geometry.dz();
        boolean reverse = dx.getX() + dx.getZ() < 0;
        boolean swap = dx.getZ() != 0;
        boolean reverseZ = dz.getX() + dz.getZ() < 0;
        var occupied = new BitSet(count);
        for (int y = 0; y < size.getY() && !closed; ++y)
            for (int z = 0; z < size.getZ(); ++z)
            {
                int v = (reverseZ ? size.getZ() - 1 - z : z) >> 4;
                for (int u = 0; u < size.getX(); u += 16)
                {
                    int length = Math.min(16, size.getX() - u);
                    int x = reverse ? size.getX() - u - length : u;
                    int id = swap ? id(v, y >> 4, u >> 4) : id(u >> 4, y >> 4, v);
                    if (!occupied.get(id) && blocks.hasNonAir(x, y, z, length)) occupied.set(id);
                }
            }
        geometry.overrides().forEach((p, state) ->
        {
            if (!state.isAir()) occupied.set(id(p.getX() >> 4, p.getY() >> 4, p.getZ() >> 4));
        });
        return occupied;
    }

    // Consecutive bits describe one XZ column. No offset objects for distant sections.
    private int id(int x, int y, int z) { return y + height * (x + width * z); }
    boolean occupied(int x, int y, int z) { return occupied.get(id(x, y, z)); }
    int nextY(int x, int y, int z)
    {
        int base = id(x, 0, z);
        int i = occupied.nextSetBit(base + y);
        return i < 0 || i - base >= height ? -1 : i - base;
    }
    void indexed(BitSet index) { occupied = index; total = index.cardinality(); indexing = false; }
    boolean indexed() { return occupied != null; }
    int total() { return total; }

    static Map<ChunkSectionLayer, Layer> pack(LocalMesh mesh)
    {
        var packed = new EnumMap<ChunkSectionLayer, Layer>(ChunkSectionLayer.class);
        mesh.layers.forEach((type, layer) ->
        {
            if (layer.mesh == null) return;
            var encoded = PackedTerrain.encode(layer.mesh.vertexBuffer(), layer.mesh.drawState().format());
            packed.put(type, new Layer(encoded.bytes(), layer.owners.toShortArray(), encoded.palette()));
        });
        return packed;
    }

    void cancel() { closed = true; storage.close(); }
}
