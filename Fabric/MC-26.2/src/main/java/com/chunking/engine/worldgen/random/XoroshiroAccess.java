package com.chunking.engine.worldgen.random;

// Allows resetting a XoroshiroRandomSource in place from a 128-bit state without heap allocation.
public interface XoroshiroAccess {
    void chunking$reset128(long seedLo, long seedHi);
}
