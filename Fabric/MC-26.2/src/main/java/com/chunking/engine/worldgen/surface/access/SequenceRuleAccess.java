package com.chunking.engine.worldgen.surface.access;

// Exposes flattened rule array from SurfaceRules$SequenceRule so enclosing sequences can inline nested
// rule sequences without multi-level indirection.
public interface SequenceRuleAccess {
    Object[] chunking$flatRules();
}
