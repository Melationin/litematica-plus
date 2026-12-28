package plus.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import fi.dy.masa.litematica.Litematica;
import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.data.EntityDataManager;
import fi.dy.masa.litematica.util.SchematicWorldRefresher;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.network.protocol.game.ClientboundTagQueryPacket;

@Mixin(ClientPacketListener.class)
public abstract class MixinClientPacketListener
{
    @Inject(method = "handleContainerContent", at = @At("RETURN"))
    private void plus_printerSupply(net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket packet, CallbackInfo ci)
    {
        fi.dy.masa.litematica.printer.Printer.INSTANCE.containerReady(packet.containerId());
    }

    @Inject(method = "handleLevelChunkWithLight", at = @At("RETURN"))
    private void plus_onUpdateChunk(ClientboundLevelChunkWithLightPacket packet, CallbackInfo ci)
    {
        int chunkX = packet.getX();
        int chunkZ = packet.getZ();
        fi.dy.masa.litematica.printer.Printer.INSTANCE.chunkChanged(chunkX, chunkZ, true);
    }

    @Inject(method = "handleForgetLevelChunk", at = @At("RETURN"))
    private void plus_unload(ClientboundForgetLevelChunkPacket packet, CallbackInfo ci)
    {
        fi.dy.masa.litematica.printer.Printer.INSTANCE.chunkChanged(packet.pos().x(), packet.pos().z(), false);
    }
}
