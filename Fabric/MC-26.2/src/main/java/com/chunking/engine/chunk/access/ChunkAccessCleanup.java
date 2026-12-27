package com.chunking.engine.chunk.access;

// Releases transient worldgen NoiseChunk graphs retained on outer-halo chunks after CARVERS.
public interface ChunkAccessCleanup {
    void chunking$releaseNoiseChunk();

    default int chunking$lightWriteEpoch() {
        return 0;
    }
}
