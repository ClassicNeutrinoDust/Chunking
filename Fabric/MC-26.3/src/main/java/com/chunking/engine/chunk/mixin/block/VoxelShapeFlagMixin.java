package com.chunking.engine.chunk.mixin.block;

import com.chunking.engine.chunk.access.block.VoxelShapeFlagAccess;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(VoxelShape.class)
public abstract class VoxelShapeFlagMixin implements VoxelShapeFlagAccess {
    // 0=unknown, 1=false, 2=true; benign race on byte
    @Unique
    private byte chunking$fullBlockFlag;

    @Override
    public byte chunking$getFullBlockFlag() {
        return this.chunking$fullBlockFlag;
    }

    @Override
    public void chunking$setFullBlockFlag(byte flag) {
        this.chunking$fullBlockFlag = flag;
    }
}
