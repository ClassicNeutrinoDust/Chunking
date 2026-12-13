package com.chunking.engine.io.access;

import net.minecraft.nbt.CompoundTag;

// Exposes the stored CompoundTag reference on IOWorker$PendingStore without forced deep copying.
public interface PendingStoreAccess {
    CompoundTag chunking$rawData();
}
