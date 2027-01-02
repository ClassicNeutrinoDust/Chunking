package com.chunking.engine.worldgen.mixin.feature;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.MossyCarpetBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.SimpleBlockFeature;
import net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.Objects;

// skip origin.above() BlockPos allocation on DoublePlantBlock placement (MC 26.3)
@Mixin(SimpleBlockFeature.class)
public abstract class SimpleBlockFeatureMixin {
    @Shadow
    @Final
    private Holder<BlockStateProvider> toPlace;

    @Shadow
    @Final
    private boolean scheduleTick;

    @Unique
    private static final ThreadLocal<BlockPos.MutableBlockPos> CHUNKING$ABOVE_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    /**
     * @author Chunking
     * @reason Reuse MutableBlockPos for above-check while preserving MC 26.3 DoublePlantBlock fluid/replaceable logic.
     */
    @Overwrite
    public boolean place(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin) {
        BlockState state = this.toPlace.value().getOptionalState(level, random, origin);
        if (state == null || !state.canSurvive(level, origin)) {
            return false;
        }
        Block block = state.getBlock();
        if (block instanceof DoublePlantBlock) {
            BlockPos.MutableBlockPos above = CHUNKING$ABOVE_POS.get();
            above.set(origin.getX(), origin.getY() + 1, origin.getZ());
            BlockState aboveState = level.getBlockState(above);
            if (aboveState.isAir()
                    || (Objects.equals(state.getFluidState(), aboveState.getFluidState()) && aboveState.canBeReplaced())) {
                DoublePlantBlock.placeAt(level, state, origin, 2);
            } else {
                return false;
            }
        } else if (block instanceof MossyCarpetBlock) {
            MossyCarpetBlock.placeAt(level, origin, level.getRandom(), 2);
        } else {
            level.setBlock(origin, state, 2);
        }
        if (this.scheduleTick) {
            level.scheduleTick(origin, level.getBlockState(origin).getBlock(), 1);
        }
        return true;
    }
}
