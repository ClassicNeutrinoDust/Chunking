package com.chunking.engine.io.access;

// evicts sections on chunk unload
public interface SectionStorageEvictAccess {
    void chunking$evictUnloadedChunk(long packedChunkPos);
}
