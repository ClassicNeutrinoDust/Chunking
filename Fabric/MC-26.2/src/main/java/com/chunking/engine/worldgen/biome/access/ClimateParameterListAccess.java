package com.chunking.engine.worldgen.biome.access;

// Exposes the R-tree index of Climate$ParameterList without package-protected visibility issues.
public interface ClimateParameterListAccess<T> {
    ClimateRTreeAccess<T> chunking$index();
}
