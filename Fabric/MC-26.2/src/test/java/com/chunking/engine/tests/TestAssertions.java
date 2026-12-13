package com.chunking.engine.tests;

/**
 * Shared assertion helper for the headless Chunking verification suites.
 */
public final class TestAssertions {
    private TestAssertions() {}

    public static void assertTrue(boolean condition, String msg) {
        if (!condition) {
            throw new AssertionError(msg);
        }
    }
}
