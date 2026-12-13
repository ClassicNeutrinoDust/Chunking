package com.chunking.engine.scheduler.access;

// Bridge allowing ServerChunkCacheGetChunkMixin to track synchronous managedBlock waits on
// ServerChunkCacheMixin without mixing into Lithium's @Overwrite ServerChunkCache.getChunk.
public interface SyncWaitDepthAccess {
    void chunking$enterSyncWait();

    void chunking$exitSyncWait();
}
