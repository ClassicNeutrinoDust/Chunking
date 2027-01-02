package com.chunking.engine.chunk.access;

import net.minecraft.util.BitStorage;
import net.minecraft.world.level.chunk.Palette;

public interface PalettedDataAccess<T> {
    BitStorage chunking$storage();

    Palette<T> chunking$palette();

    default boolean chunking$isCowShared() {
        return false;
    }

    default void chunking$markCowShared() {}
}
