package com.chunking.engine.scheduler.access;

// exposes loadedChunks eviction to SectionStorageMixin
public interface PoiLoadedChunksAccess {
    void chunking$removeLoadedChunk(long packedChunkPos);
}
