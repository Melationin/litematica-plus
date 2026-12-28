package fi.dy.masa.litematica.render.schematic;

import java.util.Arrays;
import java.util.Locale;
import it.unimi.dsi.fastutil.longs.LongArrayList;

/** Optional runClient benchmark. All samples are collected on the render
 * thread, including worker durations returned with their completion callbacks. */
public final class ComparisonProfile
{
    static final boolean ENABLED = Boolean.getBoolean("mesh.profile");
    private static final LongArrayList frames = new LongArrayList();
    private static final LongArrayList workers = new LongArrayList();
    private static long start, last, dispatch, apply, extras, compareEnd;
    private static int snapshots, pointTasks, copies, references, conflicts;

    private ComparisonProfile() {}

    public static void begin()
    {
        frames.clear();
        workers.clear();
        snapshots = pointTasks = copies = references = conflicts = 0;
        dispatch = apply = extras = 0;
        start = last = compareEnd = System.nanoTime();
    }

    static void sections(int copied, int borrowed)
    {
        if (done()) return;
        copies += copied;
        references += borrowed;
    }

    static void conflict() { ++conflicts; }

    static void worker(long nanos, boolean point)
    {
        workers.add(nanos);
        if (point) ++pointTasks;
    }

    static void frame(long scheduleNs, int samples, long applyNs, long extrasNs)
    {
        if (done()) return;
        dispatch += scheduleNs;
        apply += applyNs;
        extras += extrasNs;
        snapshots += samples;
        frames.add(scheduleNs + applyNs + extrasNs);
        if (samples > 0 || applyNs > 0) compareEnd = System.nanoTime();
    }

    static void settled()
    {
        if (last == start) last = System.nanoTime();
    }

    private static long percentile(long[] values, double q)
    {
        return values.length == 0 ? 0 : values[(int) Math.ceil(values.length * q) - 1];
    }

    public static boolean done() { return last != start; }

    public static String report()
    {
        var cpu = frames.toLongArray();
        var jobs = workers.toLongArray();
        Arrays.sort(cpu);
        Arrays.sort(jobs);
        return String.format(Locale.ROOT,
                "wallMs=%.3f compareMs=%.3f frames=%d samples=%d dispatchMs=%.3f applyMs=%.3f extrasMs=%.3f mainP95ms=%.3f mainMaxMs=%.3f jobs=%d points=%d workerSumMs=%.3f jobP50us=%.2f jobP95us=%.2f sectionCopies=%d sectionRefs=%d conflicts=%d",
                (last - start) / 1e6, (compareEnd - start) / 1e6, cpu.length, snapshots, dispatch / 1e6, apply / 1e6,
                extras / 1e6, percentile(cpu, .95) / 1e6, percentile(cpu, 1) / 1e6,
                jobs.length, pointTasks, Arrays.stream(jobs).sum() / 1e6,
                percentile(jobs, .5) / 1e3, percentile(jobs, .95) / 1e3, copies, references, conflicts);
    }
}
