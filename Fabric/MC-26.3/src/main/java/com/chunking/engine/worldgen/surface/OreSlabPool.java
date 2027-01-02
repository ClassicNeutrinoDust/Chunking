package com.chunking.engine.worldgen.surface;

// Per-thread pool of 16-block-tall (4096-float) ore vein density slabs.
// Eliminates Arrays.copyOf(vals, 4096) (32-96 KB/chunk) during ChunkTerrainBuilder.fillChunk.
public final class OreSlabPool {
    private static final int SLAB_LEN = 4096;
    private static final int MAX_POOLED = 8;

    private static final class Pool {
        final float[][] slabs = new float[MAX_POOLED][];
        int freeTop;
        final float[][] rented = new float[MAX_POOLED][];
        int rentedCount;

        float[] copyFrom(float[] src) {
            if (this.rentedCount >= MAX_POOLED) {
                return src.clone();
            }
            float[] dst;
            if (this.freeTop > 0) {
                dst = this.slabs[--this.freeTop];
            } else {
                dst = new float[SLAB_LEN];
            }
            System.arraycopy(src, 0, dst, 0, SLAB_LEN);
            this.rented[this.rentedCount++] = dst;
            return dst;
        }

        void releaseAll() {
            int n = this.rentedCount;
            if (n == 0) {
                return;
            }
            for (int i = 0; i < n; i++) {
                float[] slab = this.rented[i];
                this.rented[i] = null;
                if (this.freeTop < MAX_POOLED) {
                    this.slabs[this.freeTop++] = slab;
                }
            }
            this.rentedCount = 0;
        }
    }

    private static final ThreadLocal<Pool> POOL = ThreadLocal.withInitial(Pool::new);
    private static final ThreadLocal<Boolean> ACTIVE = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private OreSlabPool() {}

    public static void beginChunk() {
        ACTIVE.set(Boolean.TRUE);
    }

    public static float[] copySlab(float[] src, int volSize) {
        if (volSize == SLAB_LEN && Boolean.TRUE.equals(ACTIVE.get())) {
            return POOL.get().copyFrom(src);
        }
        return java.util.Arrays.copyOf(src, volSize);
    }

    public static void endChunk() {
        if (Boolean.TRUE.equals(ACTIVE.get())) {
            ACTIVE.set(Boolean.FALSE);
            POOL.get().releaseAll();
        }
    }
}
