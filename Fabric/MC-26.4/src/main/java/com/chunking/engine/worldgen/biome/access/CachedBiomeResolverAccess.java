package com.chunking.engine.worldgen.biome.access;

import net.minecraft.world.level.biome.NoiseBiomeResolver;
import net.minecraft.world.level.chunk.ChunkAccess;

public interface CachedBiomeResolverAccess {
    void chunking$reinit(ChunkAccess chunk, NoiseBiomeResolver source, long seed);
}
