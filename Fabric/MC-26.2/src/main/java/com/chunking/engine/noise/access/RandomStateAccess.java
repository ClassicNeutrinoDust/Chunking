package com.chunking.engine.noise.access;

import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReferenceArray;

// Shared RandomState caches for preliminary surface levels, border noise slices, and base heights.
public interface RandomStateAccess {
    int BORDER_SLICE_CACHE_SIZE =
            Runtime.getRuntime().availableProcessors() >= 8 ? 16384 : 8192;
    int BORDER_SLICE_CACHE_MASK = BORDER_SLICE_CACHE_SIZE - 1;
    int CLIENT_BORDER_SLICE_CACHE_SIZE = 4096;
    int COLUMN_SLICE_CACHE_SIZE = 4096;

    int BASE_HEIGHT_CACHE_SIZE = 16384;
    int BASE_HEIGHT_CACHE_MASK = BASE_HEIGHT_CACHE_SIZE - 1;
    int CLIENT_BASE_HEIGHT_CACHE_SIZE = 16384;
    int BASE_HEIGHT_MISS = Integer.MIN_VALUE;

    final class BorderSliceSlab {
        public static final int MAX_SLICE_LEN = 80;
        private static final int SLOTS_PER_STRIPE = 128;
        private static final int SLOT_MASK = SLOTS_PER_STRIPE - 1;

        private final java.util.concurrent.atomic.AtomicLongArray[] seqs;
        private final long[][] keys;
        private final int[][] meta;
        private final double[][] values;
        private final int stripeMask;

        public BorderSliceSlab(int totalSlots) {
            int stripes = Math.max(1, Integer.highestOneBit(Math.max(1, totalSlots / SLOTS_PER_STRIPE)));
            this.stripeMask = stripes - 1;
            this.seqs = new java.util.concurrent.atomic.AtomicLongArray[stripes];
            this.keys = new long[stripes][];
            this.meta = new int[stripes][];
            this.values = new double[stripes][];
            for (int i = 0; i < stripes; i++) {
                this.seqs[i] = new java.util.concurrent.atomic.AtomicLongArray(SLOTS_PER_STRIPE);
                this.keys[i] = new long[SLOTS_PER_STRIPE];
                this.meta[i] = new int[SLOTS_PER_STRIPE * 3];
                this.values[i] = new double[SLOTS_PER_STRIPE * MAX_SLICE_LEN];
            }
        }

        public boolean lookup(long key, int count, int minYCell, int cellHeight, double[] out) {
            if (count <= 0 || count > MAX_SLICE_LEN) {
                return false;
            }
            long mixed = it.unimi.dsi.fastutil.HashCommon.mix(key);
            int st = ((int) mixed) & this.stripeMask;
            int slot = ((int) (mixed >>> 16)) & SLOT_MASK;
            java.util.concurrent.atomic.AtomicLongArray seq = this.seqs[st];
            long s1 = seq.getAcquire(slot);
            if ((s1 & 1L) != 0L || s1 == 0L) {
                return false;
            }
            if (this.keys[st][slot] != key) {
                return false;
            }
            int mBase = slot * 3;
            int[] m = this.meta[st];
            if (m[mBase] != count || m[mBase + 1] != minYCell || m[mBase + 2] != cellHeight) {
                return false;
            }
            System.arraycopy(this.values[st], slot * MAX_SLICE_LEN, out, 0, count);
            java.lang.invoke.VarHandle.loadLoadFence();
            long s2 = seq.getAcquire(slot);
            return s1 == s2;
        }

        public void store(long key, int count, int minYCell, int cellHeight, double[] src) {
            if (count <= 0 || count > MAX_SLICE_LEN) {
                return;
            }
            long mixed = it.unimi.dsi.fastutil.HashCommon.mix(key);
            int st = ((int) mixed) & this.stripeMask;
            int slot = ((int) (mixed >>> 16)) & SLOT_MASK;
            java.util.concurrent.atomic.AtomicLongArray seq = this.seqs[st];
            long s1 = seq.getAcquire(slot);
            if ((s1 & 1L) != 0L) {
                return;
            }
            int mBase = slot * 3;
            int[] m = this.meta[st];
            if (s1 != 0L && this.keys[st][slot] == key
                    && m[mBase] == count && m[mBase + 1] == minYCell && m[mBase + 2] == cellHeight) {
                return;
            }
            if (!seq.compareAndSet(slot, s1, s1 + 1L)) {
                return;
            }
            this.keys[st][slot] = key;
            m[mBase] = count;
            m[mBase + 1] = minYCell;
            m[mBase + 2] = cellHeight;
            System.arraycopy(src, 0, this.values[st], slot * MAX_SLICE_LEN, count);
            seq.setRelease(slot, s1 + 2L);
        }
    }

    record BorderSliceEntry(long key, int count, int minYCell, int cellHeight, double[] values) {}

    record BaseHeightEntry(int x, int z, int typeOrd, int minY, int height, int value) {}

    AtomicLongArray chunking$prelimSurfaceCache();

    default BorderSliceSlab chunking$borderSliceSlab() {
        return null;
    }

    default BorderSliceSlab chunking$columnSliceSlab() {
        return null;
    }

    default AtomicReferenceArray<BorderSliceEntry> chunking$borderSliceCache() {
        return null;
    }

    default AtomicReferenceArray<BorderSliceEntry> chunking$columnSliceCache() {
        return null;
    }

    default AtomicReferenceArray<BaseHeightEntry> chunking$baseHeightCache() {
        return null;
    }

    default boolean[] chunking$getOreInterpolatorMask() {
        return null;
    }

    default void chunking$setOreInterpolatorMask(boolean[] mask) {}

    static int baseHeightSlot(int x, int z, int typeOrd, int minY, int height) {
        return baseHeightSlot(x, z, typeOrd, minY, height, BASE_HEIGHT_CACHE_MASK);
    }

    static int baseHeightSlot(int x, int z, int typeOrd, int minY, int height, int mask) {
        int h = x * 73856093 ^ z * 19349663 ^ typeOrd * 83492791
                ^ minY * 0x9E3779B9 ^ height * 0x85EBCA6B;
        h ^= (h >>> 16);
        return h & mask;
    }

    static int lookupBaseHeight(
            AtomicReferenceArray<BaseHeightEntry> cache,
            int x,
            int z,
            int typeOrd,
            int minY,
            int height
    ) {
        if (cache == null) {
            return BASE_HEIGHT_MISS;
        }
        BaseHeightEntry e = cache.getAcquire(baseHeightSlot(x, z, typeOrd, minY, height, cache.length() - 1));
        if (e != null && e.x == x && e.z == z && e.typeOrd == typeOrd
                && e.minY == minY && e.height == height) {
            return e.value;
        }
        return BASE_HEIGHT_MISS;
    }

    static void storeBaseHeight(
            AtomicReferenceArray<BaseHeightEntry> cache,
            int x,
            int z,
            int typeOrd,
            int minY,
            int height,
            int value
    ) {
        if (cache == null || value == BASE_HEIGHT_MISS) {
            return;
        }
        cache.setRelease(
                baseHeightSlot(x, z, typeOrd, minY, height, cache.length() - 1),
                new BaseHeightEntry(x, z, typeOrd, minY, height, value)
        );
    }
}
