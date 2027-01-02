package com.chunking.engine.worldgen.biome;

import net.minecraft.world.level.biome.NoiseBiomeResolver;

public interface BiomeManagerAccess {
    boolean chunking$isBackedBy(NoiseBiomeResolver source);
}
