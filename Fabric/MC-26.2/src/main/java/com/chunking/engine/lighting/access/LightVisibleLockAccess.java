package com.chunking.engine.lighting.access;

import java.util.concurrent.locks.StampedLock;
import com.chunking.engine.lighting.LightMaps;

// StampedLock for optimistic visible light reads
public interface LightVisibleLockAccess {
    StampedLock chunking$visibleLock();

    LightMaps.ObjTable chunking$getVisObjTable();

    LightMaps.IntTable chunking$getVisTopTable();

    int chunking$getVisLowestY();

    void chunking$recordDirtySkyColumn(long colZeroNode);
}
