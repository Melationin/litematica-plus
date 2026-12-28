package plus.mixin;

@org.spongepowered.asm.mixin.Mixin(targets = {
    "fi.dy.masa.litematica.render.IWorldSchematicRenderer"
}, priority = 1800)
interface PatchApi {}
