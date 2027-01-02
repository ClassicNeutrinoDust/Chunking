package com.chunking.engine.worldgen.surface;

// Per-chunk 16x16 surface noise batching on MaterialSystem.
public interface MaterialSystemAccess {
    int chunking$beginChunkSurfaceNoise(int minBX, int minBZ);

    void chunking$endChunkSurfaceNoise();
}
