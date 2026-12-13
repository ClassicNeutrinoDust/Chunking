package com.chunking.engine.scheduler.access;

// Allows ChunkMap.move to wake background distance-manager coalescing immediately when a player
// crosses a chunk boundary.
public interface DistanceCoalesceAccess {
    void chunking$resetDistanceCoalesce();
}
