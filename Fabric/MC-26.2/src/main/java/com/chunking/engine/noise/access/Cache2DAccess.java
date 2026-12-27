package com.chunking.engine.noise.access;

import net.minecraft.world.level.levelgen.DensityFunction;

// Direct accessor bridge onto NoiseChunk$Cache2D so compiled JIT kernels query or populate the
// 64-entry L1 2D column cache without allocating FunctionContext objects.
public interface Cache2DAccess {
    double chunking$sample2DFast(int bx, int bz);

    DensityFunction chunking$wrapped2DFunction();

    void chunking$recycleCache2D();
}
