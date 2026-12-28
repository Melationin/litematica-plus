package fi.dy.masa.litematica.render.schematic;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.IndexType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.AABB;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import net.minecraft.core.Direction;

import fi.dy.masa.litematica.Litematica;
import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.world.ClientSnapshot;
import fi.dy.masa.litematica.world.Projection;
import fi.dy.masa.litematica.world.ProjectionComparisonService;
import fi.dy.masa.litematica.world.WorldSchematic;
import fi.dy.masa.malilib.util.LayerMode;

/** Render thread owns all maps and GPU resources. Worker results are polled,
 * never waited on. In-flight work is bounded even during continuous nudging. */
final class ProjectionRenderer implements AutoCloseable
{
    private static final ExecutorService WORKERS = Executors.newFixedThreadPool(Math.clamp(Runtime.getRuntime().availableProcessors() / 3, 2, 4),
            Thread.ofPlatform().daemon().name("Litematica mesh ", 0).factory());
    private static final int LIMIT = 48;
    // A comparison usually finishes well within one frame. Keep the mesh
    // queue small and let the time budget throttle cheaper visibility work.
    private static final int CHECK_LIMIT = 192;
    private final BitSet occupiedRows = new BitSet();
    private final List<CompletableFuture<Runnable>> pending = new ArrayList<>();
    private final ProjectionComparisonService.Subscription checks = new ProjectionComparisonService.Subscription(WORKERS);
    private final Map<LocalMesh.Key, Mesh> meshes = new HashMap<>();
    private final Map<Projection.Geometry, MeshPlan> plans = new LinkedHashMap<>();
    private final LongOpenHashSet changedBlocks = new LongOpenHashSet();
    private final LongOpenHashSet changedChunks = new LongOpenHashSet();
    private final Map<Instance, Group> groups = new LinkedHashMap<>();
    private final List<Tile> candidates = new ArrayList<>();
    private int checkCursor, extraCursor;
    private int waiting;
    private final BufferPool vertexPool = new BufferPool(GpuBuffer.USAGE_VERTEX);
    private final BufferPool blockIndices = new BufferPool(GpuBuffer.USAGE_INDEX);
    final ProjectionRenderBackend backend = ProjectionRenderBackend.create();
    private long pointChecks;
    private long completed;
    final List<Tile> visible = new ArrayList<>();
    private Projection layout;
    private LocalMesh.Style style;
    private Visibility.Options options;
    private long builds, restores;
    private long comparisons;
    private volatile boolean dirty = true;

    private record Instance(SchematicPlacement placement, String name) {}

    private final class Group
    {
        final MeshPlan plan;
        final List<BlockPos> requests = new ArrayList<>();
        int cursor, centerX, centerZ, radius = -1;
        final Map<BlockPos, Tile> byOffset = new HashMap<>();
        final Map<BlockPos, Tile> extras = new HashMap<>();
        Projection.Region region;
        final BitSet dirtyColumns = new BitSet();
        boolean scanAll = true, translated, needsIndex;
        int nextColumn;

        void invalidateColumns(LongOpenHashSet chunks)
        {
            var size = region.geometry().size();
            int width = (size.getX() + 15) >> 4, depth = (size.getZ() + 15) >> 4;
            if (scanAll)
            {
                int first = Math.max(0, (centerX - radius - 16) >> 4);
                int end = Math.min(width, ((centerX + radius) >> 4) + 1);
                if (first < end)
                    for (int z = Math.max(0, (centerZ - radius - 16) >> 4); z < depth && z * 16 <= centerZ + radius; ++z)
                        dirtyColumns.set(z * width + first, z * width + end);
                scanAll = false;
                return;
            }
            if (chunks.isEmpty()) return;
            for (var it = chunks.iterator(); it.hasNext(); )
            {
                long pos = it.nextLong();
                int dx = ((int) pos << 4) - region.min().getX();
                int dz = ((int) (pos >> 32) << 4) - region.min().getZ();
                for (int z = Math.max(0, dz >> 4); z <= Math.min(depth - 1, (dz + 15) >> 4); ++z)
                    for (int x = Math.max(0, dx >> 4); x <= Math.min(width - 1, (dx + 15) >> 4); ++x)
                        dirtyColumns.set(z * width + x);
            }
        }

        Group(MeshPlan plan) { this.plan = plan; }

        // Quantize the eye in placement space. The 16-block margin covers the
        // maximum 11.32-block error, including a diagonal chunk crossing.
        boolean near(int x, int z, int limit)
        {
            double dx = Math.max(0, Math.abs((double) x + 8 - centerX) - 8);
            double dz = Math.max(0, Math.abs((double) z + 8 - centerZ) - 8);
            return radius > 0 && dx * dx + dz * dz <= (double) limit * limit;
        }

        // Include the prefetch margin, the snapped eye and the padded last tile.
        // An unindexed placement cannot own any live tiles that need eviction.
        boolean inIndexRange(Vec3 eye, int distance)
        {
            double reach = distance + 48.0;
            return region.visible() && eye.x >= region.min().getX() - reach && eye.x <= region.max().getX() + reach
                    && eye.z >= region.min().getZ() - reach && eye.z <= region.max().getZ() + reach;
        }

        void refresh(Vec3 eye, int distance)
        {
            int x = ((int) Math.floor(eye.x - region.min().getX()) & ~15) + 8;
            int z = ((int) Math.floor(eye.z - region.min().getZ()) & ~15) + 8;
            int next = region.visible() ? distance + 16 : 0;
            if (x == centerX && z == centerZ && radius == next) return;
            centerX = x;
            centerZ = z;
            radius = next;
            requests.clear();
            cursor = 0;
            for (var it = byOffset.entrySet().iterator(); it.hasNext(); )
            {
                var entry = it.next();
                var offset = entry.getKey();
                if (near(offset.getX(), offset.getZ(), radius + 32)) continue;
                var tile = entry.getValue();
                it.remove();
                extras.remove(offset);
                tile.close();
            }
            dirtyColumns.clear();
            scanAll = true;
            var size = region.geometry().size();
            if (radius == 0 || x < -radius || z < -radius ||
                    x > size.getX() + radius + 16 || z > size.getZ() + radius + 16) return;
            var pos = new BlockPos.MutableBlockPos();
            for (int cz = Math.max(0, (z - radius - 16) >> 4); cz * 16 < size.getZ() && cz * 16 <= z + radius; ++cz)
                for (int cx = Math.max(0, (x - radius - 16) >> 4); cx * 16 < size.getX() && cx * 16 <= x + radius; ++cx)
                {
                    if (!near(cx * 16, cz * 16, radius)) continue;
                    for (int cy = plan.nextY(cx, 0, cz); cy >= 0; cy = plan.nextY(cx, cy + 1, cz))
                        if (!byOffset.containsKey(pos.set(cx * 16, cy * 16, cz * 16))) requests.add(pos.immutable());
                }
        }

        void request(LocalMesh.Lighting lighting)
        {
            while (cursor < requests.size() && pending.size() < LIMIT)
            {
                var key = new LocalMesh.Key(region.geometry(), requests.get(cursor++), style);
                var mesh = meshes.get(key);
                if (mesh == null)
                {
                    mesh = new Mesh();
                    meshes.put(key, mesh);
                    build(key, mesh, lighting, plan.storage);
                }
                ++mesh.users;
                new Tile(key, mesh, this);
            }
        }

        Tile extra(BlockPos offset)
        {
            return extras.computeIfAbsent(offset, o ->
            {
                var empty = new Mesh();
                empty.ready = true;
                var tile = new Tile(new LocalMesh.Key(region.geometry(), o, style), empty, this);
                tile.shown = new BitSet();
                return tile;
            });
        }

        void close()
        {
            byOffset.values().forEach(Tile::close);
        }
    }

    private final class Mesh
    {
        final Map<ChunkSectionLayer, ChunkRenderGpuBuffers> full = new EnumMap<>(ChunkSectionLayer.class);
        final Map<ChunkSectionLayer, GpuBuffer> vertices = new EnumMap<>(ChunkSectionLayer.class);
        final Map<ChunkSectionLayer, short[]> owners = new EnumMap<>(ChunkSectionLayer.class);
        private Map<ChunkSectionLayer, org.joml.Matrix4f> palettes;
        boolean ready;
        int users;

        void upload(Map<ChunkSectionLayer, MeshPlan.Layer> source)
        {
            source.forEach((type, layer) ->
            {
                vertices.put(type, vertexPool.upload(layer.vertices()));
                owners.put(type, layer.owners());
                if (layer.palette() != null)
                {
                    if (palettes == null) palettes = new EnumMap<>(ChunkSectionLayer.class);
                    palettes.put(type, layer.palette());
                }
                int count = layer.owners().length * 6;
                full.put(type, buffers(vertices.get(type), new Visibility.Indices(null, count, false)));
            });
            ready = true;
        }

        void close()
        {
            vertices.values().forEach(vertexPool::release);
            vertices.clear();
            full.clear();
            owners.clear();
            ready = false;
        }
    }

    final class Tile
    {
        final LocalMesh.Key key;
        final Mesh mesh;
        final Map<ChunkSectionLayer, ChunkRenderGpuBuffers> blocks = new EnumMap<>(ChunkSectionLayer.class);
        final Group group;
        OverlayField field;
        BitSet shown, edits;
        Projection.Region region;
        BlockPos origin;
        AABB bounds;
        short[] entities = new short[0];
        long version, applied = -1;
        boolean checking, closed, borrowSections;
        int emptyStyle = -1;
        boolean filtered() { return applied >= 0; }
        org.joml.Matrix4f palette(ChunkSectionLayer layer)
        {
            return mesh.palettes == null ? null : mesh.palettes.get(layer);
        }

        ChunkRenderGpuBuffers buffer(ChunkSectionLayer layer)
        {
            return (filtered() ? blocks : mesh.full).get(layer);
        }

        Tile(LocalMesh.Key key, Mesh mesh, Group group)
        {
            this.key = key;
            this.mesh = mesh;
            this.group = group;
            group.byOffset.put(key.offset(), this);
            move(group.region);
        }

        void move(Projection.Region region)
        {
            borrowSections = this.region == null ? group.translated : !this.region.min().equals(region.min());
            this.region = region;
            origin = region.min().offset(key.offset());
            bounds = new AABB(origin.getX(), origin.getY(), origin.getZ(), origin.getX() + 16, origin.getY() + 16, origin.getZ() + 16);
            ++version;
        }

        OverlayField neighbour(Direction side)
        {
            var tile = group.byOffset.get(key.offset().relative(side, 16));
            return tile == null ? null : tile.field;
        }

        private void replaceField(byte[] types)
        {
            if (field == null && types == null) return;
            if (field == null) field = new OverlayField(backend);
            if (types != null && Arrays.equals(field.data, 0, 4096, types, 0, 4096)) return;
            field.replace(types);
            field.connect(this);
            if (field.count == 0) releaseField();
        }

        private void releaseField()
        {
            if (field != null) backend.release(field);
            field = null;
        }

        void clearBlocks()
        {
            for (var entry : blocks.values()) if (entry.indexBuffer != null) blockIndices.release(entry.indexBuffer);
            blocks.clear();
        }

        void apply(Visibility result)
        {
            if (result.updateBlocks)
            {
                clearBlocks();
                result.blocks.forEach((layer, indices) ->
                {
                    if (indices.count() > 0) blocks.put(layer, buffers(mesh.vertices.get(layer), indices));
                });
            }
            if (result.patches == null) replaceField(result.types);
            else
            {
                for (var patch : result.patches)
                {
                    if (field == null)
                    {
                        if (patch.type() == 0) continue;
                        field = new OverlayField(backend);
                        field.connect(this);
                    }
                    field.patch(this, patch.cell(), patch.type());
                }
                if (field != null && field.count == 0) releaseField();
            }
            shown = result.shown;
            entities = result.entities;
            applied = version;
        }

        void close()
        {
            closed = true;
            clearBlocks();
            // Clear the shared border of neighbours that remain resident.
            replaceField(null);
            if (mesh.users > 0 && --mesh.users == 0 && mesh.ready)
            {
                meshes.remove(key, mesh);
                mesh.close();
            }
        }
    }

    private ChunkRenderGpuBuffers buffers(GpuBuffer vertices, Visibility.Indices indices)
    {
        GpuBuffer index = indices.bytes() == null ? null : blockIndices.upload(indices.bytes());
        return new ChunkRenderGpuBuffers(() -> "projection", vertices, index, indices.count(),
                indices.wide() ? IndexType.INT : IndexType.SHORT);
    }

    void invalidate(BlockPos pos) { changedBlocks.add(pos.asLong()); }

    private void routeEdits()
    {
        long deadline = System.nanoTime() + 200_000;
        var it = changedBlocks.iterator();
        while (it.hasNext())
        {
            BlockPos p = BlockPos.of(it.nextLong());
            it.remove();
            for (var group : groups.values())
            {
                var r = group.region;
                if (!r.contains(p.getX(), p.getY(), p.getZ()) || !group.plan.indexed()) continue;
                int x = p.getX() - r.min().getX(), y = p.getY() - r.min().getY(), z = p.getZ() - r.min().getZ();
                BlockPos offset = new BlockPos(x & ~15, y & ~15, z & ~15);
                Tile tile = group.byOffset.get(offset);
                if (tile == null)
                {
                    // A pending mesh takes a fresh snapshot when it finishes.
                    if (!group.near(offset.getX(), offset.getZ(), group.radius) || group.plan.occupied(x >> 4, y >> 4, z >> 4) || !(options.sides() || options.outlines())) continue;
                    tile = group.extra(offset);
                    tile.applied = tile.version;
                }
                if (tile.edits == null) tile.edits = new BitSet();
                tile.edits.set(OverlayField.cell(x & 15, y & 15, z & 15));
            }
            if (System.nanoTime() >= deadline) break;
        }
    }

    void invalidate() { dirty = true; }

    void invalidate(int cx, int cz)
    {
        changedChunks.add(net.minecraft.world.level.ChunkPos.pack(cx, cz));
    }

    private boolean changed(BlockPos pos)
    {
        if (changedChunks.isEmpty()) return false;
        int x = pos.getX(), z = pos.getZ();
        for (int cx = x >> 4; cx <= (x + 15) >> 4; ++cx)
            for (int cz = z >> 4; cz <= (z + 15) >> 4; ++cz)
                if (changedChunks.contains(net.minecraft.world.level.ChunkPos.pack(cx, cz))) return true;
        return false;
    }

    private void synchronize(WorldSchematic world)
    {
        boolean translucent = Configs.Visuals.RENDER_BLOCKS_AS_TRANSLUCENT.getBooleanValue();
        var next = new LocalMesh.Style(translucent, translucent && Configs.Visuals.RENDER_TRANSLUCENT_INNER_SIDES.getBooleanValue(),
                Configs.Visuals.ENABLE_SCHEMATIC_FLUIDS.getBooleanValue(), DataManager.getRenderLayerRange().getLayerMode() != LayerMode.ALL);
        if (!dirty && layout == world.projection() && next.equals(style)) return;
        dirty = false;
        boolean styleChanged = !next.equals(style);
        if (styleChanged)
        {
            plans.values().forEach(MeshPlan::cancel);
            plans.clear();
        }
        layout = world.projection();
        style = next;
        var previousOptions = options;
        options = Visibility.Options.capture(world.getMinY(), world.getMaxY());
        boolean recull = previousOptions != null && options.reduce() != previousOptions.reduce();
        var live = new HashSet<Projection.Geometry>();
        var instances = new HashSet<Instance>();
        for (var region : layout.regions())
        {
            live.add(region.geometry());
            var id = new Instance(region.placement(), region.name());
            instances.add(id);
            var plan = plans.computeIfAbsent(region.geometry(), MeshPlan::new);
            var group = groups.get(id);
            if (group == null || group.plan != plan)
            {
                if (group != null) group.close();
                group = new Group(plan);
                groups.put(id, group);
            }
            // Include newly discovered air-only tiles in the translation pass.
            if (group.region != null && !group.region.min().equals(region.min())) group.translated = true;
            group.region = region;
            group.scanAll = true;
        }
        groups.entrySet().removeIf(entry ->
        {
            if (instances.contains(entry.getKey())) return false;
            entry.getValue().close();
            return true;
        });
        boolean removed = plans.entrySet().removeIf(entry ->
        {
            if (live.contains(entry.getKey())) return false;
            entry.getValue().cancel();
            return true;
        });
        // Invalidate indices without deleting or re-uploading shared vertices.
        for (Group group : groups.values())
        {
            for (var tile : group.byOffset.values())
            {
                ++tile.version;
                if (recull && tile.field != null) backend.queue(tile.field);
            }
        }
        if (removed || styleChanged) meshes.entrySet().removeIf(entry ->
        {
            if (live.contains(entry.getKey().geometry()) && entry.getKey().style().equals(style)) return false;
            entry.getValue().close();
            return true;
        });
    }

    void prepare(Minecraft mc, WorldSchematic world, Vec3 eye, Frustum frustum)
    {
        visible.clear();
        if (world.projection() == null || mc.level == null) return;
        synchronize(world);
        drain(pending, 1_500_000);
        long applyStart = ComparisonProfile.ENABLED && (!checks.isEmpty() || !changedBlocks.isEmpty()) ? System.nanoTime() : 0;
        checks.drain(350_000);
        if (!changedBlocks.isEmpty()) routeEdits();
        long applyNs = applyStart == 0 ? 0 : System.nanoTime() - applyStart;
        candidates.clear();
        int distance = mc.options.getEffectiveRenderDistance() * 16;
        var lighting = LocalMesh.Lighting.capture(world, mc.level.cardinalLighting());
        // Frustum culling only affects draws. Residency follows XZ distance.
        for (Group group : groups.values())
        {
            var plan = group.plan;
            var region = group.region;
            group.needsIndex = !plan.indexed() && group.inIndexRange(eye, distance);
            if (!plan.indexed())
            {
                if (group.needsIndex && !plan.indexing && pending.size() < LIMIT)
                {
                    plan.indexing = true;
                    submit(pending, () ->
                    {
                        var occupied = plan.index(region.geometry());
                        return () -> plan.indexed(occupied);
                    }, () -> plan.indexing = false);
                }
                continue;
            }
            group.refresh(eye, distance);
            group.request(lighting);
            for (var tile : group.byOffset.values()) collect(tile, region, eye, frustum, distance);
            if (region.visible() && (options.sides() || options.outlines())) group.invalidateColumns(changedChunks);
        }
        changedChunks.clear();
        // Do not charge the time spent visiting existing tiles against new
        // comparisons. Rotate the cursor even when updates arrive every frame.
        long scheduleStart = System.nanoTime();
        long deadline = scheduleStart + 440_000;
        waiting = candidates.size();
        for (int i = 0; i < candidates.size() && checks.size() < CHECK_LIMIT; ++i)
        {
            if (checkCursor >= candidates.size()) checkCursor = 0;
            check(mc, candidates.get(checkCursor++));
            --waiting;
            if (System.nanoTime() >= deadline) break;
        }
        if (ComparisonProfile.ENABLED) ComparisonProfile.sections(checks.copiedSections(), checks.borrowedReferences());
        if (!candidates.isEmpty()) checks.endCapture();
        long extraStart = ComparisonProfile.ENABLED ? System.nanoTime() : 0;
        discoverExtras(mc);
        for (var group : groups.values())
            if (group.translated && group.dirtyColumns.isEmpty()) group.translated = false;
        long extrasNs = ComparisonProfile.ENABLED ? System.nanoTime() - extraStart : 0;
        visible.sort(Comparator.comparingDouble(tile -> tile.origin.distToCenterSqr(eye)));
        // Pick up small edits which finished during sorting without a frame
        // of extra latency. Poll only, with a separate short time budget.
        if (checks.size() == 1 && candidates.size() == 1)
        {
            long lateStart = ComparisonProfile.ENABLED ? System.nanoTime() : 0;
            checks.drain(100_000);
            if (ComparisonProfile.ENABLED) applyNs += System.nanoTime() - lateStart;
        }
        if (ComparisonProfile.ENABLED)
        {
            ComparisonProfile.frame(extraStart - scheduleStart, candidates.size() - waiting,
                    applyNs, extrasNs);
            if (!ComparisonProfile.done() && idle()) ComparisonProfile.settled();
        }
    }

    private void collect(Tile tile, Projection.Region region, Vec3 eye, Frustum frustum, int distance)
    {
        if (tile.region != region) tile.move(region);
        if (changed(tile.origin)) ++tile.version;
        if (!region.visible() || !tile.mesh.ready) return;
        var p = tile.origin;
        int axis = options.axis().choose(p.getX(), p.getY(), p.getZ());
        if (axis + 15 < options.min() || axis > options.max() ||
                p.getY() + 15 < options.bottom() || p.getY() >= options.top()) return;

        // Visibility of the camera controls drawing only. A tile behind the
        // player receives the same comparison and lifetime as one in front.
        if (!tile.checking && (tile.applied != tile.version || tile.edits != null)) candidates.add(tile);
        boolean partial = axis < options.min() || axis + 15 > options.max() ||
                p.getY() < options.bottom() || p.getY() + 15 >= options.top();
        if (partial && tile.applied != tile.version) return;
        double dx = Math.max(0, Math.abs(p.getX() + 8 - eye.x) - 8);
        double dz = Math.max(0, Math.abs(p.getZ() + 8 - eye.z) - 8);
        if (dx * dx + dz * dz <= (double) distance * distance && frustum.isVisible(tile.bounds))
            visible.add(tile);
    }

    // Extra blocks in otherwise empty tiles are indexed by actual client
    // changes. Once the scan is complete, a stationary world costs no probes.
    private void discoverExtras(Minecraft mc)
    {
        if (!(options.sides() || options.outlines()) || groups.isEmpty()) return;
        long deadline = System.nanoTime() + 150_000;
        var regions = layout.regions();
        for (int i = 0; i < regions.size(); ++i)
        {
            if (extraCursor >= regions.size()) extraCursor = 0;
            var r = regions.get(extraCursor++);
            var group = groups.get(new Instance(r.placement(), r.name()));
            if (!r.visible() || !group.plan.indexed() || group.dirtyColumns.isEmpty()) continue;
            var size = r.geometry().size();
            int width = (size.getX() + 15) >> 4;
            while (!group.dirtyColumns.isEmpty())
            {
                int column = group.dirtyColumns.nextSetBit(group.nextColumn);
                if (column < 0) column = group.dirtyColumns.nextSetBit(0);
                group.nextColumn = column + 1;
                group.dirtyColumns.clear(column);
                int x = column % width, z = column / width;
                if (!group.near(x * 16, z * 16, group.radius)) continue;
                int bx = r.min().getX() + x * 16, bz = r.min().getZ() + z * 16;
                int y0 = Math.max(0, (options.bottom() - r.min().getY()) >> 4);
                int ny = (Math.min(size.getY(), options.top() - r.min().getY()) + 15) >> 4;
                ClientSnapshot.occupiedRows(mc.level, bx, r.min().getY(), bz, y0, ny, occupiedRows);
                for (int y = occupiedRows.nextSetBit(0); y >= 0; y = occupiedRows.nextSetBit(y + 1))
                {
                    if (group.plan.occupied(x, y, z)) continue;
                    var offset = new BlockPos(x << 4, y << 4, z << 4);
                    group.extra(offset);
                }
                if (System.nanoTime() >= deadline) return;
            }
        }
    }

    private void build(LocalMesh.Key key, Mesh mesh, LocalMesh.Lighting lighting, MeshStorage storage)
    {
        submit(pending, () ->
        {
            var cached = storage.load(key.offset());
            Map<ChunkSectionLayer, MeshPlan.Layer> data;
            if (cached != null) data = cached;
            else
            {
                try (var compiled = LocalMesh.build(key, lighting)) { data = MeshPlan.pack(compiled); }
                storage.save(key.offset(), data);
            }
            return () ->
            {
                if (meshes.get(key) != mesh) return;
                if (cached == null) ++builds;
                else ++restores;
                if (mesh.users == 0) meshes.remove(key);
                else mesh.upload(data);
                ++completed;
            };
        }, () ->
        {
            mesh.ready = true;
            if (mesh.users == 0) meshes.remove(key, mesh);
        });
    }

    private void check(Minecraft mc, Tile tile)
    {
        var origin = tile.origin;
        int x = origin.getX(), y = origin.getY(), z = origin.getZ();
        if (tile.edits != null && tile.applied == tile.version)
        {
            patch(mc, tile);
            return;
        }
        tile.edits = null;
        var snapshot = checks.capture(mc.level, origin, tile.borrowSections);
        tile.borrowSections = false;
        var projection = layout;
        var region = tile.region;
        var settings = options;
        // With one region and full layer coverage, an all-air target has
        // identical answers in local coordinates, irrespective of the origin.
        int coverage = snapshot.emptyCoverage();
        int emptyStyle = -1;
        if (coverage >= 0 && projection.regions().size() == 1 &&
                settings.includes(x, y, z) && settings.includes(x + 15, y + 15, z + 15))
        {
            boolean overlay = coverage == 1 || settings.allChunks();
            emptyStyle = !overlay ? 0 : (settings.sides() ? 1 : 0) | (settings.outlines() ? 2 : 0)
                    | (settings.reduce() ? 4 : 0) | (settings.fluids() ? 8 : 0);
            if (tile.filtered() && tile.emptyStyle == emptyStyle)
            {
                tile.applied = tile.version;
                return;
            }
            if ((!overlay || !(settings.sides() || settings.outlines())) &&
                    (region.tags() == null || region.tags().isEmpty()))
            {
                tile.clearBlocks();
                tile.replaceField(null);
                tile.shown = null;
                tile.entities = new short[0];
                tile.blocks.putAll(tile.mesh.full);
                tile.emptyStyle = emptyStyle;
                tile.applied = tile.version;
                return;
            }
        }
        final int reuse = emptyStyle;
        boolean blank = tile.group.extras.get(tile.key.offset()) == tile;
        var owners = Map.copyOf(tile.mesh.owners);
        long version = tile.version;
        ++comparisons;
        tile.checking = true;
        checks.submit(() ->
        {
            long begin = ComparisonProfile.ENABLED ? System.nanoTime() : 0;
            Visibility sample;
            try
            {
                sample = Visibility.compute(projection, region, origin, snapshot, settings, owners, blank);
            }
            catch (ClientSnapshot.ReadConflict conflict)
            {
                sample = null;
            }
            var result = sample;
            if (result == null)
            {
                // Leave applied behind version. Retry only this tile on the
                // next pass, unless a new placement superseded it.
                return () ->
                {
                    tile.checking = false;
                    if (ComparisonProfile.ENABLED) ComparisonProfile.conflict();
                };
            }
            long duration = ComparisonProfile.ENABLED ? System.nanoTime() - begin : 0;
            return () ->
            {
                if (ComparisonProfile.ENABLED) ComparisonProfile.worker(duration, result.patches != null);
                tile.checking = false;
                if (!tile.closed && version == tile.version)
                {
                    tile.emptyStyle = reuse;
                    tile.apply(result);
                }
            };
        }, () -> tile.checking = false);
    }

    private void patch(Minecraft mc, Tile tile)
    {
        var origin = tile.origin;
        var projection = layout;
        var region = tile.region;
        var settings = options;
        var owners = Map.copyOf(tile.mesh.owners);
        var previous = tile.shown;
        var entities = tile.entities;
        long version = tile.version;
        var cells = ProjectionComparisonService.takeChanges(mc.level, origin, tile.edits);
        if (tile.edits.isEmpty()) tile.edits = null;
        tile.checking = true;
        tile.emptyStyle = -1;
        pointChecks += cells.length;
        checks.submit(() ->
        {
            long begin = ComparisonProfile.ENABLED ? System.nanoTime() : 0;
            var result = Visibility.patch(projection, region, origin, cells, settings, owners, previous, entities);
            long duration = ComparisonProfile.ENABLED ? System.nanoTime() - begin : 0;
            return () ->
            {
                if (ComparisonProfile.ENABLED) ComparisonProfile.worker(duration, result.patches != null);
                tile.checking = false;
                if (!tile.closed && version == tile.version) tile.apply(result);
            };
        }, () -> { tile.checking = false; ++tile.version; });
    }

    private static void drain(List<CompletableFuture<Runnable>> queue, long budget)
    {
        long deadline = System.nanoTime() + budget;
        for (var it = queue.iterator(); it.hasNext(); )
        {
            var result = it.next().getNow(null);
            if (result == null) continue;
            it.remove();
            result.run();
            if (System.nanoTime() >= deadline) break;
        }
    }

    private static void submit(List<CompletableFuture<Runnable>> queue, Supplier<Runnable> work, Runnable failure)
    {
        queue.add(CompletableFuture.supplyAsync(work, WORKERS).exceptionally(error ->
        {
            Litematica.LOGGER.error("Projection worker failed", error);
            return failure;
        }));
    }

    void drawOverlay(Vec3 eye, org.joml.Matrix4fc matrix)
    {
        if (options != null && (options.sides() || options.outlines()))
            backend.drawOverlay(visible, eye, ProjectionRenderBackend.Frame.capture(matrix, options));
    }

    private boolean idle()
    {
        if (!pending.isEmpty() || !checks.isEmpty() || !changedBlocks.isEmpty() || waiting != 0 ||
                backend.pending() != 0 || groups.isEmpty()) return false;
        for (var g : groups.values())
            if (g.needsIndex || g.cursor < g.requests.size() || !g.dirtyColumns.isEmpty())
                return false;
        return true;
    }

    private long fingerprint()
    {
        long result = 0;
        for (var group : groups.values())
            for (var tile : group.byOffset.values())
            {
                long h = tile.key.offset().asLong() * 31;
                int indices = 0;
                for (var buf : tile.blocks.values()) indices += buf.getIndexCount();
                if (tile.field != null || indices != 0)
                    result += Long.rotateLeft(h ^ (tile.field == null ? 0 : Arrays.hashCode(tile.field.data)),
                            indices & 63) + indices;
            }
        return result;
    }

    String stats()
    {
        int total = plans.values().stream().mapToInt(MeshPlan::total).sum();
        return "Visible " + visible.size() + (ComparisonProfile.ENABLED && ComparisonProfile.done() ? " / hash " + fingerprint() : "") + " / resident " + meshes.size() + "/" + total +
                " / builds " + builds + " / restores " + restores + " / completed " + completed + " / uploads " + vertexPool.uploads +
                " / checks " + comparisons + " / points " + pointChecks + " / " + backend.stats() +
                " / bufferBytes " + (vertexPool.resident + blockIndices.resident) + " / vertices " + (vertexPool.resident >> 20) + " MiB / indices " +
                (blockIndices.resident >> 20) + " MiB / pending " + (pending.size() + checks.size() + waiting + changedBlocks.size() + backend.pending());
    }

    @Override public void close()
    {
        groups.values().forEach(Group::close);
        groups.clear();
        candidates.clear();
        waiting = 0;
        meshes.values().forEach(Mesh::close);
        meshes.clear();
        backend.close();
        changedBlocks.clear();
        visible.clear();
        layout = null;
        dirty = true;
        changedChunks.clear();
        plans.values().forEach(MeshPlan::cancel);
        plans.clear();
        // Pending jobs release native allocations on the worker, even after unload.
        for (var task : pending) task.cancel(false);
        pending.clear();
        checks.clear();
    }
}
