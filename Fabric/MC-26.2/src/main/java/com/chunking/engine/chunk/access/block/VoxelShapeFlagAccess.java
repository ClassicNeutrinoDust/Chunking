package com.chunking.engine.chunk.access.block;

// 0 = unknown, 1 = false, 2 = true
public interface VoxelShapeFlagAccess {
    byte chunking$getFullBlockFlag();

    void chunking$setFullBlockFlag(byte flag);
}
