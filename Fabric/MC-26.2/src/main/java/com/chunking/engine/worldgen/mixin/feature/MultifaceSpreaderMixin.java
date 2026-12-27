package com.chunking.engine.worldgen.mixin.feature;

import com.chunking.engine.base.config.ModConfig;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.MultifaceSpreader;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.Optional;

// Replaces nested Direction.stream() pipelines in MultifaceSpreader (~1.65 GB/12s of ReferencePipeline
// + Long boxing during sculk/lichen feature generation) with direct loops.
@Mixin(MultifaceSpreader.class)
public abstract class MultifaceSpreaderMixin {
    @Unique
    private static final Direction[] CHUNKING$DIRS = Direction.values();

    @Shadow
    @Final
    private MultifaceSpreader.SpreadConfig config;

    @Shadow
    public abstract Optional<MultifaceSpreader.SpreadPos> spreadFromFaceTowardDirection(
            BlockState state,
            LevelAccessor level,
            BlockPos pos,
            Direction face,
            Direction spreadDirection,
            boolean postProcess
    );

    /**
     * @author Chunking
     * @reason Direct loop eliminating nested Direction.stream() ReferencePipeline and Long boxing allocations.
     */
    @Overwrite
    public long spreadAll(BlockState state, LevelAccessor level, BlockPos pos, boolean postProcess) {
        long count = 0L;
        for (int i = 0; i < CHUNKING$DIRS.length; i++) {
            Direction dir = CHUNKING$DIRS[i];
            if (this.config.canSpreadFrom(state, dir)) {
                count += this.spreadFromFaceTowardAllDirections(state, level, pos, dir, postProcess);
            }
        }
        return count;
    }

    /**
     * @author Chunking
     * @reason Direct loop eliminating Direction.stream() ReferencePipeline and Long boxing allocations.
     */
    @Overwrite
    private long spreadFromFaceTowardAllDirections(
            BlockState state,
            LevelAccessor level,
            BlockPos pos,
            Direction face,
            boolean postProcess
    ) {
        long count = 0L;
        for (int i = 0; i < CHUNKING$DIRS.length; i++) {
            if (this.spreadFromFaceTowardDirection(state, level, pos, face, CHUNKING$DIRS[i], postProcess).isPresent()) {
                count++;
            }
        }
        return count;
    }
}
