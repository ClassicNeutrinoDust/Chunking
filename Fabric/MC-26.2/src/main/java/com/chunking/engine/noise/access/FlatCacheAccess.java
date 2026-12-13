package com.chunking.engine.noise.access;

import net.minecraft.world.level.levelgen.DensityFunction;

// Direct accessor bridge onto NoiseChunk$FlatCache so compiled JIT kernels read precomputed
// quart-resolution columns without virtual dispatch or object allocation.
public interface FlatCacheAccess {
    double chunking$sampleQuartFast(int bx, int bz);

    DensityFunction chunking$flatNoiseFiller();
}
