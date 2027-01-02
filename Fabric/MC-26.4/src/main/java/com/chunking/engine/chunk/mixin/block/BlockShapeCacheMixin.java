package com.chunking.engine.chunk.mixin.block;

import com.chunking.engine.chunk.access.block.VoxelShapeFlagAccess;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

// skips Guava cache using VoxelShape byte flag
@Mixin(Block.class)
public abstract class BlockShapeCacheMixin {
    /**
     * @author Chunking
     * @reason Skip Guava cache lookup in isShapeFullBlock.
     */
    @Overwrite
    public static boolean isShapeFullBlock(VoxelShape shape) {
        if (shape == Shapes.block()) {
            return true;
        }
        if (shape == Shapes.empty() || shape == null) {
            return false;
        }
        if ((Object) shape instanceof VoxelShapeFlagAccess acc) {
            byte flag = acc.chunking$getFullBlockFlag();
            if (flag != 0) {
                return flag == 2;
            }
            boolean full = !Shapes.joinIsNotEmpty(Shapes.block(), shape, BooleanOp.NOT_SAME);
            acc.chunking$setFullBlockFlag(full ? (byte) 2 : (byte) 1);
            return full;
        }
        return !Shapes.joinIsNotEmpty(Shapes.block(), shape, BooleanOp.NOT_SAME);
    }
}
