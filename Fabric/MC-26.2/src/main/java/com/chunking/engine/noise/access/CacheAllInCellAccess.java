package com.chunking.engine.noise.access;

import net.minecraft.world.level.levelgen.DensityFunction;

// raw cell array + inner df
public interface CacheAllInCellAccess {
    double[] chunking$cellValues();

    DensityFunction chunking$cellNoiseFiller();
}
