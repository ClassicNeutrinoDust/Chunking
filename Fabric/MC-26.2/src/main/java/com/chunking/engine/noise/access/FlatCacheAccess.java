package com.chunking.engine.noise.access;

import net.minecraft.world.level.levelgen.DensityFunction;

// direct quart lookup for JIT
public interface FlatCacheAccess {
    double chunking$sampleQuartFast(int bx, int bz);

    DensityFunction chunking$flatNoiseFiller();
}
