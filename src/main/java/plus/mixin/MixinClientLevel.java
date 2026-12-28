package plus.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Final;
import fi.dy.masa.litematica.printer.Printer;
import fi.dy.masa.litematica.printer.PredictionSequence;
import net.minecraft.client.multiplayer.prediction.BlockStatePredictionHandler;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.schematic.verifier.SchematicVerifier;
import fi.dy.masa.litematica.util.SchematicWorldRefresher;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.WritableLevelData;

@Mixin(ClientLevel.class)
public abstract class MixinClientLevel extends Level implements PredictionSequence
{
    @Shadow @Final private BlockStatePredictionHandler blockStatePredictionHandler;

    @Override public int litematica$sequence() { return blockStatePredictionHandler.currentSequence(); }

    @Inject(method = "handleBlockChangedAck", at = @At("RETURN"))
    private void plus_afterAck(int sequence, CallbackInfo ci)
    {
        Printer.INSTANCE.acknowledge((ClientLevel) (Object) this, sequence);
    }

    private MixinClientLevel(WritableLevelData properties,
                             ResourceKey<Level> registryRef,
                             RegistryAccess manager,
                             Holder<DimensionType> dimension,
                             boolean isClient, boolean debugWorld, long seed, int maxChainedNeighborUpdates)
    {
        super(properties, registryRef, manager, dimension, isClient, debugWorld, seed, maxChainedNeighborUpdates);
    }

    @Inject(method = "setBlocksDirty", at = @At("TAIL"))
    private void plus_onHandleBlockUpdate(BlockPos pos, BlockState before, BlockState after, CallbackInfo ci)
    {
        if (before == after) return;
        Printer.INSTANCE.changed((ClientLevel) (Object) this, pos);
        if (!plus.Boot.WORLD) return;
        SchematicVerifier.markVerifierBlockChanges(pos);

        if (Configs.Visuals.ENABLE_RENDERING.getBooleanValue() &&
            Configs.Visuals.ENABLE_SCHEMATIC_RENDERING.getBooleanValue())
        {
            SchematicWorldRefresher.INSTANCE.markSchematicChunkForRenderUpdate(pos);
        }
    }
}
