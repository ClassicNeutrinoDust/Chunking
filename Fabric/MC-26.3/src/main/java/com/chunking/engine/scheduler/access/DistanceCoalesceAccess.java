package com.chunking.engine.scheduler.access;

// wake batched distance updates on border crossing
public interface DistanceCoalesceAccess {
    void chunking$resetDistanceCoalesce();
}
