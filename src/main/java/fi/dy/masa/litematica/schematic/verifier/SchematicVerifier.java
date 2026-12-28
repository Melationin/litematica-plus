package fi.dy.masa.litematica.schematic.verifier;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import fi.dy.masa.litematica.world.ClientSnapshot;
import fi.dy.masa.litematica.world.Projection;
import fi.dy.masa.litematica.Litematica;
import javax.annotation.Nullable;
import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.HashMultimap;
import com.google.common.collect.Lists;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.apache.commons.lang3.tuple.Pair;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;


import fi.dy.masa.malilib.gui.GuiBase;
import fi.dy.masa.malilib.gui.Message.MessageType;
import fi.dy.masa.malilib.interfaces.ICompletionListener;
import fi.dy.masa.malilib.util.position.IntBoundingBox;
import fi.dy.masa.malilib.util.StringUtils;
import fi.dy.masa.malilib.util.data.Color4f;
import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.render.infohud.IInfoHudRenderer;
import fi.dy.masa.litematica.render.infohud.InfoHud;
import fi.dy.masa.litematica.render.infohud.RenderPhase;
import fi.dy.masa.litematica.scheduler.TaskScheduler;
import fi.dy.masa.litematica.scheduler.tasks.TaskBase;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.util.*;
import fi.dy.masa.litematica.world.WorldSchematic;

public class SchematicVerifier extends TaskBase implements IInfoHudRenderer
{
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("Litematica verifier").factory());
    private static final List<SchematicVerifier> ACTIVE_VERIFIERS = new ArrayList<>();

    private ArrayListMultimap<Pair<BlockState, BlockState>, BlockPos> missingBlocksPositions = ArrayListMultimap.create();
    private ArrayListMultimap<Pair<BlockState, BlockState>, BlockPos> extraBlocksPositions = ArrayListMultimap.create();
    private ArrayListMultimap<Pair<BlockState, BlockState>, BlockPos> wrongBlocksPositions = ArrayListMultimap.create();
    private ArrayListMultimap<Pair<BlockState, BlockState>, BlockPos> wrongStatesPositions = ArrayListMultimap.create();
    private ArrayListMultimap<Pair<BlockState, BlockState>, BlockPos> diffBlocksPositions = ArrayListMultimap.create();
    private Object2IntOpenHashMap<BlockState> correctStateCounts = new Object2IntOpenHashMap<>();
    private Object2ObjectOpenHashMap<BlockPos, BlockMismatch> blockMismatches = new Object2ObjectOpenHashMap<>();
    private final HashSet<Pair<BlockState, BlockState>> ignoredMismatches = new HashSet<>();
    private CompletableFuture<List<MismatchRenderPos>> highlights;
    private boolean highlightsDirty;
    private final List<BlockMismatch> deferredIgnores = new ArrayList<>();
    private final Set<MismatchType> selectedCategories = new HashSet<>();
    private final HashMultimap<MismatchType, BlockMismatch> selectedEntries = HashMultimap.create();
    private Set<ChunkPos> requiredChunks = new LinkedHashSet<>();
    private final Set<BlockPos> recheckQueue = new LinkedHashSet<>();
    private final Minecraft mc = Minecraft.getInstance();
    private ClientLevel worldClient;
    private WorldSchematic worldSchematic;
    private SchematicPlacement schematicPlacement;
    private final List<MismatchRenderPos> mismatchPositionsForRender = new ArrayList<>();
    private final List<BlockPos> mismatchBlockPositionsForRender = new ArrayList<>();
    private SortCriteria sortCriteria = SortCriteria.NAME_EXPECTED;
    private boolean sortReverse;
    private boolean verificationStarted;
    private boolean verificationActive;
    private boolean shouldRenderInfoHud = true;
    private int totalRequiredChunks;
    private int schematicBlocks;
    private int clientBlocks;
    private int correctStatesCount;
    private BlockComparison comparison;
    private Projection source;
    private Direction.Axis rangeAxis;
    private int rangeMin, rangeMax;
    private Results collecting;
    private CompletableFuture<Set<ChunkPos>> enumeration;
    private CompletableFuture<Void> batch;
    private CompletableFuture<List<Change>> changes;
    private List<ChunkPos> submitted = List.of();
    private Iterator<Map.Entry<BlockState, Sample>> icons;
    private long lastHud;

    private record Sample(BlockPos pos, boolean schematic) {}
    private record Change(BlockPos pos, BlockState expected, BlockState actual, OverlayType type) {}
    private record Scan(ClientSnapshot snapshot, List<IntBoundingBox> boxes) {}

    /** Only the verifier thread writes these collections until publication. */
    private static final class Results
    {
        private final ArrayListMultimap<Pair<BlockState, BlockState>, BlockPos> missingBlocksPositions = ArrayListMultimap.create();
        private final ArrayListMultimap<Pair<BlockState, BlockState>, BlockPos> extraBlocksPositions = ArrayListMultimap.create();
        private final ArrayListMultimap<Pair<BlockState, BlockState>, BlockPos> wrongBlocksPositions = ArrayListMultimap.create();
        private final ArrayListMultimap<Pair<BlockState, BlockState>, BlockPos> wrongStatesPositions = ArrayListMultimap.create();
        private final ArrayListMultimap<Pair<BlockState, BlockState>, BlockPos> diffBlocksPositions = ArrayListMultimap.create();
        private final Object2IntOpenHashMap<BlockState> correctStateCounts = new Object2IntOpenHashMap<>();
        private final Object2ObjectOpenHashMap<BlockPos, BlockMismatch> blockMismatches = new Object2ObjectOpenHashMap<>();
        private final Map<BlockState, Sample> samples = new IdentityHashMap<>();
        private int expectedCount, actualCount, correctCount;

        void scan(Projection layout, BlockComparison policy, Set<Pair<BlockState, BlockState>> ignored, Scan scan)
        {
            // A coordinate covered by multiple subregions is still one block.
            BitSet visited = scan.boxes.size() > 1 ? new BitSet() : null;
            int minY = scan.boxes.stream().mapToInt(IntBoundingBox::minY).min().orElse(0);
            for (var box : scan.boxes)
                for (int y = box.minY(); y <= box.maxY(); ++y)
                    for (int z = box.minZ(); z <= box.maxZ(); ++z)
                        for (int x = box.minX(); x <= box.maxX(); ++x)
                        {
                            if (visited != null)
                            {
                                int index = (y - minY) * 256 + (z & 15) * 16 + (x & 15);
                                if (visited.get(index)) continue;
                                visited.set(index);
                            }
                            var expected = layout.state(x, y, z);
                            var actual = scan.snapshot.state(x, y, z);
                            if (!expected.isAir()) ++expectedCount;
                            if (!actual.isAir()) ++actualCount;
                            var type = policy.compare(expected, actual, false);
                            if (type == OverlayType.NONE)
                            {
                                if (expected.isAir() && !actual.isAir()) continue;
                                correctStateCounts.addTo(actual, 1);
                                if (!expected.isAir()) ++correctCount;
                                if (!actual.isAir() && !samples.containsKey(actual))
                                    samples.put(actual, new Sample(new BlockPos(x, y, z), false));
                                continue;
                            }
                            var pair = Pair.of(expected, actual);
                            if (ignored.contains(pair)) continue;
                            var pos = new BlockPos(x, y, z);
                            var mismatch = new BlockMismatch(MismatchType.valueOf(type.name()), expected, actual, 1);
                            if (blockMismatches.putIfAbsent(pos, mismatch) != null) continue;
                            switch (type)
                            {
                                case MISSING -> mismatch.insert(missingBlocksPositions, pos);
                                case EXTRA -> mismatch.insert(extraBlocksPositions, pos);
                                case WRONG_STATE -> mismatch.insert(wrongStatesPositions, pos);
                                case WRONG_BLOCK -> mismatch.insert(wrongBlocksPositions, pos);
                                case DIFF_BLOCK -> mismatch.insert(diffBlocksPositions, pos);
                            }
                            if (!expected.isAir()) samples.putIfAbsent(expected, new Sample(pos, true));
                            if (!actual.isAir()) samples.putIfAbsent(actual, new Sample(pos, false));
                        }
        }
    }


    public SchematicVerifier()
    {
        this.name = StringUtils.translate("litematica.gui.label.schematic_verifier.verifier");
    }

    public static void clearActiveVerifiers()
    {
        ACTIVE_VERIFIERS.clear();
    }

    public static void markVerifierBlockChanges(BlockPos pos)
    {
	    for (SchematicVerifier activeVerifier : ACTIVE_VERIFIERS)
	    {
		    activeVerifier.markBlockChanged(pos);
	    }
    }

    @Override
    public boolean getShouldRenderText(RenderPhase phase)
    {
        return this.shouldRenderInfoHud && phase == RenderPhase.POST &&
               Configs.InfoOverlays.VERIFIER_OVERLAY_ENABLED.getBooleanValue();
    }

    public void toggleShouldRenderInfoHUD()
    {
        this.shouldRenderInfoHud = ! this.shouldRenderInfoHud;
    }

    public boolean isActive()
    {
        return this.verificationActive;
    }

    public boolean isPaused()
    {
        return this.verificationStarted && this.verificationActive == false && this.finished == false;
    }

    public boolean isFinished()
    {
        return this.finished;
    }

    public int getTotalChunks()
    {
        return this.totalRequiredChunks;
    }

    public int getUnseenChunks()
    {
        return this.requiredChunks.size();
    }

    public int getSchematicTotalBlocks()
    {
        return this.schematicBlocks;
    }

    public int getRealWorldTotalBlocks()
    {
        return this.clientBlocks;
    }

    public int getMissingBlocks()
    {
        return this.missingBlocksPositions.size();
    }

    public int getExtraBlocks()
    {
        return this.extraBlocksPositions.size();
    }

    public int getMismatchedBlocks()
    {
        return this.wrongBlocksPositions.size();
    }

    public int getMismatchedStates()
    {
        return this.wrongStatesPositions.size();
    }

    public int getDiffBlocks()
    {
        return this.diffBlocksPositions.size();
    }

    public int getCorrectStatesCount()
    {
        return this.correctStatesCount;
    }

    public int getTotalErrors()
    {
        return this.getMismatchedBlocks() +
                this.getMismatchedStates() +
                this.getExtraBlocks() +
                this.getMissingBlocks() +
                this.getDiffBlocks();
    }

    public SortCriteria getSortCriteria()
    {
        return this.sortCriteria;
    }

    public boolean getSortInReverse()
    {
        return this.sortReverse;
    }

    public void setSortCriteria(SortCriteria criteria)
    {
        if (this.sortCriteria == criteria)
        {
            this.sortReverse = ! this.sortReverse;
        }
        else
        {
            this.sortCriteria = criteria;
            this.sortReverse = criteria != SortCriteria.COUNT;
        }
    }

    public void toggleMismatchCategorySelected(MismatchType type)
    {
        if (type == MismatchType.CORRECT_STATE)
        {
            return;
        }

        if (this.selectedCategories.contains(type))
        {
            this.selectedCategories.remove(type);
        }
        else
        {
            this.selectedCategories.add(type);

            // Remove any existing selected individual entries within this category
            this.removeSelectedEntriesOfType(type);
        }

        this.updateMismatchOverlays();
    }

    public void toggleMismatchEntrySelected(BlockMismatch mismatch)
    {
        MismatchType type = mismatch.mismatchType;

        if (this.selectedEntries.containsValue(mismatch))
        {
            this.selectedEntries.remove(type, mismatch);
        }
        else
        {
            this.selectedCategories.remove(type);
            this.selectedEntries.put(type, mismatch);
        }

        this.updateMismatchOverlays();
    }

    private void removeSelectedEntriesOfType(MismatchType type)
    {
        this.selectedEntries.removeAll(type);
    }

    public boolean isMismatchCategorySelected(MismatchType type)
    {
        return this.selectedCategories.contains(type);
    }

    public boolean isMismatchEntrySelected(BlockMismatch mismatch)
    {
        return this.selectedEntries.containsValue(mismatch);
    }

    private void clearActiveMismatchRenderPositions()
    {
        this.mismatchPositionsForRender.clear();
        this.mismatchBlockPositionsForRender.clear();
        this.infoHudLines.clear();
    }

    public List<MismatchRenderPos> getSelectedMismatchPositionsForRender()
    {
        return this.mismatchPositionsForRender;
    }

    public List<BlockPos> getSelectedMismatchBlockPositionsForRender()
    {
        return this.mismatchBlockPositionsForRender;
    }

    @Override
    public boolean shouldRemove()
    {
        return this.canExecute() == false;
    }

    @Override
    public boolean execute(ProfilerFiller profiler)
    {
        try
        {
            if (this.verificationActive) verifyChunks();
            if (this.finished)
            {
                pollHighlights();
                if (highlights == null) checkChangedPositions();
            }
        }
        catch (java.util.concurrent.CompletionException failure)
        {
            Litematica.LOGGER.error("Asynchronous verification failed", failure);
            reset();
        }
        return false;
    }

    @Override
    public void stop()
    {
        // Don't call notifyListeners
    }

    public void startVerification(ClientLevel worldClient, WorldSchematic worldSchematic,
            SchematicPlacement schematicPlacement, ICompletionListener completionListener)
    {
        this.reset();

        this.worldClient = worldClient;
        this.worldSchematic = worldSchematic;
        this.schematicPlacement = schematicPlacement;
        this.comparison = BlockComparison.capture();
        this.source = worldSchematic.projection();
        if (source == null) return;
        this.collecting = new Results();
        var range = DataManager.getRenderLayerRange();
        rangeAxis = range.getAxis();
        boolean limited = schematicPlacement.getSchematicVerifierType() == BlockInfoListType.RENDER_LAYERS &&
                range.getLayerMode() != fi.dy.masa.malilib.util.LayerMode.ALL;
        rangeMin = limited ? range.getMinLayerBoundary() : Integer.MIN_VALUE;
        rangeMax = limited ? range.getMaxLayerBoundary() : Integer.MAX_VALUE;
        this.setCompletionListener(completionListener);
        this.verificationStarted = true;
        var regions = source.regions();
        enumeration = CompletableFuture.supplyAsync(() ->
        {
            Set<ChunkPos> chunks = new LinkedHashSet<>();
            for (var region : regions)
            {
                if (region.placement() != schematicPlacement) continue;
                for (int x = region.min().getX() >> 4; x <= region.max().getX() >> 4; ++x)
                    for (int z = region.min().getZ() >> 4; z <= region.max().getZ() >> 4; ++z)
                        chunks.add(new ChunkPos(x, z));
            }
            return chunks;
        }, WORKER);
        TaskScheduler.getInstanceClient().scheduleTask(this, 1);
        InfoHud.getInstance().addInfoHudRenderer(this, true);
        ACTIVE_VERIFIERS.add(this);

        this.verificationActive = true;

        this.updateRequiredChunksStringList();
    }

    public void resume()
    {
        if (this.verificationStarted)
        {
            this.verificationActive = true;
            this.updateRequiredChunksStringList();
        }
    }

    public void stopVerification()
    {
        this.verificationActive = false;
    }

    public void reset()
    {
        this.stopVerification();
        this.clearReferences();
        this.clearData();
    }

    private void clearReferences()
    {
        this.worldClient = null;
        this.worldSchematic = null;
        this.schematicPlacement = null;
    }

    private void clearData()
    {
        this.verificationActive = false;
        this.verificationStarted = false;
        this.finished = false;
        this.totalRequiredChunks = 0;
        this.correctStatesCount = 0;
        this.schematicBlocks = 0;
        this.clientBlocks = 0;
        this.requiredChunks = new LinkedHashSet<>();
        this.recheckQueue.clear();
        if (enumeration != null) enumeration.cancel(false);
        if (batch != null) batch.cancel(false);
        if (changes != null) changes.cancel(false);
        if (highlights != null) highlights.cancel(false);
        highlights = null;
        highlightsDirty = false;
        deferredIgnores.clear();
        enumeration = null;
        batch = null;
        changes = null;
        collecting = null;
        icons = null;
        source = null;
        submitted = List.of();
        this.missingBlocksPositions = ArrayListMultimap.create();
        this.diffBlocksPositions = ArrayListMultimap.create();
        this.extraBlocksPositions = ArrayListMultimap.create();
        this.wrongBlocksPositions = ArrayListMultimap.create();
        this.wrongStatesPositions = ArrayListMultimap.create();
        this.blockMismatches = new Object2ObjectOpenHashMap<>();
        this.correctStateCounts = new Object2IntOpenHashMap<>();
        this.selectedCategories.clear();
        this.selectedEntries.clear();
        this.mismatchBlockPositionsForRender.clear();
        this.mismatchPositionsForRender.clear();

        ACTIVE_VERIFIERS.remove(this);
        TaskScheduler.getInstanceClient().removeTask(this);

        InfoHud.getInstance().removeInfoHudRenderer(this, false);
        this.clearActiveMismatchRenderPositions();
    }

    public void markBlockChanged(BlockPos pos)
    {
        if (source == null || (!finished && !verificationStarted)) return;
        int value = rangeAxis.choose(pos.getX(), pos.getY(), pos.getZ());
        if (value < rangeMin || value > rangeMax) return;
        for (var region : source.regions())
        {
            if (region.placement() == schematicPlacement && region.contains(pos.getX(), pos.getY(), pos.getZ()))
            {
                recheckQueue.add(pos.immutable());
                break;
            }
        }
    }

    private void checkChangedPositions()
    {
        if (changes != null)
        {
            if (!changes.isDone()) return;
            for (Change change : changes.getNow(List.of()))
            {
                BlockPos pos = change.pos;
                var old = blockMismatches.remove(pos);
                if (old != null)
                {
                    var group = getMapForMismatchType(old.mismatchType).get(Pair.of(old.stateExpected, old.stateFound));
                    var last = group.removeLast();
                    if (old.slot < group.size())
                    {
                        group.set(old.slot, last);
                        blockMismatches.get(last).slot = old.slot;
                    }
                }
                else
                {
                    if (change.type == OverlayType.NONE) continue;
                    if (!change.expected.isAir()) --correctStatesCount;
                    if (correctStateCounts.addTo(change.expected, -1) <= 1) correctStateCounts.removeInt(change.expected);
                }
                var previous = old == null ? change.expected : old.stateFound;
                if (previous.isAir() != change.actual.isAir()) clientBlocks += change.actual.isAir() ? -1 : 1;
                var pair = Pair.of(change.expected, change.actual);
                if (change.type == OverlayType.NONE)
                {
                    if (!change.expected.isAir()) ++correctStatesCount;
                    correctStateCounts.addTo(change.actual, 1);
                }
                else if (!ignoredMismatches.contains(pair))
                {
                    var type = MismatchType.valueOf(change.type.name());
                    var mismatch = new BlockMismatch(type, change.expected, change.actual, 1);
                    blockMismatches.put(pos, mismatch);
                    mismatch.insert(getMapForMismatchType(type), pos);
                    ItemUtils.setItemForBlock(worldClient, pos, change.actual);
                }
            }
            changes = null;
            if (recheckQueue.isEmpty()) updateMismatchOverlays();
        }
        if (recheckQueue.isEmpty()) return;
        var work = new ArrayList<Change>();
        var iter = recheckQueue.iterator();
        var unloaded = new ArrayList<BlockPos>();
        int attempts = 0;
        while (iter.hasNext() && attempts++ < 64)
        {
            BlockPos pos = iter.next();
            iter.remove();
            if (!worldClient.hasChunkAt(pos)) { unloaded.add(pos); continue; }
            work.add(new Change(pos, source.state(pos.getX(), pos.getY(), pos.getZ()), worldClient.getBlockState(pos), null));
        }
        recheckQueue.addAll(unloaded);
        var policy = comparison;
        if (!work.isEmpty()) changes = CompletableFuture.supplyAsync(() -> work.stream()
                .map(c -> new Change(c.pos, c.expected, c.actual, policy.compare(c.expected, c.actual, false))).toList(), WORKER);
    }

    private ArrayListMultimap<Pair<BlockState, BlockState>, BlockPos> getMapForMismatchType(MismatchType mismatchType)
    {
        return switch (mismatchType)
        {
            case MISSING -> this.missingBlocksPositions;
            case EXTRA -> this.extraBlocksPositions;
            case WRONG_BLOCK -> this.wrongBlocksPositions;
            case WRONG_STATE -> this.wrongStatesPositions;
            case DIFF_BLOCK -> this.diffBlocksPositions;
            default -> null;
        };
    }

    private void verifyChunks()
    {
        if (worldSchematic.projection() != source || mc.level != worldClient)
        {
            reset();
            return;
        }
        if (enumeration != null)
        {
            if (!enumeration.isDone()) return;
            requiredChunks = enumeration.getNow(Set.of());
            totalRequiredChunks = requiredChunks.size();
            enumeration = null;
        }
        if (batch != null)
        {
            if (!batch.isDone()) return;
            batch.getNow(null);
            batch = null;
            for (var pos : submitted) requiredChunks.remove(pos);
            submitted = List.of();
        }

        long deadline = System.nanoTime() + 600_000;
        if (requiredChunks.isEmpty())
        {
            // Item picking can call modded world code. Resolve once per state, under a tick budget.
            if (icons == null) icons = collecting.samples.entrySet().iterator();
            while (icons.hasNext())
            {
                var entry = icons.next();
                var sample = entry.getValue();
                ItemUtils.setItemForBlock(sample.schematic ? worldSchematic : worldClient, sample.pos, entry.getKey());
                if (System.nanoTime() >= deadline) return;
            }
            missingBlocksPositions = collecting.missingBlocksPositions;
            extraBlocksPositions = collecting.extraBlocksPositions;
            wrongBlocksPositions = collecting.wrongBlocksPositions;
            wrongStatesPositions = collecting.wrongStatesPositions;
            diffBlocksPositions = collecting.diffBlocksPositions;
            blockMismatches = collecting.blockMismatches;
            correctStateCounts = collecting.correctStateCounts;
            correctStatesCount = collecting.correctCount;
            schematicBlocks = collecting.expectedCount;
            clientBlocks = collecting.actualCount;
            collecting = null;
            icons = null;
            verificationActive = verificationStarted = false;
            finished = true;
            updateRequiredChunksStringList();
            notifyListener();
            return;
        }

        List<Scan> scans = new ArrayList<>();
        List<ChunkPos> selected = new ArrayList<>();
        List<ChunkPos> deferred = new ArrayList<>();
        Iterator<ChunkPos> iter = requiredChunks.iterator();
        while (iter.hasNext() && selected.size() < 4 && deferred.size() < 64 && System.nanoTime() < deadline)
        {
            ChunkPos pos = iter.next();
            boolean ready = true;
            for (int x = pos.x() - 1; x <= pos.x() + 1 && ready; ++x)
                for (int z = pos.z() - 1; z <= pos.z() + 1; ++z)
                    if (!WorldUtils.isClientChunkLoaded(worldClient, x, z)) { ready = false; break; }
            if (!ready)
            {
                iter.remove();
                deferred.add(pos);
                continue;
            }
            selected.add(pos);
            List<IntBoundingBox> boxes = new ArrayList<>();
            int bottom = worldSchematic.getMaxY(), top = worldSchematic.getMinY() - 1;
            for (var region : source.regions())
            {
                if (region.placement() != schematicPlacement || !region.touches(pos.x(), pos.z())) continue;
                IntBoundingBox box = region.clip(pos.x(), pos.z());
                int lo = rangeAxis.choose(box.minX(), box.minY(), box.minZ());
                int hi = rangeAxis.choose(box.maxX(), box.maxY(), box.maxZ());
                if (hi < rangeMin || lo > rangeMax) continue;
                if (lo < rangeMin || hi > rangeMax)
                {
                    int a = Math.max(rangeMin, lo), b = Math.min(rangeMax, hi);
                    box = switch (rangeAxis)
                    {
                        case X -> new IntBoundingBox(a, box.minY(), box.minZ(), b, box.maxY(), box.maxZ());
                        case Y -> new IntBoundingBox(box.minX(), a, box.minZ(), box.maxX(), b, box.maxZ());
                        case Z -> new IntBoundingBox(box.minX(), box.minY(), a, box.maxX(), box.maxY(), b);
                    };
                }
                int low = Math.max(box.minY(), worldSchematic.getMinY());
                int high = Math.min(box.maxY(), worldSchematic.getMaxY() - 1);
                if (low > high) continue;
                bottom = Math.min(bottom, low);
                top = Math.max(top, high);
                boxes.add(new IntBoundingBox(box.minX(), low, box.minZ(), box.maxX(), high, box.maxZ()));
            }
            if (!boxes.isEmpty()) scans.add(new Scan(new ClientSnapshot(worldClient, pos.getMinBlockX(), bottom,
                    pos.getMinBlockZ(), pos.getMaxBlockX(), top, pos.getMaxBlockZ()), boxes));
        }
        requiredChunks.addAll(deferred);
        if (!selected.isEmpty())
        {
            submitted = selected;
            var target = collecting;
            var policy = comparison;
            var layout = source;
            var ignored = Set.copyOf(ignoredMismatches);
            batch = CompletableFuture.runAsync(() ->
            {
                for (var scan : scans) target.scan(layout, policy, ignored, scan);
            }, WORKER);
        }
        if (System.nanoTime() - lastHud > 500_000_000L)
        {
            updateRequiredChunksStringList();
            lastHud = System.nanoTime();
        }
    }

    public void ignoreStateMismatch(BlockMismatch mismatch)
    {
        this.ignoreStateMismatch(mismatch, true);
    }

    private void ignoreStateMismatch(BlockMismatch mismatch, boolean updateOverlay)
    {
        if (highlights != null)
        {
            deferredIgnores.add(mismatch);
            highlightsDirty = true;
            return;
        }
        Pair<BlockState, BlockState> ignore = Pair.of(mismatch.stateExpected, mismatch.stateFound);

        if (this.ignoredMismatches.contains(ignore) == false)
        {
            this.ignoredMismatches.add(ignore);
            this.getMapForMismatchType(mismatch.mismatchType).removeAll(ignore);
            this.blockMismatches.entrySet().removeIf(entry -> entry.getValue().equals(mismatch));
        }

        if (updateOverlay)
        {
            this.updateMismatchOverlays();
        }
    }

    public void addIgnoredStateMismatches(Collection<BlockMismatch> ignore)
    {
        for (BlockMismatch mismatch : ignore)
        {
            this.ignoreStateMismatch(mismatch, false);
        }

        this.updateMismatchOverlays();
    }

    public void resetIgnoredStateMismatches()
    {
        this.ignoredMismatches.clear();
    }

    public Set<Pair<BlockState, BlockState>> getIgnoredMismatches()
    {
        return this.ignoredMismatches;
    }

    public Object2IntOpenHashMap<BlockState> getCorrectStates()
    {
        return this.correctStateCounts;
    }

    @Nullable
    public BlockMismatch getMismatchForPosition(BlockPos pos)
    {
        return this.blockMismatches.get(pos);
    }

    public List<BlockMismatch> getMismatchOverviewFor(MismatchType type)
    {
        List<BlockMismatch> list = new ArrayList<>();

        if (type == MismatchType.ALL)
        {
            return this.getMismatchOverviewCombined();
        }
        else
        {
            this.addCountFor(type, this.getMapForMismatchType(type), list);
        }

        return list;
    }

    public List<BlockMismatch> getMismatchOverviewCombined()
    {
        List<BlockMismatch> list = new ArrayList<>();

        this.addCountFor(MismatchType.MISSING, this.missingBlocksPositions, list);
        this.addCountFor(MismatchType.EXTRA, this.extraBlocksPositions, list);
        this.addCountFor(MismatchType.WRONG_BLOCK, this.wrongBlocksPositions, list);
        this.addCountFor(MismatchType.WRONG_STATE, this.wrongStatesPositions, list);
        this.addCountFor(MismatchType.DIFF_BLOCK, this.diffBlocksPositions, list);

        Collections.sort(list);

        return list;
    }

    private void addCountFor(MismatchType mismatchType, ArrayListMultimap<Pair<BlockState, BlockState>, BlockPos> map, List<BlockMismatch> list)
    {
        for (Pair<BlockState, BlockState> pair : map.keySet())
        {
            list.add(new BlockMismatch(mismatchType, pair.getLeft(), pair.getRight(), map.get(pair).size()));
        }
    }

    public List<Pair<BlockState, BlockState>> getIgnoredStateMismatchPairs(GuiBase gui)
    {
        List<Pair<BlockState, BlockState>> list = Lists.newArrayList(this.ignoredMismatches);

        try
        {
            list.sort((o1, o2) -> {
                String name1 = BuiltInRegistries.BLOCK.getKey(o1.getLeft().getBlock()).toString();
                String name2 = BuiltInRegistries.BLOCK.getKey(o2.getLeft().getBlock()).toString();

                int val = name1.compareTo(name2);

                if (val < 0)
                {
                    return -1;
                }
                else if (val > 0)
                {
                    return 1;
                }
                else
                {
                    name1 = BuiltInRegistries.BLOCK.getKey(o1.getRight().getBlock()).toString();
                    name2 = BuiltInRegistries.BLOCK.getKey(o2.getRight().getBlock()).toString();

                    return name1.compareTo(name2);
                }
            });
        }
        catch (Exception e)
        {
            gui.addMessage(MessageType.ERROR, "litematica.error.generic.failed_to_sort_list_of_ignored_states");
        }

        return list;
    }

    private void updateMismatchOverlays()
    {
        highlightsDirty = true;
    }

    // The main thread defers mutations while the worker borrows this result map.
    // Selection is copied, the (possibly million-entry) result map is not.
    private void pollHighlights()
    {
        if (highlights != null)
        {
            if (!highlights.isDone()) return;
            var nearest = highlights.getNow(List.of());
            highlights = null;
            for (var mismatch : deferredIgnores) ignoreStateMismatch(mismatch, false);
            deferredIgnores.clear();
            if (!highlightsDirty)
            {
                mismatchPositionsForRender.clear();
                mismatchBlockPositionsForRender.clear();
                mismatchPositionsForRender.addAll(nearest);
                for (var entry : nearest) mismatchBlockPositionsForRender.add(entry.pos);
                updateMismatchPositionStringList(selectedCategories.size() == 1 && selectedEntries.isEmpty()
                        ? selectedCategories.iterator().next() : null, nearest);
            }
        }
        if (!highlightsDirty || mc.player == null) return;
        highlightsDirty = false;
        if (selectedCategories.isEmpty() && selectedEntries.isEmpty())
        {
            clearActiveMismatchRenderPositions();
            return;
        }
        var categories = Set.copyOf(selectedCategories);
        var entries = Set.copyOf(selectedEntries.values());
        var results = blockMismatches;
        var center = mc.player.blockPosition().immutable();
        int limit = Configs.InfoOverlays.VERIFIER_ERROR_HIGHLIGHT_MAX_POSITIONS.getIntegerValue();
        highlights = CompletableFuture.supplyAsync(() ->
        {
            if (limit <= 0) return List.of();
            var order = new RenderPosComparator(center, true);
            var nearest = new PriorityQueue<MismatchRenderPos>(order.reversed());
            for (var entry : results.object2ObjectEntrySet())
            {
                var mismatch = entry.getValue();
                if (!categories.contains(mismatch.mismatchType) && !entries.contains(mismatch)) continue;
                var pos = entry.getKey();
                if (nearest.size() >= limit && center.distSqr(pos) >= center.distSqr(nearest.peek().pos)) continue;
                if (nearest.size() >= limit) nearest.poll();
                nearest.offer(new MismatchRenderPos(mismatch.mismatchType, pos));
            }
            var sorted = new ArrayList<>(nearest);
            sorted.sort(order);
            return sorted;
        }, WORKER);
    }

    private void updateMismatchPositionStringList(@Nullable MismatchType mismatchType, List<MismatchRenderPos> positionList)
    {
        this.infoHudLines.clear();

        if (positionList.isEmpty() == false)
        {
            String rst = GuiBase.TXT_RST;

            if (mismatchType != null)
            {
                this.infoHudLines.add(String.format("%s%s%s", mismatchType.getFormattingCode(), mismatchType.getDisplayname(), rst));
            }
            else
            {
                String title = StringUtils.translate("litematica.gui.title.schematic_verifier_errors");
                this.infoHudLines.add(String.format("%s%s%s", GuiBase.TXT_BOLD, title, rst));
            }

            final int count = Math.min(positionList.size(), Configs.InfoOverlays.INFO_HUD_MAX_LINES.getIntegerValue());

            for (int i = 0; i < count; ++i)
            {
                MismatchRenderPos entry = positionList.get(i);
                BlockPos pos = entry.pos;
                String pre = entry.type.getColorCode();

                if (Configs.Generic.OBFUSCATE_COORDINATES.getBooleanValue())
                {
                    this.infoHudLines.add(String.format("%sx: ???, y: ???, z: ???%s", pre, rst));
                }
                else
                {
                    this.infoHudLines.add(String.format("%sx: %5d, y: %3d, z: %5d%s", pre, pos.getX(), pos.getY(), pos.getZ(), rst));
                }
            }
        }
    }

    public void updateRequiredChunksStringList()
    {
        if (requiredChunks.size() <= 128) updateInfoHudLinesPendingChunks(requiredChunks);
        else
        {
            infoHudLines.clear();
            infoHudLines.add(StringUtils.translate("litematica.gui.label.task.title.remaining_chunks", getDisplayName(), requiredChunks.size()));
        }
    }

    /**
     * Prepares/caches the strings, and returns a provider for the data.<br>
     * <b>NOTE:</b> This is actually the instance of this class, there are no separate providers for different data types atm!
     */
    /*
    public IInfoHudRenderer getClosestMismatchedPositionListProviderFor(MismatchType type)
    {
        return this;
    }
    */

    public static class BlockMismatch implements Comparable<BlockMismatch>
    {
        public final MismatchType mismatchType;
        public final BlockState stateExpected;
        public final BlockState stateFound;
        public final int count;
        public BlockState stateExpected() { return stateExpected; }
        public BlockState stateFound() { return stateFound; }
        public int count() { return count; }
        public MismatchType mismatchType() { return mismatchType; }
        private int slot;

        private void insert(ArrayListMultimap<Pair<BlockState, BlockState>, BlockPos> map, BlockPos pos)
        {
            var key = Pair.of(stateExpected, stateFound);
            slot = map.get(key).size();
            map.put(key, pos);
        }

        public BlockMismatch(MismatchType mismatchType, BlockState stateExpected, BlockState stateFound, int count)
        {
            this.mismatchType = mismatchType;
            this.stateExpected = stateExpected;
            this.stateFound = stateFound;
            this.count = count;
        }

        @Override
        public int compareTo(BlockMismatch other)
        {
            return this.count > other.count ? -1 : (this.count < other.count ? 1 : 0);
        }

        @Override
        public int hashCode()
        {
            final int prime = 31;
            int result = 1;
            result = prime * result + ((mismatchType == null) ? 0 : mismatchType.hashCode());
            result = prime * result + ((stateExpected == null) ? 0 : stateExpected.hashCode());
            result = prime * result + ((stateFound == null) ? 0 : stateFound.hashCode());
            return result;
        }

        @Override
        public boolean equals(Object obj)
        {
            if (this == obj)
                return true;
            if (obj == null)
                return false;
            if (getClass() != obj.getClass())
                return false;
            BlockMismatch other = (BlockMismatch) obj;
            if (mismatchType != other.mismatchType)
                return false;
            if (stateExpected == null)
            {
                if (other.stateExpected != null)
                    return false;
            }
            else if (stateExpected != other.stateExpected)
                return false;
            if (stateFound == null)
            {
                if (other.stateFound != null)
                    return false;
            }
            else if (stateFound != other.stateFound)
                return false;
            return true;
        }
    }

    public static class MismatchRenderPos
    {
        public MismatchType type() { return type; }
        public BlockPos pos() { return pos; }
        public final MismatchType type;
        public final BlockPos pos;

        public MismatchRenderPos(MismatchType type, BlockPos pos)
        {
            this.type = type;
            this.pos = pos;
        }
    }

    private static class RenderPosComparator implements Comparator<MismatchRenderPos>
    {
        private final BlockPos posReference;
        private final boolean closestFirst;

        public RenderPosComparator(BlockPos posReference, boolean closestFirst)
        {
            this.posReference = posReference;
            this.closestFirst = closestFirst;
        }

        @Override
        public int compare(MismatchRenderPos pos1, MismatchRenderPos pos2)
        {
            double dist1 = pos1.pos.distSqr(this.posReference);
            double dist2 = pos2.pos.distSqr(this.posReference);

            if (dist1 == dist2)
            {
                return 0;
            }

            return dist1 < dist2 == this.closestFirst ? -1 : 1;
        }
    }

    public enum MismatchType
    {
        ALL             (0xFF0000, "litematica.gui.label.schematic_verifier_display_type.all", GuiBase.TXT_WHITE),
        MISSING         (0x00FFFF, "litematica.gui.label.schematic_verifier_display_type.missing", GuiBase.TXT_AQUA),
        EXTRA           (0xFF00CF, "litematica.gui.label.schematic_verifier_display_type.extra", GuiBase.TXT_LIGHT_PURPLE),
        WRONG_BLOCK     (0xFF0000, "litematica.gui.label.schematic_verifier_display_type.wrong_blocks", GuiBase.TXT_RED),
        WRONG_STATE     (0xFFAF00, "litematica.gui.label.schematic_verifier_display_type.wrong_state", GuiBase.TXT_GOLD),
        CORRECT_STATE   (0x11FF11, "litematica.gui.label.schematic_verifier_display_type.correct_state", GuiBase.TXT_GREEN),
        DIFF_BLOCK      (0xFAF000, "litematica.gui.label.schematic_verifier_display_type.diff_blocks", GuiBase.TXT_YELLOW);

        private final String unlocName;
        private final String colorCode;
        private final Color4f color;

        MismatchType(int color, String unlocName, String colorCode)
        {
            this.color = Color4f.fromColor(color, 1f);
            this.unlocName = unlocName;
            this.colorCode = colorCode;
        }

        public Color4f getColor()
        {
            return this.color;
        }

        public String getDisplayname()
        {
            return StringUtils.translate(this.unlocName);
        }

        public String getColorCode()
        {
            return this.colorCode;
        }

        public String getFormattingCode()
        {
            return this.colorCode + GuiBase.TXT_BOLD;
        }
    }

    public enum SortCriteria
    {
        NAME_EXPECTED,
        NAME_FOUND,
        COUNT;
    }
}
