package com.chunking.engine.io.access;

// O(1) check if r.X.Z.mca existed before this session
public interface RegionStorageAccess {
    boolean chunking$hasPreExistingRegionFile(int regionX, int regionZ);

    default boolean chunking$hasRegionFileOnDisk(int regionX, int regionZ) {
        return chunking$hasPreExistingRegionFile(regionX, regionZ);
    }

    default boolean chunking$hasChunkInStorage(int chunkX, int chunkZ) {
        return chunking$hasRegionFileOnDisk(chunkX >> 5, chunkZ >> 5);
    }

    default void chunking$setMaxRegionCacheSize(int maxSize) {
    }
}
