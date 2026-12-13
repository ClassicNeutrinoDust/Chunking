package com.chunking.engine.io.access;

// Allows ChunkMap unload completion to evict unloaded chunk sections and membership sets from
// SectionStorage / PoiManager, bounding memory usage to O(loaded) over 1M+ chunks.
public interface SectionStorageEvictAccess {
    void chunking$evictUnloadedChunk(long packedChunkPos);
}
