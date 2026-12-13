package com.chunking.engine.noise.access;

import net.minecraft.world.level.levelgen.NoiseChunk;

// Exposes the owning NoiseChunk from NoiseChunk$1 without calling forIndex() (which mutates
// interpolationCounter and cellStartBlockY).
public interface SliceProviderAccess {
    NoiseChunk chunking$getNoiseChunk();
}
