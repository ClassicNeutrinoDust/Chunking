package com.chunking.engine.chunk.mixin.block;

import com.chunking.engine.base.config.ModConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

// Avoids Direction.Plane.HORIZONTAL.iterator() and above BlockPos allocations in VineBlock.getUpdatedState.
@Mixin(VineBlock.class)
public abstract class VineBlockMixin {
    @Unique
    private static final Direction[] CHUNKING$HORIZONTAL = {
            Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST
    };

    @Unique
    private static final ThreadLocal<BlockPos.MutableBlockPos> CHUNKING$ABOVE_POS_TL =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    @Unique
    private static final ThreadLocal<BlockPos.MutableBlockPos> CHUNKING$SUPPORT_POS_TL =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    @Shadow
    @Final
    public static BooleanProperty UP;

    @Shadow
    public static BooleanProperty getPropertyForFace(Direction direction) {
        throw new AssertionError();
    }

    @Shadow
    public static boolean isAcceptableNeighbour(BlockGetter level, BlockPos pos, Direction direction) {
        throw new AssertionError();
    }

    /**
     * @author Chunking
     * @reason Eliminate Direction.Plane.HORIZONTAL iterator and BlockPos.above() allocations during worldgen vine updates.
     */
    @Overwrite
    private BlockState getUpdatedState(BlockState state, BlockGetter level, BlockPos pos) {
        BlockPos abovePos;
        if (ModConfig.PARALLEL_STATUS_TASKS) {
            BlockPos.MutableBlockPos m = CHUNKING$ABOVE_POS_TL.get();
            m.set(pos.getX(), pos.getY() + 1, pos.getZ());
            abovePos = m;
        } else {
            abovePos = pos.above();
        }
        if (state.getValue(UP)) {
            state = state.setValue(UP, isAcceptableNeighbour(level, abovePos, Direction.DOWN));
        }

        BlockState aboveState = null;
        Direction[] dirs = CHUNKING$HORIZONTAL;
        for (int i = 0; i < 4; i++) {
            Direction dir = dirs[i];
            BooleanProperty prop = getPropertyForFace(dir);
            if (state.getValue(prop)) {
                boolean supported = this.canSupportAtFace(level, pos, dir);
                if (!supported) {
                    if (aboveState == null) {
                        aboveState = level.getBlockState(abovePos);
                    }
                    supported = aboveState.is((VineBlock) (Object) this) && aboveState.getValue(prop);
                }
                state = state.setValue(prop, supported);
            }
        }
        return state;
    }

    /**
     * @author Chunking
     * @reason Eliminate BlockPos.relative() and BlockPos.above() allocations during vine support checks.
     */
    @Overwrite
    private boolean canSupportAtFace(BlockGetter level, BlockPos pos, Direction direction) {
        if (direction == Direction.DOWN) {
            return false;
        }
        if (!ModConfig.PARALLEL_STATUS_TASKS) {
            BlockPos relativePos = pos.relative(direction);
            if (isAcceptableNeighbour(level, relativePos, direction)) {
                return true;
            }
            if (direction.getAxis() == Direction.Axis.Y) {
                return false;
            }
            BlockState above = level.getBlockState(pos.above());
            return above.is((VineBlock) (Object) this) && above.getValue(getPropertyForFace(direction));
        }
        BlockPos.MutableBlockPos m = CHUNKING$SUPPORT_POS_TL.get();
        m.setWithOffset(pos, direction);
        if (isAcceptableNeighbour(level, m, direction)) {
            return true;
        }
        if (direction.getAxis() == Direction.Axis.Y) {
            return false;
        }
        m.set(pos.getX(), pos.getY() + 1, pos.getZ());
        BlockState above = level.getBlockState(m);
        return above.is((VineBlock) (Object) this) && above.getValue(getPropertyForFace(direction));
    }
}
