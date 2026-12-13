package com.chunking.engine.lighting.access;

import java.util.concurrent.locks.StampedLock;
import com.chunking.engine.lighting.LightMaps;

// Bridge interface implemented by com.chunking.engine.lighting.mixin.LayerLightSectionStorageMixin so
// com.chunking.engine.lighting.mixin.SkyLightSectionStorageMixin can perform lock-free optimistic
// reads via StampedLock over incrementally maintained visible lighting snapshots.
public interface LightVisibleLockAccess {
    StampedLock chunking$visibleLock();

    LightMaps.ObjTable chunking$getVisObjTable();

    LightMaps.IntTable chunking$getVisTopTable();

    int chunking$getVisLowestY();

    void chunking$recordDirtySkyColumn(long colZeroNode);
}
