package com.chunking.engine.scheduler.access;

// Exposes PoiManager's shadowed loadedChunks eviction to SectionStorageMixin.
public interface PoiLoadedChunksAccess {
    void chunking$removeLoadedChunk(long packedChunkPos);
}
