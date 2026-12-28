package com.chunking.engine.noise.access;

import net.minecraft.world.level.levelgen.NoiseChunk;

// owner getter; forIndex() mutates counters
public interface SliceProviderAccess {
    NoiseChunk chunking$getNoiseChunk();
}
