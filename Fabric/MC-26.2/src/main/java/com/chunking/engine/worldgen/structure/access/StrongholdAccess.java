package com.chunking.engine.worldgen.structure.access;

// thread-local imposedPiece for parallel gen
public final class StrongholdAccess {
    public static final ThreadLocal<Class<?>> IMPOSED_PIECE_TL = new ThreadLocal<>();

    private StrongholdAccess() {}
}
