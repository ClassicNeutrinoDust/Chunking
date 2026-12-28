package com.chunking.engine.noise.access;

import net.minecraft.world.level.levelgen.DensityFunction;

// unboxed Cache2D lookup for JIT
public interface Cache2DAccess {
    double chunking$sample2DFast(int bx, int bz);

    DensityFunction chunking$wrapped2DFunction();

    void chunking$recycleCache2D();
}
