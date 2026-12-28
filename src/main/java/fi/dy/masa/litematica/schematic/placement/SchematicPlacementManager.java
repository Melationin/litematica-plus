package fi.dy.masa.litematica.schematic.placement;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import javax.annotation.Nullable;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import fi.dy.masa.malilib.config.options.ConfigHotkey;
import fi.dy.masa.malilib.gui.GuiBase;
import fi.dy.masa.malilib.gui.GuiConfirmAction;
import fi.dy.masa.malilib.gui.Message.MessageType;
import fi.dy.masa.malilib.interfaces.IConfirmationListener;
import fi.dy.masa.malilib.network.PacketSplitter;
import fi.dy.masa.malilib.util.InfoUtils;
import fi.dy.masa.malilib.util.LayerMode;
import fi.dy.masa.malilib.util.StringUtils;
import fi.dy.masa.malilib.util.data.json.JsonUtils;
import fi.dy.masa.malilib.util.data.tag.CompoundData;
import fi.dy.masa.malilib.util.position.IntBoundingBox;
import fi.dy.masa.malilib.util.position.LayerRange;
import fi.dy.masa.litematica.Litematica;
import fi.dy.masa.litematica.command.PmCommand;
import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.config.Hotkeys;
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.data.EntityDataManager;
import fi.dy.masa.litematica.data.SchematicHolder;
import fi.dy.masa.litematica.network.ServuxLitematicaHandler;
import fi.dy.masa.litematica.network.ServuxLitematicaPacket;
import fi.dy.masa.litematica.render.OverlayRenderer;
import fi.dy.masa.litematica.scheduler.TaskScheduler;
import fi.dy.masa.litematica.scheduler.info_hud.InfoHudSync;
import fi.dy.masa.litematica.scheduler.tasks.TaskPasteSchematicPerChunkBase;
import fi.dy.masa.litematica.scheduler.tasks.TaskPasteSchematicPerChunkCommand;
import fi.dy.masa.litematica.scheduler.tasks.TaskPasteSchematicPerChunkDirect;
import fi.dy.masa.litematica.scheduler.tasks.TaskPasteSchematicSetblockToMcfunction;
import fi.dy.masa.litematica.schematic.LitematicaSchematic;
import fi.dy.masa.litematica.util.EntityUtils;
import fi.dy.masa.litematica.util.FileType;
import fi.dy.masa.litematica.util.PositionUtils;
import fi.dy.masa.litematica.util.PositionUtils.ChunkPosDistanceComparator;
import fi.dy.masa.litematica.util.RayTraceUtils;
import fi.dy.masa.litematica.util.RayTraceUtils.RayTraceWrapper;
import fi.dy.masa.litematica.util.RayTraceUtils.RayTraceWrapper.HitType;
import fi.dy.masa.litematica.util.WorldUtils;
import fi.dy.masa.litematica.world.ChunkSchematic;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;
import fi.dy.masa.litematica.world.Projection;

public class SchematicPlacementManager
{
    protected final CopyOnWriteArrayList<SchematicPlacement> schematicPlacements;
    protected final Supplier<WorldSchematic> worldSupplier;
    private volatile Projection projection = Projection.EMPTY;
    private int visibleCount;
    // Keep the original JSON until registration succeeds. A second dimension
    // change must save even the placements still waiting for their file.
    private final Deque<JsonObject> restores = new ArrayDeque<>();
    private final List<JsonObject> failedRestores = new ArrayList<>();
    @Nullable private JsonObject selectedRestore;
    @Nullable private CompletableFuture<LitematicaSchematic> reading;
    private boolean restoring;

    public SchematicPlacementManager()
    {
        this(SchematicWorldHandler::getSchematicWorld);
    }

    protected SchematicPlacementManager(Supplier<WorldSchematic> worldSupplier)
    {
        this.schematicPlacements = new CopyOnWriteArrayList<>();
        this.worldSupplier = worldSupplier;
    }

    @Nullable
    private SchematicPlacement selectedPlacement;

    private void publish()
    {
        projection = Projection.capture(schematicPlacements);
        WorldSchematic world = worldSupplier.get();
        if (world != null) world.setProjection(projection);
    }

    public void setVisibleSubChunksNeedsUpdate()
    {
        WorldSchematic world = worldSupplier.get();
        if (world != null) world.invalidateVisibility();
    }

    public boolean canHandleChunk(ClientLevel clientWorld, int chunkX, int chunkZ)
    {
        return Configs.Generic.LOAD_ENTIRE_SCHEMATICS.getBooleanValue() ||
               WorldUtils.isClientChunkLoaded(clientWorld, chunkX, chunkZ);
    }

    public void onWorldJoin() { publish(); }

    public void onClientTick(Minecraft mc)
    {
        WorldSchematic world = worldSupplier.get();
        if (world == null || mc.level == null) return;
        if (!restores.isEmpty()) restoreNext(mc);
        if (world.projection() == null || projection.replace() != Configs.Generic.PLACEMENT_REPLACE_BEHAVIOR.getOptionListValue())
            publish();
        world.tickProjectionEntities();
    }

    protected void schedulePendingTaskForNextTick(PlacementManagerTask task)
    {
        markChunkForRebuild(task.cx(), task.cz());
    }

    public void onToggleMainRendering(boolean toggle) { setVisibleSubChunksNeedsUpdate(); }

    public void onClientChunkLoad(int x, int z)
    {
        WorldSchematic world = worldSupplier.get();
        if (world != null && projection.touches(x, z)) world.scheduleChunkRenders(x, z);
    }

    public void onClientChunkUnload(int x, int z) { onClientChunkLoad(x, z); }

    public boolean checkIfChunkShouldRender(ChunkPos pos) { return checkIfChunkShouldRender(pos.x(), pos.z()); }

    public boolean checkIfChunkShouldRender(int x, int z)
    {
        if (Configs.Visuals.ENABLE_RENDERING.getBooleanValue())
            for (var r : projection.regions()) if (r.visible() && r.touches(x, z)) return true;
        return false;
    }

    public int getLastVisibleChunksCount() { return visibleCount; }

    public List<ChunkPos> getAndUpdateVisibleChunks(ChunkPos viewChunk)
    {
        WorldSchematic world = worldSupplier.get();
        if (world == null) return List.of();
        List<ChunkPos> result = new ArrayList<>(world.getChunkSource().getLoadedNonEmptyChunkPosSet());
        result.removeIf(pos -> !checkIfChunkShouldRender(pos));
        result.sort(new ChunkPosDistanceComparator(viewChunk));
        visibleCount = result.size();
        return result;
    }

    public List<SchematicPlacement> getAllSchematicsPlacements() { return schematicPlacements; }

    protected List<SchematicPlacement> getAllSchematicsTouchingChunk(ChunkPos pos)
    {
        return projection.regions().stream().filter(r -> r.touches(pos.x(), pos.z()))
                .map(Projection.Region::placement).distinct().toList();
    }

    public List<PlacementPart> getPlacementPartsInChunk(int x, int z)
    {
        List<PlacementPart> parts = new ArrayList<>();
        for (var r : projection.regions())
            if (r.visible() && r.touches(x, z))
                parts.add(new PlacementPart(r.placement(), r.name(), r.clip(x, z)));
        return parts;
    }

    public List<PlacementPart> getAllPlacementsTouchingChunk(BlockPos pos)
    {
        return getPlacementPartsInChunk(pos.getX() >> 4, pos.getZ() >> 4);
    }

    public int getPlacementPartsInChunkCount(int x, int z) { return getPlacementPartsInChunk(x, z).size(); }

    public int getTouchedChunksCount()
    {
        WorldSchematic world = worldSupplier.get();
        return world == null ? 0 : world.getChunkSource().getLoadedChunksCount();
    }

    public void addSchematicPlacement(SchematicPlacement placement, boolean printMessages)
    {
        if (this.schematicPlacements.contains(placement) == false)
        {
            this.schematicPlacements.add(placement);
            this.addTouchedChunksFor(placement);
            ((SchematicPlacementEventHandler) SchematicPlacementEventHandler.getInstance()).onPlacementAdded(placement);

            if (this.selectedPlacement == null)
            {
                this.setSelectedSchematicPlacement(placement);
            }

            if (printMessages)
            {
                InfoUtils.showGuiMessage(MessageType.SUCCESS, StringUtils.translate("litematica.message.schematic_placement_created", placement.getName()));

                if (Configs.InfoOverlays.WARN_DISABLED_RENDERING.getBooleanValue())
                {
                    LayerMode mode = DataManager.getRenderLayerRange().getLayerMode();

                    if (mode != LayerMode.ALL)
                    {
                        InfoUtils.showGuiAndInGameMessage(MessageType.WARNING, "litematica.message.warn.layer_mode_currently_at", mode.getDisplayName());
                    }

                    if (Configs.Visuals.ENABLE_RENDERING.getBooleanValue() == false)
                    {
                        ConfigHotkey hotkey = Hotkeys.TOGGLE_ALL_RENDERING;
                        String configName = Configs.Visuals.ENABLE_RENDERING.getName();
                        String hotkeyName = hotkey.getName();
                        String hotkeyVal = hotkey.getKeybind().getKeysDisplayString();

                        InfoUtils.showGuiAndInGameMessage(MessageType.WARNING, 8000,
                                "litematica.message.warn.main_rendering_disabled", configName, hotkeyName, hotkeyVal);
                    }

                    if (Configs.Visuals.ENABLE_SCHEMATIC_RENDERING.getBooleanValue() == false)
                    {
                        ConfigHotkey hotkey = Hotkeys.TOGGLE_SCHEMATIC_RENDERING;
                        String configName = Configs.Visuals.ENABLE_SCHEMATIC_RENDERING.getName();
                        String hotkeyName = hotkey.getName();
                        String hotkeyVal = hotkey.getKeybind().getKeysDisplayString();

                        InfoUtils.showGuiAndInGameMessage(MessageType.WARNING, 8000,
                                "litematica.message.warn.schematic_rendering_disabled", configName, hotkeyName, hotkeyVal);
                    }

                    if (Configs.Visuals.ENABLE_SCHEMATIC_BLOCKS.getBooleanValue() == false)
                    {
                        ConfigHotkey hotkey = Hotkeys.TOGGLE_SCHEMATIC_BLOCK_RENDERING;
                        String configName = Configs.Visuals.ENABLE_SCHEMATIC_BLOCKS.getName();
                        String hotkeyName = hotkey.getName();
                        String hotkeyVal = hotkey.getKeybind().getKeysDisplayString();

                        InfoUtils.showGuiAndInGameMessage(MessageType.WARNING, 8000,
                                "litematica.message.warn.schematic_blocks_rendering_disabled", configName, hotkeyName, hotkeyVal);
                    }
                }
            }
        }
        else if (printMessages)
        {
            InfoUtils.showGuiAndInGameMessage(MessageType.ERROR, "litematica.error.duplicate_schematic_placement");
        }
    }

    public boolean removeSchematicPlacement(SchematicPlacement placement)
    {
        return this.removeSchematicPlacement(placement, true);
    }

    public boolean removeSchematicPlacement(SchematicPlacement placement, boolean update)
    {
        if (this.selectedPlacement == placement)
        {
            this.setSelectedSchematicPlacement(null);
        }

        if (placement.hasVerifier())
        {
            placement.getSchematicVerifier().reset();
        }

        boolean ret = this.schematicPlacements.remove(placement);
        this.removeTouchedChunksFor(placement);

        if (ret)
        {
            placement.onRemoved();

            if (update)
            {
                this.onPlacementModified(placement);
            }
        }

        if (!this.schematicPlacements.isEmpty() && this.selectedPlacement == null)
        {
            this.setSelectedSchematicPlacement(this.schematicPlacements.getFirst());
        }

        return ret;
    }

    public List<SchematicPlacement> getAllPlacementsOfSchematic(LitematicaSchematic schematic)
    {
        List<SchematicPlacement> list = new ArrayList<>();

        for (SchematicPlacement placement : this.schematicPlacements)
        {
            if (placement.getSchematic() == schematic)
            {
                list.add(placement);
            }
        }

        return list;
    }

    public void removeAllPlacementsOfSchematic(LitematicaSchematic schematic)
    {
        boolean removed = false;

        for (int i = 0; i < this.schematicPlacements.size(); ++i)
        {
            SchematicPlacement placement = this.schematicPlacements.get(i);

            if (placement.getSchematic() == schematic)
            {
                if (placement.hasVerifier())
                {
                    placement.getSchematicVerifier().reset();
                }

                removed |= this.removeSchematicPlacement(placement, false);
                --i;
            }
        }

        if (removed)
        {
            OverlayRenderer.getInstance().updatePlacementCache();
        }
    }

    @Nullable
    public SchematicPlacement getSelectedSchematicPlacement()
    {
        return this.selectedPlacement;
    }

    public void setSelectedSchematicPlacement(@Nullable SchematicPlacement placement)
    {
        if (placement == null || this.schematicPlacements.contains(placement))
        {
            ((SchematicPlacementEventHandler) SchematicPlacementEventHandler.getInstance()).onPlacementSelected(this.selectedPlacement, placement);
            if (!restoring) selectedRestore = null;
            this.selectedPlacement = placement;
            OverlayRenderer.getInstance().updatePlacementCache();
            // Forget the last viewed material list when changing the placement selection
            DataManager.setMaterialList(null);
        }
    }

    protected void addTouchedChunksFor(SchematicPlacement placement)
    {
        publish();
        onPlacementModified(placement);
    }

    protected void removeTouchedChunksFor(SchematicPlacement placement) { publish(); }

    void onPrePlacementChange(SchematicPlacement placement) { }

    void onPostPlacementChange(SchematicPlacement placement)
    {
        if (!schematicPlacements.contains(placement)) return;
        publish();
        if (placement.hasVerifier()) placement.getSchematicVerifier().reset();
        onPlacementModified(placement);
    }

    public void markAllPlacementsOfSchematicForRebuild(LitematicaSchematic schematic) { publish(); }
    public void markChunksForRebuild(SchematicPlacement placement) { publish(); }
    public void markChunkForUnload(ChunkPos pos) { markChunkForUnload(pos.x(), pos.z()); }
    public void markChunkForUnload(int cx, int cz) { onClientChunkUnload(cx, cz); }
    public void markChunkForRebuild(ChunkPos pos) { markChunkForRebuild(pos.x(), pos.z()); }
    public void markChunkForRebuild(int cx, int cz) { publish(); }

    protected void onPlacementModified(SchematicPlacement placement)
    {
        ((SchematicPlacementEventHandler) SchematicPlacementEventHandler.getInstance()).onPlacementUpdated(placement);

        if (placement.isEnabled())
        {
            OverlayRenderer.getInstance().updatePlacementCache();
        }

    }

    public boolean changeSelection(Level world, Entity entity, int maxDistance)
    {
        if (this.schematicPlacements.size() > 0)
        {
            RayTraceWrapper trace = RayTraceUtils.getWrappedRayTraceFromEntity(world, entity, maxDistance);

            SchematicPlacement placement = this.getSelectedSchematicPlacement();

            if (placement != null)
            {
                placement.setSelectedSubRegionName(null);
            }

            if (trace.getHitType() == HitType.PLACEMENT_SUBREGION || trace.getHitType() == HitType.PLACEMENT_ORIGIN)
            {
                this.setSelectedSchematicPlacement(trace.getHitSchematicPlacement());

                boolean selectSubRegion = Hotkeys.SELECTION_GRAB_MODIFIER.getKeybind().isKeybindHeld();
                String subRegionName = selectSubRegion ? trace.getHitSchematicPlacementRegionName() : null;
                this.getSelectedSchematicPlacement().setSelectedSubRegionName(subRegionName);

                return true;
            }
            else if (trace.getHitType() == HitType.MISS)
            {
                this.setSelectedSchematicPlacement(null);
                return true;
            }
        }

        return false;
    }

    public void setPositionOfCurrentSelectionToRayTrace(Minecraft mc, double maxDistance)
    {
        SchematicPlacement schematicPlacement = this.getSelectedSchematicPlacement();

        if (schematicPlacement != null)
        {
            Entity entity = fi.dy.masa.malilib.util.EntityUtils.getCameraEntity();
            HitResult trace = RayTraceUtils.getRayTraceFromEntity(mc.level, entity, false, maxDistance);

            if (trace.getType() != HitResult.Type.BLOCK)
            {
                return;
            }

            BlockPos pos = ((BlockHitResult) trace).getBlockPos();

            // Sneaking puts the position inside the targeted block, not sneaking puts it against the targeted face
            if (mc.player.isShiftKeyDown() == false)
            {
                pos = pos.relative(((BlockHitResult) trace).getDirection());
            }

            this.setPositionOfCurrentSelectionTo(pos, mc);
        }
    }

    public void setPositionOfCurrentSelectionTo(BlockPos pos, Minecraft mc)
    {
        SchematicPlacement schematicPlacement = this.getSelectedSchematicPlacement();

        if (schematicPlacement != null)
        {
            if (schematicPlacement.isLocked())
            {
                InfoUtils.showGuiOrActionBarMessage(MessageType.ERROR, "litematica.message.placement.cant_modify_is_locked");
                return;
            }

            boolean movingBox = schematicPlacement.getSelectedSubRegionPlacement() != null;

            if (movingBox)
            {
                schematicPlacement.moveSubRegionTo(schematicPlacement.getSelectedSubRegionName(), pos, InfoUtils.INFO_MESSAGE_CONSUMER);

                String posStr;

                if (Configs.Generic.OBFUSCATE_COORDINATES.getBooleanValue())
                {
                    posStr = "x: ???, y: ???, z: ???";
                }
                else
                {
                    posStr = String.format("x: %d, y: %d, z: %d", pos.getX(), pos.getY(), pos.getZ());
                }

                InfoUtils.showGuiOrActionBarMessage(MessageType.SUCCESS, "litematica.message.placement.moved_subregion_to", posStr);
            }
            // Moving the origin point
            else
            {
                BlockPos old = schematicPlacement.getOrigin();
                schematicPlacement.setOrigin(pos, InfoUtils.INFO_MESSAGE_CONSUMER);

                if (old.equals(schematicPlacement.getOrigin()) == false)
                {
                    String posStrOld = String.format("x: %d, y: %d, z: %d", old.getX(), old.getY(), old.getZ());
                    String posStrNew = String.format("x: %d, y: %d, z: %d", pos.getX(), pos.getY(), pos.getZ());

                    if (Configs.Generic.OBFUSCATE_COORDINATES.getBooleanValue())
                    {
                        posStrOld = "x: ???, y: ???, z: ???";
                        posStrNew = "x: ???, y: ???, z: ???";
                    }
                    else
                    {
                        posStrOld = String.format("x: %d, y: %d, z: %d", old.getX(), old.getY(), old.getZ());
                        posStrNew = String.format("x: %d, y: %d, z: %d", pos.getX(), pos.getY(), pos.getZ());
                    }

                    InfoUtils.showGuiOrActionBarMessage(MessageType.SUCCESS, "litematica.message.placement.moved_placement_origin", posStrOld, posStrNew);
                }
            }
        }
    }

    public void nudgePositionOfCurrentSelection(Direction direction, int amount)
    {
        SchematicPlacement schematicPlacement = this.getSelectedSchematicPlacement();

        if (schematicPlacement != null)
        {
            if (schematicPlacement.isLocked())
            {
                InfoUtils.showGuiOrActionBarMessage(MessageType.ERROR, "litematica.message.placement.cant_modify_is_locked");
                return;
            }

            SubRegionPlacement placement = schematicPlacement.getSelectedSubRegionPlacement();

            // Moving a sub-region
            if (placement != null)
            {
                // getPos returns a relative position, but moveSubRegionTo takes an absolute position...
                BlockPos old = PositionUtils.getTransformedBlockPos(placement.getPos(), schematicPlacement.getMirror(), schematicPlacement.getRotation());
                old = old.offset(schematicPlacement.getOrigin());

                schematicPlacement.moveSubRegionTo(placement.getName(), old.relative(direction, amount), InfoUtils.INFO_MESSAGE_CONSUMER);
            }
            // Moving the origin point
            else
            {
                BlockPos old = schematicPlacement.getOrigin();
                schematicPlacement.setOrigin(old.relative(direction, amount), InfoUtils.INFO_MESSAGE_CONSUMER);
            }
        }
    }

    public void pasteCurrentPlacementToWorld(Minecraft mc)
    {
        this.pastePlacementToWorld(this.getSelectedSchematicPlacement(), mc);
    }

    public void pastePlacementToWorld(final SchematicPlacement schematicPlacement, Minecraft mc)
    {
        this.pastePlacementToWorld(schematicPlacement, true, mc);
    }

    public void pastePlacementToWorld(final SchematicPlacement schematicPlacement, boolean changedBlocksOnly, Minecraft mc)
    {
        this.pastePlacementToWorld(schematicPlacement, changedBlocksOnly, true, mc);
    }

    public void displayChunkDebugCmd(int cx, int cz, ChatComponent chat)
    {
        if (this.worldSupplier.get() != null)
        {
            ChunkSchematic chunk = this.worldSupplier.get().getChunkSource().getChunkIfExists(cx, cz);

            if (chunk != null)
            {
                final int entCount = this.worldSupplier.get().getEntitiesByChunk(cx, cz, EntityUtils.NOT_PLAYER).size();
                final int teCount = chunk.getTileEntityCount();
                final int sectCount = chunk.getSectionsCount();
                final int height = chunk.getHeight();
                final int minY = chunk.getMinY();
                final long timeCreated = chunk.getTimeCreated();
                final int schemCount = this.getAllSchematicsTouchingChunk(new ChunkPos(cx, cz)).size();
                final int partsCount = this.getPlacementPartsInChunkCount(cx, cz);
                final boolean tasks = PlacementManagerDaemonHandler.INSTANCE.hasAnyTasksFor(cx, cz);

                if (Configs.Generic.OBFUSCATE_COORDINATES.getBooleanValue())
                {
                    chat.addClientSystemMessage(
                            StringUtils.translateAsText(PmCommand.PREFIX+".display_chunk_debug.base", 0, 0, chunk.getState(), timeCreated)
                    );
                }
                else
                {
                    chat.addClientSystemMessage(
                            StringUtils.translateAsText(PmCommand.PREFIX+".display_chunk_debug.base", cx, cz, chunk.getState(), timeCreated)
                    );
                }
                chat.addClientSystemMessage(
                        StringUtils.translateAsText(PmCommand.PREFIX+".display_chunk_debug.entities", entCount, teCount)
                );
                chat.addClientSystemMessage(
                        StringUtils.translateAsText(PmCommand.PREFIX+".display_chunk_debug.sections", sectCount, height, minY)
                );
                chat.addClientSystemMessage(
                        StringUtils.translateAsText(PmCommand.PREFIX+".display_chunk_debug.schematics", schemCount, partsCount, tasks)
                );
            }
            else
            {
                if (Configs.Generic.OBFUSCATE_COORDINATES.getBooleanValue())
                {
                    chat.addClientSystemMessage(
                            StringUtils.translateAsText(PmCommand.PREFIX + ".display_chunk_debug.not_loaded", 0, 0)
                    );
                }
                else
                {
                    chat.addClientSystemMessage(
                            StringUtils.translateAsText(PmCommand.PREFIX + ".display_chunk_debug.not_loaded", cx, cz)
                    );
                }
            }
        }
    }

    public void markChunkForRebuildCmd(int cx, int cz, ChatComponent chat)
    {
        if (this.worldSupplier.get() != null)
        {
            if (Configs.Generic.OBFUSCATE_COORDINATES.getBooleanValue())
            {
                chat.addClientSystemMessage(
                        StringUtils.translateAsText(PmCommand.PREFIX + ".mark_chunk_for_rebuild", 0, 0)
                );
            }
            else
            {
                chat.addClientSystemMessage(
                        StringUtils.translateAsText(PmCommand.PREFIX + ".mark_chunk_for_rebuild", cx, cz)
                );
            }

            this.markChunkForRebuild(cx, cz);
        }
    }

    private static class PasteToCommandsListener implements IConfirmationListener
    {
        private final SchematicPlacement schematicPlacement;
        private final boolean changedBlocksOnly;

        public PasteToCommandsListener(SchematicPlacement schematicPlacement, boolean changedBlocksOnly)
        {
            this.schematicPlacement = schematicPlacement;
            this.changedBlocksOnly = changedBlocksOnly;
        }

        @Override
        public boolean onActionConfirmed()
        {
            LayerRange range = DataManager.getRenderLayerRange();
            TaskPasteSchematicSetblockToMcfunction task = new TaskPasteSchematicSetblockToMcfunction(Collections.singletonList(this.schematicPlacement), range, this.changedBlocksOnly);
            TaskScheduler.getInstanceClient().scheduleTask(task, 1);
            return true;
        }

        @Override
        public boolean onActionCancelled()
        {
            return true;
        }
    }

    public void pastePlacementToWorld(final SchematicPlacement schematicPlacement, boolean changedBlocksOnly, boolean printMessage, Minecraft mc)
    {
        if (mc.player != null && EntityUtils.isCreativeMode(mc.player))
        {
            if (schematicPlacement != null)
            {
                if (!schematicPlacement.isEnabled())
                {
                    InfoUtils.showGuiOrInGameMessage(MessageType.ERROR, "litematica.message.error.placement_paste_rendering_disabled");
                    return;
                }
                /*
                if (PositionUtils.isPlacementWithinWorld(mc.world, schematicPlacement, false) == false)
                {
                    InfoUtils.showGuiOrInGameMessage(MessageType.ERROR, "litematica.message.error.placement_paste_outside_world");
                    return;
                }
                */
                LayerRange range = DataManager.getRenderLayerRange();

                if (Configs.Generic.PASTE_TO_MCFUNCTION.getBooleanValue())
                {
                    PasteToCommandsListener cl = new PasteToCommandsListener(schematicPlacement, changedBlocksOnly);
                    GuiConfirmAction screen = new GuiConfirmAction(320, "Confirm paste to command files", cl, null, "Are you sure you want to paste the current placement as setblock commands into command/mcfunction files?");
                    GuiBase.openGui(screen);
                }
                else if (mc.hasSingleplayerServer() == false || Configs.Generic.PASTE_USING_COMMANDS_IN_SP.getBooleanValue())
                {
                    if (EntityDataManager.getInstance().hasServuxServer() &&
                        Configs.Generic.PASTE_USING_SERVUX.getBooleanValue())
                    {
                        Litematica.debugLog("Found a Servux server, I am sending the Schematic Placement to it.");
                        InfoUtils.showGuiOrActionBarMessage(MessageType.INFO, "litematica.message.paste_with_servux");
                        CompoundData data = schematicPlacement.toData(true);
//                        final int maxSize = PacketSplitter.DEFAULT_MAX_RECEIVE_SIZE_S2C - 4096;

                        EntityDataManager.getInstance().setInfoHudSync(new InfoHudSync(null));

                        // Slice Extra-large schematics... :(
//                        if (Configs.Generic.PASTE_SERVUX_EXPERIMENTAL.getBooleanValue())
//                        if (nbt.sizeInBytes() > maxSize)
//                        {
////                            Litematica.LOGGER.warn("[Servux Paste]: Slicing Oversided Schematic for Servux Paste ...");
////                            this.sliceForServux(schematicPlacement.getSchematic(), nbt, maxSize, printMessage);
//                            InfoUtils.showGuiOrInGameMessage(MessageType.ERROR, "litematica.message.error.placement_paste_too_large_for_servux");
//                        }
//                        else
//                        {
                            data.putString("Task", "LitematicaPaste");
                            data.putInt("Interval", 1);
                            ServuxLitematicaHandler.getInstance().encodeClientData(ServuxLitematicaPacket.ResponseC2SStart(data));
//                        }
                    }
                    else
                    {
                        TaskPasteSchematicPerChunkBase task = new TaskPasteSchematicPerChunkCommand(Collections.singletonList(schematicPlacement), range, changedBlocksOnly);
                        TaskScheduler.getInstanceClient().scheduleTask(task, Configs.Generic.COMMAND_TASK_INTERVAL.getIntegerValue());

                        if (printMessage)
                        {
                            InfoUtils.showGuiOrActionBarMessage(MessageType.INFO, "litematica.message.scheduled_task_added");
                        }
                    }
                }
                else if (mc.hasSingleplayerServer())
                {
                    TaskPasteSchematicPerChunkBase task = new TaskPasteSchematicPerChunkDirect(Collections.singletonList(schematicPlacement), range, changedBlocksOnly);
                    TaskScheduler.getInstanceServer().scheduleTask(task, Configs.Generic.COMMAND_TASK_INTERVAL.getIntegerValue());

                    if (printMessage)
                    {
                        InfoUtils.showGuiOrActionBarMessage(MessageType.INFO, "litematica.message.scheduled_task_added");
                    }
                }
            }
            else
            {
                InfoUtils.showGuiOrInGameMessage(MessageType.ERROR, "litematica.message.error.no_placement_selected");
            }
        }
        else
        {
            InfoUtils.showGuiOrInGameMessage(MessageType.ERROR, "litematica.error.generic.creative_mode_only");
        }
    }

    // Attempt to slice the schematic if oversized, and transmit it as a file.
//    private void sliceForServux(LitematicaSchematic litematic, CompoundData nbt, final int maxSize, boolean printMessage)
//    {
//        final long sessionKey = RandomSource.create(Util.getMillis()).nextLong();
//        nbt.remove("Schematics");
//        litematic.sendTransmitFile(nbt, sessionKey, printMessage);
//    }


    public void clear()
    {
        if (reading != null) reading.cancel(false);
        reading = null;
        restores.clear();
        failedRestores.clear();
        selectedRestore = null;
        for (var placement : schematicPlacements)
            if (placement.hasVerifier()) placement.getSchematicVerifier().reset();
        schematicPlacements.clear();
        selectedPlacement = null;
        visibleCount = 0;
        publish();

        SchematicHolder.getInstance().clearLoadedSchematics();
    }

    public JsonObject toJson()
    {
        JsonObject obj = new JsonObject();

        JsonArray arr = new JsonArray();
        int selected = -1;
        for (var placement : schematicPlacements)
        {
            if (!placement.shouldBeSaved()) continue;
            var data = placement.toJson();
            if (data == null) continue;
            if (placement == selectedPlacement) selected = arr.size();
            arr.add(data);
        }

        for (var saved : failedRestores)
        {
            if (saved == selectedRestore) selected = arr.size();
            arr.add(saved);
        }
        for (var saved : restores)
        {
            if (saved == selectedRestore) selected = arr.size();
            arr.add(saved);
        }
        if (!arr.isEmpty()) obj.add("placements", arr);
        if (selected >= 0)
        {
            obj.addProperty("selected", selected);
            obj.addProperty("origin_selected", true);
        }
        return obj;
    }

    public void loadFromJson(JsonObject obj)
    {
        clear();
        if (JsonUtils.hasArray(obj, "placements"))
        {
            var entries = obj.getAsJsonArray("placements");
            int selected = JsonUtils.hasInteger(obj, "selected") ? obj.get("selected").getAsInt() : -1;
            for (int i = 0; i < entries.size(); ++i)
            {
                if (!entries.get(i).isJsonObject()) continue;
                var saved = entries.get(i).getAsJsonObject();
                if (!JsonUtils.hasString(saved, "schematic")) continue;
                restores.add(saved);
                if (i == selected) selectedRestore = saved;
            }
        }
        OverlayRenderer.getInstance().updatePlacementCache();
    }

    // One placement per client tick, in save order. Never wait for a worker.
    private void restoreNext(Minecraft mc)
    {
        if (reading != null && !reading.isDone()) return;
        var saved = restores.getFirst();
        try
        {
            var file = Path.of(saved.get("schematic").getAsString());
            var holder = SchematicHolder.getInstance();
            var schematic = holder.findLoaded(file);
            if (schematic == null && FileType.fromName(file.getFileName().toString()) == FileType.LITEMATICA_SCHEMATIC)
            {
                if (reading == null)
                {
                    reading = LitematicaSchematic.ClientRead.start(file, mc);
                    return;
                }
                schematic = reading.getNow(null);
                if (schematic == null) throw new IllegalStateException("Empty schematic");
                holder.addSchematic(schematic, false);
            }

            var placement = SchematicPlacement.fromJson(saved, schematic);
            if (placement == null) throw new IllegalArgumentException("Invalid placement");
            restoring = true;
            addSchematicPlacement(placement, false);
            if (saved == selectedRestore)
            {
                selectedRestore = null;
                if (selectedPlacement != placement) setSelectedSchematicPlacement(placement);
            }
            OverlayRenderer.getInstance().updatePlacementCache();
        }
        catch (RuntimeException e)
        {
            failedRestores.add(saved);
            Litematica.LOGGER.warn("Could not restore placement for {}", saved.get("schematic"), e);
        }
        finally
        {
            restoring = false;
        }
        if (restores.peekFirst() == saved)
        {
            reading = null;
            restores.removeFirst();
        }
    }

    public static class PlacementPart
    {
        public final SchematicPlacement placement;
        public final String subRegionName;
        public final IntBoundingBox bb;

        public PlacementPart(SchematicPlacement placement, String subRegionName, IntBoundingBox bb)
        {
            this.placement = placement;
            this.subRegionName = subRegionName;
            this.bb = bb;
        }

        public SchematicPlacement getPlacement()
        {
            return this.placement;
        }

        public String getSubRegionName()
        {
            return this.subRegionName;
        }

        public IntBoundingBox getBox()
        {
            return this.bb;
        }
    }
}