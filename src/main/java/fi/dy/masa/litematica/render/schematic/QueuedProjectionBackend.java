package fi.dy.masa.litematica.render.schematic;

import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Map;

/** Coalesce edits until the next upload. Visibility changes never invalidate a slot. */
abstract class QueuedProjectionBackend<S extends AutoCloseable> implements ProjectionRenderBackend
{
    protected final Map<OverlayField, S> slots = new IdentityHashMap<>();
    private final LinkedHashSet<OverlayField> dirty = new LinkedHashSet<>();
    private long uploads, patches, affected;

    @Override public final void queue(OverlayField field) { dirty.add(field); }
    @Override public int pending() { return dirty.size(); }

    @Override public final void release(OverlayField field)
    {
        dirty.remove(field);
        S slot = slots.remove(field);
        if (slot != null) dispose(slot);
    }

    protected abstract void sync(OverlayField field, boolean reduce);
    protected abstract String mode();
    protected abstract long allocatedBytes();

    protected final void flush(boolean reduce)
    {
        long deadline = System.nanoTime() + 900_000;
        for (var it = dirty.iterator(); it.hasNext(); )
        {
            var field = it.next();
            sync(field, reduce);
            if (field.full) ++uploads;
            else
            {
                patches += field.changed.cardinality();
                affected += field.affected.cardinality();
            }
            field.uploaded();
            it.remove();
            if (System.nanoTime() >= deadline) break;
        }
    }

    @Override public String stats()
    {
        return "overlay " + mode() + " / overlayUploads " + uploads + " / patchBytes " + patches +
                " / affected " + affected + " / overlayBytes " + allocatedBytes() + " / overlayMiB " + (allocatedBytes() >> 20);
    }

    private void dispose(S slot)
    {
        try { slot.close(); }
        catch (Exception e) { throw new IllegalStateException("Failed to close projection slot", e); }
    }

    @Override public void close()
    {
        dirty.clear();
        slots.values().forEach(this::dispose);
        slots.clear();
    }
}
