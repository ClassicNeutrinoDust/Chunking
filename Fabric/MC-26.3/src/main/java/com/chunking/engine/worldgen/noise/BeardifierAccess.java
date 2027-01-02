package com.chunking.engine.worldgen.noise;

import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;

public interface BeardifierAccess {
    boolean chunking$isEmptyFor(DensityVolume vol);

    void chunking$addToVolume(float[] out, DensityVolume volume);

    int chunking$maxBlockY();
}
