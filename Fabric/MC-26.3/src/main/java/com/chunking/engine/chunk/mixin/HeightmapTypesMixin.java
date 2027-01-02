package com.chunking.engine.chunk.mixin;

import com.chunking.engine.chunk.access.HolderTagFlagsAccess;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

// use cached Holder tag flags instead of SetN.contains in MOTION_BLOCKING predicates
@Mixin(Heightmap.Types.class)
public abstract class HeightmapTypesMixin {
    /**
     * @author Chunking
     * @reason Avoid SetN.contains tag lookup on every MOTION_BLOCKING heightmap check.
     */
    @Overwrite
    private static boolean lambda$static$0(BlockState state) {
        if ((Object) state.getBlock().builtInRegistryHolder() instanceof HolderTagFlagsAccess acc) {
            return acc.chunking$isHeightmapMotion() || !state.getFluidState().isEmpty();
        }
        return state.is(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP) || !state.getFluidState().isEmpty();
    }

    /**
     * @author Chunking
     * @reason Avoid SetN.contains tag lookup on every MOTION_BLOCKING_NO_LEAVES heightmap check.
     */
    @Overwrite
    private static boolean lambda$static$1(BlockState state) {
        if ((Object) state.getBlock().builtInRegistryHolder() instanceof HolderTagFlagsAccess acc) {
            return acc.chunking$isHeightmapMotionNoLeaves() || !state.getFluidState().isEmpty();
        }
        return state.is(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP_NO_LEAVES) || !state.getFluidState().isEmpty();
    }
}
