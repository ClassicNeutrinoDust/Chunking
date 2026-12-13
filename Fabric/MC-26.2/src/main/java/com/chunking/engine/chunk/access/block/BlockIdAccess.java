package com.chunking.engine.chunk.access.block;

// Exposes cached registry integer IDs on Block instances for O(1) bitset tag membership checks.
public interface BlockIdAccess {
    int chunking$blockId();
}
