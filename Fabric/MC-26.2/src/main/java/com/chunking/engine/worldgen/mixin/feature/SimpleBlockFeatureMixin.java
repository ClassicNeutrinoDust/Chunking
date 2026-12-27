package com.chunking.engine.worldgen.mixin.feature;

import com.chunking.engine.base.config.ModConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.MossyCarpetBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.SimpleBlockFeature;
import net.minecraft.world.level.levelgen.feature.configurations.SimpleBlockConfiguration;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;

// Fast path for SimpleBlockFeature.place (which drives all MC 26.2 grass, flower, and vegetation
// patches) avoiding CallbackInfoReturnable<Boolean> boxing and per-call origin.above() allocations.
@Mixin(SimpleBlockFeature.class)
public abstract class SimpleBlockFeatureMixin {
    @Unique
    private static final ThreadLocal<BlockPos.MutableBlockPos> CHUNKING$ABOVE_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    /**
     * @author Chunking
     * @reason Eliminate CallbackInfoReturnable<Boolean> boxing and origin.above() allocations in SimpleBlockFeature.place.
     */
    @Overwrite
    public boolean place(FeaturePlaceContext<SimpleBlockConfiguration> context) {
        SimpleBlockConfiguration config = context.config();
        WorldGenLevel level = context.level();
        BlockPos origin = context.origin();
        // Always evaluate toPlace() first so stateful/weighted providers consume identical RNG.
        BlockState state = config.toPlace().getOptionalState(level, context.random(), origin);
        if (state == null || !state.canSurvive(level, origin)) {
            return false;
        }
        Block block = state.getBlock();
        if (block instanceof DoublePlantBlock) {
            if (ModConfig.PARALLEL_STATUS_TASKS && ((Object) this).getClass() == SimpleBlockFeature.class) {
                BlockPos.MutableBlockPos above = CHUNKING$ABOVE_POS.get();
                above.set(origin.getX(), origin.getY() + 1, origin.getZ());
                if (!level.isEmptyBlock(above)) {
                    return false;
                }
            } else if (!level.isEmptyBlock(origin.above())) {
                return false;
            }
            DoublePlantBlock.placeAt(level, state, origin, 2);
        } else if (block instanceof MossyCarpetBlock) {
            MossyCarpetBlock.placeAt(level, origin, level.getRandom(), 2);
        } else {
            level.setBlock(origin, state, 2);
        }
        if (config.scheduleTick()) {
            level.scheduleTick(origin, level.getBlockState(origin).getBlock(), 1);
        }
        return true;
    }
}
