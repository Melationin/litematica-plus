package fi.dy.masa.litematica.printer;

import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import net.minecraft.world.level.ChunkPos;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.Executors;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Item;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import fi.dy.masa.malilib.util.LayerMode;
import fi.dy.masa.litematica.Litematica;
import plus.PlusConfig.Generic;
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.util.EntityUtils;
import fi.dy.masa.litematica.util.InventoryUtils;
import fi.dy.masa.litematica.world.Projection;
import fi.dy.masa.litematica.world.ProjectionComparisonService;
import fi.dy.masa.litematica.world.SchematicWorldHandler;

/** Client thread owns the session and all interactions. Workers only receive
 * immutable plans, samples and copied client sections. */
public final class Printer
{
    public static final Printer INSTANCE = new Printer();
    private final ProjectionComparisonService.Subscription planning = new ProjectionComparisonService.Subscription(
            Executors.newFixedThreadPool(Math.clamp(Runtime.getRuntime().availableProcessors() / 4, 1, 4),
                    Thread.ofPlatform().daemon().name("Litematica printer ", 0).factory()));
    private record Pending(BlockState expected, int sequence, long deadline, boolean distant) {}

    private ClientLevel level;
    private Projection source, layout;
    private SchematicPlacement selected;
    private static final class Section
    {
        final BlockPos origin;
        PrintWindow window;
        BitSet candidates;
        java.util.Map<Item, Integer> demand;
        boolean loading;
        List<PrintWindow.Target> targets = List.of();
        int cursor;

        Section(BlockPos origin) { this.origin = origin; }
        void discard() { targets = List.of(); cursor = 0; }
        boolean ready() { return cursor < targets.size(); }
        final BitSet edits = new BitSet();
        final BitSet occupied = new BitSet();
    }

    private record Retry(int failures, long until) {}
    private final HashSet<ChunkPos> loaded = new HashSet<>();
    private final HashMap<BlockPos, Section> sections = new HashMap<>();
    private final LinkedHashMap<BlockPos, Retry> retries = new LinkedHashMap<>();
    private List<BlockPos> order = List.of();
    private int sectionIndex, distantFailures;
    private long distantRetry;
    private static final int PREFETCH = 12;
    private final ArrayList<Section> active = new ArrayList<>(PREFETCH);
    private boolean sorting;
    private long lastSort;
    private double interactionRange;
    private boolean reorder, air;
    private Vec3 orderEye;
    private int inventoryVersion, selectedSlot;
    private LayerMode layerMode;
    private Direction.Axis layerAxis;
    private int layerMin, layerMax;
    private boolean dirty;
    private Vec3 lastEye;
    private double range;
    // Vanilla acknowledges all interactions up to a sequence. Insertion order
    // is also deadline order because every request has the same timeout.
    private final LinkedHashMap<BlockPos, Pending> pending = new LinkedHashMap<>();
    // A fixed duration keeps expiry in insertion order. No sequence tracking in this mode.
    private final Long2LongLinkedOpenHashMap cooldowns = new Long2LongLinkedOpenHashMap();
    private boolean unlimited, waitForAck, useBoxes;
    private final ShulkerSupply supply = new ShulkerSupply();
    private final PredictedInventory backpack = new PredictedInventory();
    private final LinkedHashMap<Item, LongArrayList> materials = new LinkedHashMap<>();
    private ItemStack materialTemplate = ItemStack.EMPTY;
    private int cooldownTicks;
    private long ticks, wake, confirmed;
    private long attempts;

    private Printer() {}

    public boolean awaitingShulker() { return supply.waiting(); }
    public long attempts() { return attempts; }
    public int awaitingConfirmation() { return pending.size(); }
    public long confirmed() { return confirmed; }

    public void reset()
    {
        level = null;
        source = layout = null;
        selected = null;
        supply.clear();
        backpack.clear();
        materials.clear();
        pending.clear();
        cooldowns.clear();
        invalidate();
    }

    private void invalidate()
    {
        // Detach the old future. Even a worker already running cannot publish
        // into the new placement or dimension.
        planning.clear();
        active.clear();
        sorting = false;
        sections.clear();
        distantFailures = 0;
        distantRetry = 0;
        retries.clear();
        order = List.of();
        orderEye = lastEye = null;
        sectionIndex = 0;
        wake = Long.MAX_VALUE;
        reorder = dirty = true;
    }

    public void leaveWorld()
    {
        loaded.clear();
        reset();
    }

    public void changed(ClientLevel world, BlockPos pos)
    {
        if (level != world) return;
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        var section = sections.get(new BlockPos(x & ~15, y & ~15, z & ~15));
        if (section == null) return;
        int cell = (x & 15) | (z & 15) << 4 | (y & 15) << 8;
        // This printer never replaces blocks. A non-air update can be removed
        // from the missing set directly, without queuing another comparison.
        boolean empty = world.getBlockState(pos).isAir();
        section.occupied.set(cell, !empty);
        section.edits.set(cell, empty);
        if (empty && lastEye != null && pos.distToCenterSqr(lastEye) <= 64)
            sectionIndex = 0;
        dirty = true;
    }

    public void chunkChanged(int x, int z, boolean present)
    {
        var column = new ChunkPos(x, z);
        if (present) loaded.add(column);
        else loaded.remove(column);
        if (level == null) return;
        for (int y = level.getMinY(); y <= level.getMaxY(); y += 16)
            sections.remove(new BlockPos(x << 4, y, z << 4));
        if (orderEye == null || PrintWindow.nearestDistanceSquared(
                new BlockPos(x << 4, (int) orderEye.y - 8, z << 4), orderEye) <= (range + 4) * (range + 4))
            reorder = true;
    }

    public void acknowledge(ClientLevel world, int sequence)
    {
        if (world != level) return;
        while (!pending.isEmpty())
        {
            var entry = pending.firstEntry();
            if (sequence - entry.getValue().sequence() < 0) break;
            pending.pollFirstEntry();
            var pos = entry.getKey();
            if (world.hasChunkAt(pos) && world.getBlockState(pos) == entry.getValue().expected())
            {
                ++confirmed;
                if (entry.getValue().distant())
                {
                    distantFailures = 0;
                    distantRetry = 0;
                }
                retries.remove(pos);
            }
            else
            {
                backoff(pos);
                // Acknowledged predictions that rolled back are not successful placements.
                // Keep the near queue running while backing off rejected distant bursts.
                if (entry.getValue().distant() && ++distantFailures >= 4 && distantRetry <= ticks)
                {
                    distantRetry = ticks + 40;
                    if (distantFailures == 4)
                        Litematica.LOGGER.info("Printer: distant placements reverted. Player interaction range is {}, printer radius is {}",
                                interactionRange, Generic.PRINTER_RANGE.getIntegerValue());
                }
            }
            changed(world, pos);
        }
    }

    private void backoff(BlockPos pos)
    {
        var previous = retries.remove(pos);
        int failures = previous == null ? 1 : Math.min(5, previous.failures() + 1);
        long until = ticks + (2L << failures);
        retries.put(pos, new Retry(failures, until));
        // Bound history even if a server rejects an entire large placement.
        if (retries.size() > 4096) retries.pollFirstEntry();
        wake = Math.min(wake, until);
    }

    public void tick(Minecraft mc)
    {
        try
        {
            runTick(mc);
        }
        finally
        {
            backpack.restore(mc);
        }
    }

    public void containerReady(int id)
    {
        if (supply.receive(Minecraft.getInstance(), id))
        {
            backpack.clear();
            dirty = true;
            reorder = true;
        }
    }

    private void runTick(Minecraft mc)
    {
        if (!Generic.PRINTER_ENABLED.getBooleanValue() || mc.level == null || mc.player == null || mc.gameMode == null)
        {
            if (level != null) reset();
            return;
        }
        ++ticks;
        var world = SchematicWorldHandler.getSchematicWorld();
        var projection = plus.Boot.WORLD ? (world == null ? null : world.projection())
                : Projection.capture(DataManager.getSchematicPlacementManager().getAllSchematicsPlacements());
        if (!plus.Boot.WORLD && projection.equals(source)) projection = source;
        boolean only = Generic.PRINTER_SELECTED_ONLY.getBooleanValue();
        var choice = only ? DataManager.getSchematicPlacementManager().getSelectedSchematicPlacement() : null;
        if (projection == null || projection.regions().isEmpty() || only && (choice == null || !choice.isEnabled()))
        {
            if (level != null) reset();
            return;
        }
        if (level != mc.level || projection != source || selected != choice)
        {
            reset();
            level = mc.level;
            selected = choice;
            source = projection;
            layout = only ? new Projection(source.regions().stream().filter(r -> r.placement() == choice).toList(),
                    source.replace()) : source;
        }
        boolean fullSpeed = Generic.PRINTER_UNLIMITED.getBooleanValue();
        boolean wait = !fullSpeed && Generic.PRINTER_WAIT_FOR_ACK.getBooleanValue();
        int duration = fullSpeed ? 0 : Generic.PRINTER_COOLDOWN_TICKS.getIntegerValue();
        if (unlimited != fullSpeed || wait != waitForAck || !wait && cooldownTicks != duration)
        {
            if (unlimited != fullSpeed) invalidate();
            unlimited = fullSpeed;
            waitForAck = wait;
            cooldownTicks = duration;
            pending.clear();
            cooldowns.clear();
            retries.clear();
            distantFailures = 0;
            distantRetry = 0;
            reorder = true;
        }
        while (!cooldowns.isEmpty() && ticks >= cooldowns.get(cooldowns.firstLongKey()))
        {
            var pos = BlockPos.of(cooldowns.firstLongKey());
            cooldowns.removeFirstLong();
            if (level.hasChunkAt(pos) && level.getBlockState(pos).isAir()) changed(level, pos);
        }
        while (!pending.isEmpty() && ticks >= pending.firstEntry().getValue().deadline())
        {
            var pos = pending.pollFirstEntry().getKey();
            backoff(pos);
            changed(level, pos);
        }

        var player = mc.player;
        if (supply.busy(mc)) return;
        if (useBoxes != Generic.PRINTER_SHULKER.getBooleanValue())
        {
            useBoxes = Generic.PRINTER_SHULKER.getBooleanValue();
            invalidate();
        }
        if (layout.regions().isEmpty() || mc.gui.screen() != null || mc.isPaused() || !player.isAlive() ||
                player.isSpectator() || player.isUsingItem() || player.containerMenu != player.inventoryMenu ||
                mc.options.keyAttack.isDown() || mc.options.keyUse.isDown() || mc.gameMode.isDestroying()) return;

        var eye = player.getEyePosition();
        int radius = Generic.PRINTER_RANGE.getIntegerValue();
        double reach = radius == 0 ? Double.POSITIVE_INFINITY : radius;
        if (interactionRange != player.blockInteractionRange() || range != reach)
        {
            interactionRange = player.blockInteractionRange();
            distantFailures = 0;
            distantRetry = 0;
            reorder = true;
        }
        if (orderEye == null || orderEye.distanceToSqr(eye) >= 64 ||
                air != Generic.PRINTER_AIR_PLACE.getBooleanValue())
        {
            air = Generic.PRINTER_AIR_PLACE.getBooleanValue();
            reorder = true;
        }

        var bounds = DataManager.getRenderLayerRange();
        if (bounds.getLayerMode() != layerMode || bounds.getAxis() != layerAxis ||
                bounds.getMinLayerBoundary() != layerMin || bounds.getMaxLayerBoundary() != layerMax)
        {
            layerMode = bounds.getLayerMode();
            layerAxis = bounds.getAxis();
            layerMin = bounds.getMinLayerBoundary();
            layerMax = bounds.getMaxLayerBoundary();
            reorder = true;
            dirty = true;
        }
        var inv = player.getInventory();
        if (EntityUtils.isCreativeMode(player)) backpack.clear();
        else if (backpack.sync(inv, ticks)) dirty = true;
        if (lastEye == null || !lastEye.equals(eye) || reach != range ||
                inv.getTimesChanged() != inventoryVersion || inv.getSelectedSlot() != selectedSlot || ticks >= wake)
        {
            lastEye = eye;
            inventoryVersion = inv.getTimesChanged();
            selectedSlot = inv.getSelectedSlot();
            range = reach;
            dirty = true;
            if (ticks >= wake) wake = Long.MAX_VALUE;
        }

        if (!planning.isEmpty()) planning.drain(unlimited ? Long.MAX_VALUE / 2 : 500_000);
        if (level == null) return;
        // Start the first nearby snapshots in parallel with the global order.
        // At normal survival reach, losing a second tick can already leave the
        // back row of a narrow wall outside the moving sphere.
        if (unlimited && orderEye == null && !sorting && sections.isEmpty())
        {
            var center = BlockPos.containing(eye);
            for (int x = (center.getX() - 8) & ~15; x <= center.getX() + 8; x += 16)
                for (int z = (center.getZ() - 8) & ~15; z <= center.getZ() + 8; z += 16)
                {
                    if (!layout.touches(x >> 4, z >> 4)) continue;
                    for (int y = (center.getY() - 8) & ~15; y <= center.getY() + 8; y += 16)
                    {
                        var origin = new BlockPos(x, y, z);
                        if (!level.isInWorldBounds(origin) || !level.hasChunkAt(origin)) continue;
                        var section = new Section(origin);
                        sections.put(origin, section);
                        prepare(section);
                    }
                }
        }
        // Keep consuming the old batches while a moving player gets a new order.
        if (reorder && !sorting && (unlimited || orderEye == null || ticks - lastSort >= 3))
        {
            var columns = loaded.toArray(ChunkPos[]::new);
            var projectionLayout = layout;
            int bottom = level.getMinY() >> 4, top = level.getMaxY() >> 4;
            lastSort = ticks;
            sorting = true;
            reorder = false;
            planning.submit(() ->
            {
                var sorted = PrintWindow.sections(projectionLayout, columns, bottom, top, eye, reach + 32);
                return () ->
                {
                    orderEye = eye;
                    order = sorted;
                    sectionIndex = 0;
                    sorting = false;
                    dirty = true;
                };
            }, this::failed);
        }

        if (Generic.PRINTER_SHULKER.getBooleanValue() && !EntityUtils.isCreativeMode(player) &&
                restock(mc, eye, reach)) return;
        if (unlimited)
        {
            sweep(mc, eye, reach);
            return;
        }
        double limit = ticks < distantRetry ? Math.min(interactionRange, reach) : reach;
        if (ticks < distantRetry) wake = Math.min(wake, distantRetry);
        prefetch(mc, eye, limit);
        int remaining = Generic.PRINTER_PER_TICK.getIntegerValue();
        int capacity = Generic.PRINTER_MAX_PENDING.getIntegerValue();
        // Bound unsuccessful searches separately so the cost of the first
        // interaction does not effectively limit every tick to one placement.
        int skipped = 0;
        long searchStart = System.nanoTime();
        while (remaining > 0 && (!waitForAck || pending.size() < capacity))
        {
            var batch = nearest(eye, player.getMainHandItem().getItem());
            if (batch == null) break;
            var target = batch.targets.get(batch.cursor++);
            var pos = target.pos();
            if ((waitForAck ? pending.containsKey(pos) : cooldowns.containsKey(pos.asLong())) ||
                    pos.distToCenterSqr(eye) > limit * limit ||
                    !level.hasChunkAt(pos) || !level.getBlockState(pos).isAir())
            {
                if (System.nanoTime() - searchStart >= 250_000) break;
                continue;
            }
            var retry = retries.get(pos);
            if (retry != null && ticks < retry.until()) wake = Math.min(wake, retry.until());
            else if (attempt(mc, pos, target.state()))
            {
                --remaining;
                if (mc.gui.screen() != null || player.isUsingItem() || player.containerMenu != player.inventoryMenu) break;
                searchStart = System.nanoTime();
                continue;
            }
            if (++skipped >= 8 || System.nanoTime() - searchStart >= 250_000) break;
        }
    }

    // Full speed uses the missing-cell bitmap directly. A moving sphere can
    // intersect the same section at a different slice every tick. Never freeze
    // that slice into a sorted queue based on an old eye position.
    private void sweep(Minecraft mc, Vec3 eye, double reach)
    {
        if (!dirty) return;
        dirty = false;
        double radius2 = reach * reach;
        double ahead = reach + 24;
        var bounds = DataManager.getRenderLayerRange();
        int queued = 0;
        for (var origin : order)
        {
            double distance = PrintWindow.nearestDistanceSquared(origin, eye);
            if (distance > ahead * ahead) continue;
            var section = sections.get(origin);
            if (section == null)
            {
                if (!level.hasChunkAt(origin)) continue;
                // Bound snapshot memory, including the unlimited-radius case.
                // Already prepared sections can still dispatch in this tick.
                if (planning.size() >= 256)
                {
                    dirty = true;
                    continue;
                }
                section = new Section(origin);
                sections.put(origin, section);
                prepare(section);
                continue;
            }
            if (section.loading || distance > radius2) continue;
            var cells = section.candidates;
            if (cells == null) continue;
            // Changes during the snapshot take precedence over its result.
            applyChanges(section);
            if (cells.isEmpty()) continue;
            if (!level.hasChunkAt(origin)) continue;
            for (int i = cells.nextSetBit(0); i >= 0; i = cells.nextSetBit(i + 1))
            {
                int x = origin.getX() + (i & 15);
                int y = origin.getY() + (i >> 8);
                int z = origin.getZ() + (i >> 4 & 15);
                if (eye.distanceToSqr(x + 0.5, y + 0.5, z + 0.5) > radius2) continue;
                var pos = new BlockPos(x, y, z);
                if (!bounds.isPositionWithinRange(pos)) continue;
                var expected = layout.state(x, y, z);
                if (!level.getBlockState(pos).isAir() || expected.isAir() || !PlacementRule.supported(expected))
                {
                    cells.clear(i);
                    if (section.demand != null && PlacementRule.supported(expected))
                        section.demand.computeIfPresent(expected.getBlock().asItem(), (key, n) -> n == 1 ? null : n - 1);
                    continue;
                }
                materials.computeIfAbsent(expected.getBlock().asItem(), ignored -> new LongArrayList()).add(pos.asLong());
                // Bound scratch memory on huge schematics without limiting the
                // number of placements in a tick. Normal reach fits one batch.
                if (++queued >= 65536)
                {
                    if (!dispatchMaterials(mc)) return;
                    queued = 0;
                }
            }
        }
        dispatchMaterials(mc);
    }

    // Consume the held type first, then the other hotbar types before reusing
    // a selected slot for main inventory stacks. Group across section borders.
    private boolean dispatchMaterials(Minecraft mc)
    {
        var inventory = mc.player.getInventory();
        try
        {
            if (!dispatch(mc, materials.remove(mc.player.getMainHandItem().getItem()))) return false;
            // Finish on a pickable slot so the first main-inventory batch
            // can use the same selected slot without a carried-item packet.
            int last = -1;
            for (int i = 0; i < 9; ++i)
                if (materials.containsKey(inventory.getItem(i).getItem()) && InventoryUtils.canPickToSlot(inventory, i))
                    last = i;
            for (int i = 0; i < 9 && !materials.isEmpty(); ++i)
                if (i != last && !dispatch(mc, materials.remove(inventory.getItem(i).getItem()))) return false;
            if (last >= 0 && !dispatch(mc, materials.remove(inventory.getItem(last).getItem()))) return false;
            for (var positions : materials.values())
                if (!dispatch(mc, positions)) return false;
            return true;
        }
        finally
        {
            materials.clear();
        }
    }

    private boolean dispatch(Minecraft mc, LongArrayList positions)
    {
        if (positions == null) return true;
        for (int i = 0; i < positions.size(); ++i)
        {
            var pos = BlockPos.of(positions.getLong(i));
            if (!level.getBlockState(pos).isAir()) continue;
            var expected = layout.state(pos.getX(), pos.getY(), pos.getZ());
            if (attempt(mc, pos, expected) && (mc.gui.screen() != null || mc.player.isUsingItem() ||
                    mc.player.containerMenu != mc.player.inventoryMenu))
            {
                dirty = true;
                return false;
            }
        }
        return true;
    }

    private void applyChanges(Section section)
    {
        var cells = section.candidates;
        if (section.demand != null)
        {
            // Only count actual changes in membership, including edits that
            // arrived while the initial section comparison was running.
            section.occupied.and(cells);
            section.edits.andNot(cells);
            updateDemand(section, section.occupied, -1);
            updateDemand(section, section.edits, 1);
        }
        cells.andNot(section.occupied);
        section.occupied.clear();
        cells.or(section.edits);
        section.edits.clear();
    }

    private void updateDemand(Section section, BitSet edits, int delta)
    {
        var p = section.origin;
        for (int i = edits.nextSetBit(0); i >= 0; i = edits.nextSetBit(i + 1))
        {
            var state = layout.state(p.getX() + (i & 15), p.getY() + (i >> 8), p.getZ() + (i >> 4 & 15));
            if (!state.isAir() && PlacementRule.supported(state))
                section.demand.merge(state.getBlock().asItem(), delta, (n, d) -> n + d == 0 ? null : n + d);
        }
    }

    private boolean restock(Minecraft mc, Vec3 eye, double reach)
    {
        if (!supply.check(mc, backpack)) return false;
        double distance = Math.min(reach + 24, 64);
        for (var pos : order)
        {
            if (PrintWindow.nearestDistanceSquared(pos, eye) > distance * distance) continue;
            var section = sections.get(pos);
            if (section == null || section.demand == null) continue;
            if (section.candidates != null) applyChanges(section);
            supply.include(section.demand);
        }
        return supply.open(mc);
    }

    private void prepare(Section section)
    {
        section.loading = true;
        var projection = layout;
        var origin = section.origin;
        boolean count = Generic.PRINTER_SHULKER.getBooleanValue();
        var client = planning.capture(level, origin, false);
        planning.endCapture();
        planning.submit(() ->
        {
            var result = new PrintWindow(projection, origin).scan(client);
            var demand = count && result != null ? result.materialCounts() : null;
            return () ->
            {
                if (sections.get(origin) != section) return;
                if (result == null) sections.remove(origin);
                else
                {
                    section.demand = demand;
                    section.candidates = result.copyMissing();
                    section.loading = false;
                }
                dirty = true;
            };
        }, this::failed);
    }

    // Merge only the heads of the bounded section queues. Re-evaluate against
    // the current eye, even if the worker ranked the blocks several ticks ago.
    private Section nearest(Vec3 eye, Item held)
    {
        Section best = null;
        double distance = Double.POSITIVE_INFINITY;
        for (int i = 0; i < active.size(); ++i)
        {
            Section section = active.get(i);
            if (!section.ready()) continue;
            var head = section.targets.get(section.cursor);
            double d = head.pos().distToCenterSqr(eye);
            if (head.state().getBlock().asItem() == held) d = -1.0 / (1.0 + d);
            if (d < distance)
            {
                distance = d;
                best = section;
            }
        }
        return best;
    }

    private void prefetch(Minecraft mc, Vec3 eye, double limit)
    {
        for (int i = active.size() - 1; i >= 0; --i)
        {
            var section = active.get(i);
            if (section.loading) continue;
            if (!section.ready() || sections.get(section.origin) != section ||
                    PrintWindow.nearestDistanceSquared(section.origin, eye) > limit * limit)
            {
                section.discard();
                active.remove(i);
            }
        }
        // A pass ends only after its final batches have been consumed. Restarting
        // at index zero while the tail is ready lets nearer sections evict the
        // same edge batches on every pass, even when the player is stationary.
        if (sectionIndex >= order.size() && dirty && active.isEmpty())
        {
            sectionIndex = 0;
            dirty = false;
        }
        int submitted = 0;
        long startNs = System.nanoTime();
        for (int n = 0; sectionIndex < order.size() && n < 96 && submitted < 4; ++n)
        {
            var start = order.get(sectionIndex++);
            double distance = PrintWindow.nearestDistanceSquared(start, eye);
            if (distance > limit * limit || !level.hasChunkAt(start)) continue;
            var section = sections.computeIfAbsent(start, Section::new);
            if (section.loading || section.ready() ||
                    section.window != null && section.window.isEmpty() && section.edits.isEmpty()) continue;
            if (active.size() >= PREFETCH)
            {
                // Reserve space for newly approached sections without flushing
                // the rest of the queue every time a chunk packet arrives.
                int evict = -1;
                double worst = distance + 64;
                for (int i = 0; i < active.size(); ++i)
                {
                    var candidate = active.get(i);
                    if (candidate.loading) continue;
                    double d = PrintWindow.nearestDistanceSquared(candidate.origin, eye);
                    if (d > worst)
                    {
                        worst = d;
                        evict = i;
                    }
                }
                if (evict < 0)
                {
                    --sectionIndex;
                    break;
                }
                active.remove(evict).discard();
                dirty = true;
            }
            section.loading = true;
            active.add(section);
            schedule(mc, eye, limit, start, section);
            ++submitted;
            if (System.nanoTime() - startNs > 500_000) break;
        }
    }

    private void schedule(Minecraft mc, Vec3 eye, double reach, BlockPos start, Section section)
    {
        var axis = layerAxis;
        int low = layerMode == LayerMode.ALL ? Integer.MIN_VALUE : layerMin;
        int high = layerMode == LayerMode.ALL ? Integer.MAX_VALUE : layerMax;
        var base = section.window;
        var edits = section.edits;
        var projection = layout;
        var held = mc.player.getMainHandItem().getItem();
        boolean count = Generic.PRINTER_SHULKER.getBooleanValue();
        var client = base == null ? planning.capture(level, start, false) : null;
        planning.endCapture();
        if (base == null) edits.clear();
        var occupied = (BitSet) section.occupied.clone();
        section.occupied.clear();
        var samples = ProjectionComparisonService.takeChanges(level, start, edits);
        dirty |= !edits.isEmpty();
        planning.submit(() ->
        {
            var next = base == null ? new PrintWindow(projection, start).scan(client) : base.patch(samples, occupied);
            if (next == null) return this::invalidate;
            var demand = count ? next.materialCounts() : null;
            var ranked = next.rank(eye, reach, held, axis, low, high);
            return () ->
            {
                section.loading = false;
                if (sections.get(start) != section) return;
                section.demand = demand;
                section.window = next;
                section.targets = ranked;
                section.cursor = 0;
            };
        }, this::failed);
    }

    private void failed()
    {
        Litematica.LOGGER.error("Disabling printer after comparison failure");
        Generic.PRINTER_ENABLED.setBooleanValue(false);
        reset();
    }

    private boolean attempt(Minecraft mc, BlockPos p, BlockState expected)
    {
        var player = mc.player;
        if (!level.isInWorldBounds(p)) return false;
        // The sweep already checked the live state and layer. Ranked batches
        // can outlive their original settings and must validate them again.
        if (!unlimited && (!PlacementRule.supported(expected) ||
                !DataManager.getRenderLayerRange().isPositionWithinRange(p) ||
                layout.state(p.getX(), p.getY(), p.getZ()) != expected)) return false;
        var item = expected.getBlock().asItem();
        if (!materialTemplate.is(item)) materialTemplate = new ItemStack(item);
        var material = materialTemplate;
        var held = player.getMainHandItem();
        boolean creative = EntityUtils.isCreativeMode(player);
        var inventory = player.getInventory();
        int sourceSlot = creative ? -1 : backpack.find(material);
        if (!creative && (sourceSlot < 0 || sourceSlot >= 36))
        {
            // Some remote slot corrections do not increment the local inventory version.
            wake = Math.min(wake, unlimited ? ticks : ticks + 20);
            return false;
        }
        var hit = PlacementRule.plan(mc, p, expected, material);
        if (hit == null)
        {
            // Collision with an entity or a change of player orientation may
            // become placeable without any block change.
            wake = Math.min(wake, unlimited ? ticks : ticks + 20);
            return false;
        }
        if (!creative)
        {
            if (!backpack.select(mc, sourceSlot, material))
            {
                dirty = true;
                return false;
            }
        }
        else if (!ItemStack.isSameItemSameComponents(held, material))
        {
            InventoryUtils.setPickedItemToHand(material, mc);
            if (!ItemStack.isSameItemSameComponents(player.getMainHandItem(), material)) return false;
            mc.gameMode.handleCreativeModeItemAdd(player.getMainHandItem(), 36 + inventory.getSelectedSlot());
        }

        var prediction = (PredictionSequence) level;
        int before = waitForAck ? prediction.litematica$sequence() : 0;
        int slot = inventory.getSelectedSlot();
        int count = inventory.getItem(slot).getCount();
        mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
        if (!creative) backpack.consume(slot, count - inventory.getItem(slot).getCount());
        ++attempts;
        if (!waitForAck)
        {
            if (cooldownTicks > 0) cooldowns.put(p.asLong(), ticks + cooldownTicks);
            else if (level.getBlockState(p).isAir()) changed(level, p);
            return true;
        }
        int sequence = prediction.litematica$sequence();
        if (sequence != before)
        {
            boolean distant = !player.isWithinBlockInteractionRange(hit.getBlockPos(), 1);
            pending.put(p, new Pending(expected, sequence, ticks + 40, distant));
        }
        else backoff(p);
        return true;
    }
}
