package com.chunking.engine.worldgen.structure.access;

// Holds thread-local imposedPiece state for parallel StrongholdPieces generation.
public final class StrongholdAccess {
    public static final ThreadLocal<Class<?>> IMPOSED_PIECE_TL = new ThreadLocal<>();

    private StrongholdAccess() {}
}
