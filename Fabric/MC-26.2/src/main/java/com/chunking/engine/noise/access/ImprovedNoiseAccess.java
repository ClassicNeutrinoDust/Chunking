package com.chunking.engine.noise.access;

// perm/offset tables for X/Z hoisting
public interface ImprovedNoiseAccess {
    byte[] chunking$perm();

    double chunking$xo();

    double chunking$yo();

    double chunking$zo();
}
