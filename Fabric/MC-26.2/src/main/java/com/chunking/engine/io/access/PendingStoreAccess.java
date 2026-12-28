package com.chunking.engine.io.access;

import net.minecraft.nbt.CompoundTag;

// raw tag ref on PendingStore without deep copy
public interface PendingStoreAccess {
    CompoundTag chunking$rawData();
}
