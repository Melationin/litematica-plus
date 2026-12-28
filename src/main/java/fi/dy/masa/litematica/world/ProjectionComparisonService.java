package fi.dy.masa.litematica.world;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

import fi.dy.masa.litematica.Litematica;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Shared full and incremental comparison. A tile is local to a consumer,
 * not the client chunk grid. Workers return callbacks for the owning thread. */
public final class ProjectionComparisonService
{
    private ProjectionComparisonService() {}

    /** One independent queue per consumer. Snapshot caches only live for the
     * capture pass. Resetting a subscription discards even completed callbacks. */
    public static final class Subscription
    {
        private final Executor workers;
        private final ArrayList<CompletableFuture<Runnable>> tasks = new ArrayList<>();
        private final ClientSnapshot.Batch snapshots = new ClientSnapshot.Batch();

        public Subscription(Executor workers) { this.workers = java.util.Objects.requireNonNull(workers); }
        public int size() { return tasks.size(); }
        public boolean isEmpty() { return tasks.isEmpty(); }
        public int copiedSections() { return snapshots.copiedSections(); }
        public int borrowedReferences() { return snapshots.borrowedReferences(); }
        public void endCapture() { snapshots.clear(); }

        public ClientSnapshot capture(ClientLevel level, BlockPos origin, boolean borrow)
        {
            return snapshots.tile(level, origin.getX(), origin.getY(), origin.getZ(), borrow);
        }

        public void submit(Supplier<Runnable> compare, Runnable failure)
        {
            tasks.add(CompletableFuture.supplyAsync(compare, workers).exceptionally(error ->
            {
                Litematica.LOGGER.error("Projection comparison failed", error);
                return failure;
            }));
        }

        public void drain(long budgetNs)
        {
            long end = System.nanoTime() + budgetNs;
            for (var it = tasks.iterator(); it.hasNext(); )
            {
                var apply = it.next().getNow(null);
                if (apply == null) continue;
                it.remove();
                apply.run();
                if (tasks.isEmpty() || System.nanoTime() >= end) return;
            }
        }

        public void clear()
        {
            for (var task : tasks) task.cancel(false);
            tasks.clear();
            endCapture();
        }
    }

    /** Resolve only dirty cells on the client thread, with bounded work per pass. */
    public static Sample[] takeChanges(ClientLevel level, BlockPos origin, BitSet edits)
    {
        var samples = new Sample[Math.min(64, edits.cardinality())];
        int i = -1;
        for (int j = 0; j < samples.length; ++j)
        {
            i = edits.nextSetBit(i + 1);
            edits.clear(i);
            var p = origin.offset(i & 15, i >> 8, i >> 4 & 15);
            var chunk = level.getChunkSource().getChunkNow(p.getX() >> 4, p.getZ() >> 4);
            samples[j] = new Sample(i, chunk == null ? Projection.AIR : chunk.getBlockState(p), chunk != null);
        }
        return samples;
    }

    public interface Range
    {
        boolean includes(int x, int y, int z);

        default boolean coversTile(int x, int y, int z)
        {
            return includes(x, y, z) && includes(x + 15, y + 15, z + 15);
        }

        default boolean intersectsRow(int x, int y, int z, int width) { return true; }
    }

    @FunctionalInterface
    public interface Sink
    {
        void difference(int cell, BlockState expected, BlockState actual, boolean loaded);
    }

    public record Sample(int cell, BlockState actual, boolean loaded) {}

    /** Return false if a simultaneous schematic edit invalidated the packed read. */
    public static boolean scan(Projection layout, Projection.Region region, BlockPos origin,
                               ClientSnapshot client, Range range, boolean blank, Sink sink)
    {
        var geometry = region.geometry();
        var read = blank ? null : geometry.blocks().tryReadPacked();
        if (!blank && read == null) return false;
        boolean single = layout.regions().size() == 1;
        boolean direct = !blank && geometry.direct();
        int x0 = origin.getX(), y0 = origin.getY(), z0 = origin.getZ();
        int sx = x0 - region.min().getX(), sy = y0 - region.min().getY(), sz = z0 - region.min().getZ();
        int width = Math.min(16, geometry.size().getX() - sx);
        int height = Math.min(16, geometry.size().getY() - sy);
        int depth = Math.min(16, geometry.size().getZ() - sz);
        boolean full = range.coversTile(x0, y0, z0);
        for (int dy = 0; dy < height; ++dy)
            for (int dz = 0; dz < depth; ++dz)
            {
                int y = y0 + dy, z = z0 + dz;
                if (!full && !range.intersectsRow(x0, y, z, width)) continue;
                long start = direct ? read.index(sx, sy + dy, sz + dz) : 0;
                boolean emptyClient = client.emptyRow(y, z);
                // Skip the entire run only when BOTH sides are air. Otherwise
                // even an empty schematic row may contain extra world blocks.
                boolean emptySource = blank || direct && read.airRun(start, width);
                if (emptyClient && emptySource) continue;
                int row = (dy << 8) | (dz << 4);
                for (int dx = 0; dx < width; ++dx)
                {
                    int x = x0 + dx;
                    if (!full && !range.includes(x, y, z)) continue;
                    if (!single && layout.owner(x, y, z) != region) continue;
                    var actual = emptyClient ? Projection.AIR : client.state(x, y, z);
                    if (emptySource && actual.isAir()) continue;
                    var expected = emptySource ? Projection.AIR : direct ? read.state(start + dx)
                            : geometry.state(sx + dx, sy + dy, sz + dz, read);
                    if (expected == actual) continue;
                    int i = row + dx;
                    if (!expected.is(Blocks.STRUCTURE_VOID))
                        sink.difference(i, expected, actual, client.loaded(x, z));
                }
            }
        return read == null || read.valid();
    }

    /** A cleared difference must also be reported to incremental consumers. */
    public static void patch(Projection layout, Projection.Region region, BlockPos origin, Sample change,
                             Range range, Sink sink)
    {
        int i = change.cell();
        int x = origin.getX() + (i & 15), y = origin.getY() + (i >> 8), z = origin.getZ() + (i >> 4 & 15);
        BlockState expected = change.actual();
        if (region.contains(x, y, z) && range.includes(x, y, z) &&
                (layout.regions().size() == 1 || layout.owner(x, y, z) == region))
            expected = region.state(x, y, z);
        if (expected == change.actual() || expected.is(Blocks.STRUCTURE_VOID))
            sink.difference(i, Projection.AIR, Projection.AIR, change.loaded());
        else sink.difference(i, expected, change.actual(), change.loaded());
    }
}
