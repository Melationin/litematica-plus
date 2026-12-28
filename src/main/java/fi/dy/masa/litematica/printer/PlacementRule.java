package fi.dy.masa.litematica.printer;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.util.EasyPlaceProtocol;
import fi.dy.masa.litematica.util.EasyPlaceUtils;
import fi.dy.masa.litematica.util.PlacementHandler;

/** Only blocks placed by a single use. Never break or replace a world block. */
final class PlacementRule
{
    private static final Direction[] SIDES = Direction.values();

    static boolean supported(BlockState state)
    {
        var block = state.getBlock();
        if (state.hasBlockEntity() || !state.getFluidState().isEmpty() ||
                !(block.asItem() instanceof BlockItem item) || item.getBlock() != block) return false;
        if (block instanceof SlabBlock) return state.getValue(SlabBlock.TYPE) != SlabType.DOUBLE;
        return block instanceof StairBlock ||
                state.isCollisionShapeFullBlock(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
    }

    static BlockHitResult plan(Minecraft mc, BlockPos target, BlockState state, ItemStack material)
    {
        var player = mc.player;
        var level = mc.level;
        if (!state.canSurvive(level, target) || !level.mayInteract(player, target) ||
                !level.isUnobstructed(state, target, CollisionContext.of(player))) return null;
        if (state.getBlock() instanceof FallingBlock && FallingBlock.isFree(level.getBlockState(target.below())))
            return null;
        var protocol = PlacementHandler.getEffectiveProtocolVersion();
        if (mc.isLocalServer() && !Configs.Generic.EASY_PLACE_SP_HANDLING.getBooleanValue())
            protocol = EasyPlaceProtocol.NONE;
        boolean split = state.getBlock() instanceof SlabBlock || state.getBlock() instanceof StairBlock;
        boolean upper = state.getBlock() instanceof SlabBlock ? state.getValue(SlabBlock.TYPE) == SlabType.TOP :
                state.getBlock() instanceof StairBlock && state.getValue(StairBlock.HALF) == Half.TOP;
        for (var direction : SIDES)
        {
            var support = target.relative(direction);
            var face = direction.getOpposite();
            if (!level.hasChunkAt(support)) continue;
            var adjacent = level.getBlockState(support);
            if (adjacent.isAir() || adjacent.hasBlockEntity() || adjacent.canBeReplaced() ||
                    adjacent.getMenuProvider(level, support) != null || !adjacent.isFaceSturdy(level, support, face)) continue;
            var click = Vec3.atCenterOf(support).relative(face, 0.5);
            if (split && face.getAxis().isHorizontal()) click = click.add(0, upper ? 0.25 : -0.25, 0);
            var hit = new BlockHitResult(click, face, support, false);
            var valid = validate(mc, target, state, material, protocol, hit);
            if (valid != null) return valid;
        }
        if (!plus.PlusConfig.Generic.PRINTER_AIR_PLACE.getBooleanValue()) return null;
        return validate(mc, target, state, material, protocol,
                new BlockHitResult(Vec3.atCenterOf(target), upper ? Direction.DOWN : Direction.UP, target, false));
    }

    private static BlockHitResult validate(Minecraft mc, BlockPos target, BlockState state, ItemStack material,
                                           EasyPlaceProtocol protocol, BlockHitResult hit)
    {
        var player = mc.player;
        var context = new BlockPlaceContext(player, InteractionHand.MAIN_HAND, material, hit);
        if (!context.canPlace() || !context.getClickedPos().equals(target)) return null;
        var vanilla = state.getBlock().getStateForPlacement(context);
        if (vanilla == null) return null;
        // A queued interaction may be handled with an older player yaw.
        // Encode horizontal facing even when the client happens to face correctly.
        if (vanilla == state && !(protocol == EasyPlaceProtocol.V3 &&
                state.hasProperty(BlockStateProperties.HORIZONTAL_FACING))) return hit;
        if (protocol != EasyPlaceProtocol.V2 && protocol != EasyPlaceProtocol.V3) return null;
        var encoded = EasyPlaceUtils.encodeHit(protocol, target, state, Vec3.atCenterOf(target));
        var precise = new BlockHitResult(encoded, hit.getDirection(), hit.getBlockPos(), false);
        var preciseContext = new BlockPlaceContext(player, InteractionHand.MAIN_HAND, material, precise);
        var input = state.getBlock().getStateForPlacement(preciseContext);
        if (input != null && PlacementHandler.applyPlacementProtocolToPlacementState(input,
                PlacementHandler.UseContext.from(preciseContext, InteractionHand.MAIN_HAND)) == state)
            return precise;
        return null;
    }
}
