package plus.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import fi.dy.masa.litematica.printer.Printer;
import fi.dy.masa.litematica.schematic.LitematicaSchematic;

@Mixin(fi.dy.masa.litematica.scheduler.ClientTickHandler.class)
abstract class Lifecycle {
    @Inject(method="onClientTick", at=@At("HEAD"))
    private void plus$tick(net.minecraft.client.Minecraft mc, CallbackInfo ci) {
        if (plus.Boot.WORLD) LitematicaSchematic.ClientRead.tick(mc);
        Printer.INSTANCE.tick(mc);
    }
}

@Mixin(fi.dy.masa.litematica.event.WorldLoadListener.class)
abstract class Leave {
    @Inject(method="onWorldLoadPre", at=@At("HEAD"))
    private void plus$leave(CallbackInfo ci) {
        Printer.INSTANCE.leaveWorld();
        if (plus.Boot.WORLD) LitematicaSchematic.ClientRead.cancelAll();
    }
}

@Mixin(fi.dy.masa.litematica.gui.GuiMainMenu.class)
abstract class PlusMenu extends fi.dy.masa.malilib.gui.GuiBase {
    @org.spongepowered.asm.mixin.gen.Invoker("getButtonWidth")
    protected abstract int plus$buttonWidth();

    @Inject(method="initGui", at=@At("TAIL"))
    private void plus$add(CallbackInfo ci) {
        var name = plus.PlusConfig.NAME;
        int column = plus$buttonWidth();
        int width = Math.max(column, getStringWidth(name) + 16);
        int x = 12 + 2 * (column + 20);
        int y = 30;
        if (x + width > getScreenWidth() - 4) {
            x = 12 + column + 20;
            y += 22;
        }
        addButton(new fi.dy.masa.malilib.gui.button.ButtonGeneric(x, y, width, 20, name),
                (b, mouse) -> {
                    var screen = new plus.PlusConfig.Screen();
                    screen.setParent(this);
                    openGui(screen);
                });
    }
}
