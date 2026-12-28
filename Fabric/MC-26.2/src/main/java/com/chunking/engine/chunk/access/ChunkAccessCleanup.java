package com.chunking.engine.chunk.access;

public interface ChunkAccessCleanup {
    void chunking$releaseNoiseChunk();

    default int chunking$lightWriteEpoch() {
        return 0;
    }
}
