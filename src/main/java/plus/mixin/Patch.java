package plus.mixin;

@org.spongepowered.asm.mixin.Mixin(targets = {
    "fi.dy.masa.litematica.data.SchematicHolder",
    "fi.dy.masa.litematica.gui.GuiSchematicLoad",
    "fi.dy.masa.litematica.gui.GuiSchematicLoad$ButtonListener",
    "fi.dy.masa.litematica.render.LitematicaRenderer",
    "fi.dy.masa.litematica.render.schematic.BlockModelCacheSchematic",
    "fi.dy.masa.litematica.render.schematic.BlockModelRendererSchematic",
    "fi.dy.masa.litematica.render.schematic.ChunkRenderBatchDraw",
    "fi.dy.masa.litematica.render.schematic.ChunkRenderLayers",
    "fi.dy.masa.litematica.render.schematic.FluidModelRendererSchematic",
    "fi.dy.masa.litematica.render.schematic.SchematicRenderState",
    "fi.dy.masa.litematica.render.schematic.WorldRendererSchematic",
    "fi.dy.masa.litematica.schematic.LitematicaSchematic",
    "fi.dy.masa.litematica.schematic.container.LitematicaBitArray",
    "fi.dy.masa.litematica.schematic.container.LitematicaBitArray$1",
    "fi.dy.masa.litematica.schematic.container.LitematicaBlockStateContainer",
    "fi.dy.masa.litematica.schematic.placement.SchematicPlacement",
    "fi.dy.masa.litematica.schematic.placement.SchematicPlacementManager",
    "fi.dy.masa.litematica.schematic.verifier.SchematicVerifier",
    "fi.dy.masa.litematica.schematic.verifier.SchematicVerifier$BlockMismatch",
    "fi.dy.masa.litematica.schematic.verifier.SchematicVerifier$MismatchRenderPos",
    "fi.dy.masa.litematica.schematic.verifier.SchematicVerifier$RenderPosComparator",
    "fi.dy.masa.litematica.util.EasyPlaceUtils",
    "fi.dy.masa.litematica.util.InventoryUtils",
    "fi.dy.masa.litematica.util.SchematicWorldRefresher",
    "fi.dy.masa.litematica.util.WorldPlacingUtils",
    "fi.dy.masa.litematica.world.ChunkManagerSchematic",
    "fi.dy.masa.litematica.world.SchematicWorldHandler",
    "fi.dy.masa.litematica.world.WorldSchematic"
}, priority = 1800)
abstract class Patch {}
