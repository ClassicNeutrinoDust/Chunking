package com.chunking.engine.worldgen.biome;

import net.minecraft.world.level.biome.BiomeResolver;

public interface BiomeManagerAccess {
    boolean chunking$isBackedBy(BiomeResolver source);
}
