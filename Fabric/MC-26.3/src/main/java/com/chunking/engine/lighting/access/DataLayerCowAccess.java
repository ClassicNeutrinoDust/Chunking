package com.chunking.engine.lighting.access;

public interface DataLayerCowAccess {
    boolean chunking$isCowShared();

    void chunking$markCowShared();

    byte[] chunking$snapshotCowBytes();
}
