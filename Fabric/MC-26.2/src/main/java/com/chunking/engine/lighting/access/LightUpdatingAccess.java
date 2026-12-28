package com.chunking.engine.lighting.access;

import net.minecraft.world.level.chunk.DataLayer;

// direct updating-map lookup and write prep
public interface LightUpdatingAccess {
    DataLayer chunking$getUpdatingLayer(long secPos);

    DataLayer chunking$getOrCopyWritableLayer(long secPos);

    int chunking$getStoredLevelFast(long blockPos);

    void chunking$setStoredLevelFast(long blockPos, int level);

    void chunking$markBorderAffected(int bx, int by, int bz);

    default int chunking$getUpdatingTopSectionY(long zeroNode) {
        return 0;
    }

    default int chunking$getUpdatingBottomSectionY() {
        return 0;
    }
}
