package com.chunking.engine.io.access;

// Duck interface on RegionFileStorage to check in O(1) time whether a region file (r.X.Z.mca) existed
// on disk prior to the current runtime session, avoiding 1,024-chunk IOWorker.createOldDataForRegion
// scans on newly explored regions.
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
