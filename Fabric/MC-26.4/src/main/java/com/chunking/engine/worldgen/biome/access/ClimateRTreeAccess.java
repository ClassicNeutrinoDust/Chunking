package com.chunking.engine.worldgen.biome.access;

// primitive 6D climate search + column batch bridge
public interface ClimateRTreeAccess<T> {
    T chunking$searchRaw(long tQ, long hQ, long cQ, long eQ, long dQ, long wQ);

    boolean chunking$supportsColumnBatch();

    void chunking$searchColumnBatch(
            long tQ, long hQ, long cQ, long eQ, long wQ,
            long[] dQs, int count,
            Object[] outBiomes, int outOffset, int outStride
    );
}
