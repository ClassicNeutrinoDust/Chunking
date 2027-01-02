package com.chunking.engine.worldgen.noise;

import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;

import java.lang.foreign.MemorySegment;

public interface NoiseStackAccess {
    MemorySegment chunking$getPackedF32();

    int chunking$octaveCount();

    boolean chunking$writeToVolume(DensityBuffer buf, DensityVolume vol, double xzScale, double yScale, float factor);
}
