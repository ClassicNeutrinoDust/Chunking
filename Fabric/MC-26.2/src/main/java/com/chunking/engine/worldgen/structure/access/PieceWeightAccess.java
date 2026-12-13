package com.chunking.engine.worldgen.structure.access;

// Provides thread-local placeCount storage for shared static PieceWeight descriptors in
// StrongholdPieces and NetherFortressPieces.
public interface PieceWeightAccess {
    ThreadLocal<Integer> chunking$placeCountTL();
}
