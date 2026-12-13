package com.chunking.engine.tests;

import com.chunking.engine.noise.NoiseMath;

import java.util.SplittableRandom;

import static com.chunking.engine.tests.TestAssertions.assertTrue;

/**
 * SIMD noise parity and throughput verification (suite 1).
 */
public final class SimdNoiseTests {
    private SimdNoiseTests() {}

    public static void runAll() throws Exception {
        testSimdNoiseParityAndThroughput();
    }
    public static void testSimdNoiseParityAndThroughput() {
        final int count = 100_000;
        byte[] perm = new byte[256];
        for (int i = 0; i < 256; i++) perm[i] = (byte) i;
        SplittableRandom rng = new SplittableRandom(0xC41A90L);
        for (int i = 0; i < 256; i++) {
            int j = i + rng.nextInt(256 - i);
            byte t = perm[i];
            perm[i] = perm[j];
            perm[j] = t;
        }

        double[] xs = new double[count];
        double[] ys = new double[count];
        double[] zs = new double[count];
        for (int i = 0; i < count; i++) {
            xs[i] = (i - 50_000) * 0.037D + rng.nextDouble(-0.5D, 0.5D);
            ys[i] = (i % 384 - 64) * 0.083D + rng.nextDouble(-0.25D, 0.25D);
            zs[i] = ((i * 7) % 100_000 - 50_000) * 0.041D + rng.nextDouble(-0.5D, 0.5D);
        }

        double[] simdOut = new double[count];
        double[] scalarOut = new double[count];
        double xo = 17.25D, yo = -41.75D, zo = 93.125D;
        double yScale = 0.25D, yMax = 0.75D;

        // Warmup JIT thoroughly so C2 Vector/AVX2 intrinsics are compiled
        for (int w = 0; w < 25; w++) {
            NoiseMath.sampleBatch3D(perm, xo, yo, zo, xs, ys, zs, yScale, yMax, simdOut, count);
            for (int i = 0; i < count; i++) {
                scalarOut[i] = NoiseMath.sampleScalar(perm, xo, yo, zo, xs[i], ys[i], zs[i], yScale, yMax);
            }
        }

        long t0 = System.nanoTime();
        NoiseMath.sampleBatch3D(perm, xo, yo, zo, xs, ys, zs, yScale, yMax, simdOut, count);
        long t1 = System.nanoTime();

        long s0 = System.nanoTime();
        for (int i = 0; i < count; i++) {
            scalarOut[i] = NoiseMath.sampleScalar(perm, xo, yo, zo, xs[i], ys[i], zs[i], yScale, yMax);
        }
        long s1 = System.nanoTime();

        double maxErr = 0.0D;
        for (int i = 0; i < count; i++) {
            double err = Math.abs(simdOut[i] - scalarOut[i]);
            if (err > maxErr) maxErr = err;
        }
        assertTrue(maxErr <= 1e-12D, "SIMD noise parity error too high: " + maxErr);

        // Verify X/Z-hoisted column kernels (both NoSmear and WithSmear) match scalar ImprovedNoise exact parity
        int[] colY = new int[49];
        for (int i = 0; i < 49; i++) colY[i] = -64 + i * 8;
        double[] colNoSmear = new double[49];
        double[] colSmear = new double[49];
        NoiseMath.evalOctaveColumnNoSmear(perm, xo, yo, zo, 64 * 0.25D, colY, 0.25D, -48 * 0.25D, 1.0D, colNoSmear, 49);
        NoiseMath.evalOctaveColumnWithSmear(perm, xo, yo, zo, 64 * 0.25D, colY, 0.125D, -48 * 0.25D, 8.0D, 1.0D, colSmear, 49, 0, null);
        for (int i = 0; i < 49; i++) {
            double expNoSmear = NoiseMath.sampleScalar(
                    perm, xo, yo, zo,
                    NoiseMath.wrap(64 * 0.25D),
                    NoiseMath.wrap(colY[i] * 0.25D),
                    NoiseMath.wrap(-48 * 0.25D), 0.0D, 0.0D);
            double expSmear = NoiseMath.sampleScalar(
                    perm, xo, yo, zo,
                    NoiseMath.wrap(64 * 0.25D),
                    NoiseMath.wrap(colY[i] * 0.125D),
                    NoiseMath.wrap(-48 * 0.25D), 8.0D, colY[i] * 0.125D);
            assertTrue(Math.abs(colNoSmear[i] - expNoSmear) <= 1e-12D,
                    "Column NoSmear mismatch at i=" + i + ": " + colNoSmear[i] + " vs " + expNoSmear);
            assertTrue(Math.abs(colSmear[i] - expSmear) <= 1e-12D,
                    "Column WithSmear mismatch at i=" + i + ": " + colSmear[i] + " vs " + expSmear);
        }

        double simdMs = (t1 - t0) / 1_000_000.0D;
        double scalarMs = (s1 - s0) / 1_000_000.0D;
        System.out.printf("[PASS] 1. SIMD Noise Parity (N=%d): maxErr=%.3e | simd=%.3f ms | scalar=%.3f ms%n",
                count, maxErr, simdMs, scalarMs);
    }
}
