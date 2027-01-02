package com.chunking.engine.worldgen.noise;

import net.minecraft.world.level.block.state.BlockState;

// Exposes chunk-level uniform section fluid cache and bulk-fill skip hints on NoiseChunk.
public interface NoiseChunkFastAccess {
    BlockState[] chunking$secUniformFluid();

    int chunking$secMinY();

    void chunking$ensureSecUniformFluidPublic();

    void chunking$setBulkSectionHints(boolean[] skipFullSec, boolean[] skipPrepareSec);
}
