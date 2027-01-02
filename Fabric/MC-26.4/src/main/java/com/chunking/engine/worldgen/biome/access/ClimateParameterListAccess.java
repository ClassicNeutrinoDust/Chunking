package com.chunking.engine.worldgen.biome.access;

// exposes package-private ParameterList.index
public interface ClimateParameterListAccess<T> {
    ClimateRTreeAccess<T> chunking$index();
}
