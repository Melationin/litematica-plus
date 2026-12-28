package fi.dy.masa.litematica.util;

import net.minecraft.world.level.block.state.BlockState;
import fi.dy.masa.litematica.config.Configs;

/** Policy snapshot shared by the live overlay and explicit verifier. */
public record BlockComparison(boolean ignoreAge, boolean ignoreFluids, boolean groups, IgnoreBlockRegistry ignored)
{
    public static BlockComparison capture()
    {
        return new BlockComparison(Configs.Visuals.IGNORE_CROP_AGE.getBooleanValue(),
                Configs.Visuals.IGNORE_EXISTING_FLUIDS.getBooleanValue(),
                Configs.Generic.ENABLE_DIFFERENT_BLOCKS.getBooleanValue(), new IgnoreBlockRegistry());
    }

    public OverlayType compare(BlockState expected, BlockState actual, boolean overlay)
    {
        if (expected == actual || expected.isAir() && actual.isAir()) return OverlayType.NONE;
        if (expected.isAir())
            return ignoreFluids && actual.liquid() || ignored.hasBlock(actual.getBlock()) ? OverlayType.NONE : OverlayType.EXTRA;
        if (actual.isAir() || overlay && ignoreFluids && actual.liquid()) return OverlayType.MISSING;
        if (ignoreAge && BlockUtils.areStatesEqualIgnoringAge(expected, actual)) return OverlayType.NONE;
        if (expected.getBlock() == actual.getBlock()) return OverlayType.WRONG_STATE;
        if (groups && fi.dy.masa.malilib.util.game.BlockUtils.isInSameGroup(expected, actual))
            return fi.dy.masa.malilib.util.game.BlockUtils.matchPropertiesOnly(expected, actual)
                    ? OverlayType.DIFF_BLOCK : OverlayType.WRONG_STATE;
        return OverlayType.WRONG_BLOCK;
    }
}
