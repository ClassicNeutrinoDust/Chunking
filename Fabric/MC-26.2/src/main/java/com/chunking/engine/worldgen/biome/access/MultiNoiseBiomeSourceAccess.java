package com.chunking.engine.worldgen.biome.access;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;

public interface MultiNoiseBiomeSourceAccess {
    Climate.ParameterList<Holder<Biome>> chunking$parameters();
}
