package com.chunking.engine.worldgen.structure.access;

// thread-local placeCount for shared PieceWeight
public interface PieceWeightAccess {
    ThreadLocal<Integer> chunking$placeCountTL();
}
