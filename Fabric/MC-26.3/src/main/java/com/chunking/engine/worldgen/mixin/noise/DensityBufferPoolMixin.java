package com.chunking.engine.worldgen.mixin.noise;

import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;

// Parallel int[] caps + ScopedDensityBuffer[] avoids list indirection in
@Mixin(DensityBufferPool.class)
public abstract class DensityBufferPoolMixin {
    @Shadow
    @Final
    private int maxAge;

    @Shadow
    private boolean lambda$garbageCollect$0(ScopedDensityBuffer buf) {
        throw new AssertionError();
    }

    @Unique
    private ScopedDensityBuffer[] chunking$pool;

    @Unique
    private int[] chunking$caps;

    @Unique
    private int chunking$count;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void chunking$initPool(CallbackInfo ci) {
        this.chunking$pool = new ScopedDensityBuffer[16];
        this.chunking$caps = new int[16];
        this.chunking$count = 0;
    }

    /**
     * @author Chunking
     * @reason Scan contiguous int[] capacities with O(1) swap-remove on acquire.
     */
    @Overwrite
    private ScopedDensityBuffer tryTakeBest(int minCap, int maxCap) {
        int n = this.chunking$count;
        if (n == 0) {
            return null;
        }
        int[] caps = this.chunking$caps;
        ScopedDensityBuffer[] pool = this.chunking$pool;
        int bestIdx = -1;
        int bestCap = maxCap + 1;
        for (int i = n - 1; i >= 0; i--) {
            int cap = caps[i];
            if (cap == minCap) {
                ScopedDensityBuffer buf = pool[i];
                int last = n - 1;
                if (i != last) {
                    pool[i] = pool[last];
                    caps[i] = caps[last];
                }
                pool[last] = null;
                this.chunking$count = last;
                return buf;
            }
            if (cap > minCap && cap < bestCap) {
                bestIdx = i;
                bestCap = cap;
            }
        }
        if (bestIdx < 0) {
            return null;
        }
        ScopedDensityBuffer best = pool[bestIdx];
        int last = n - 1;
        if (bestIdx != last) {
            pool[bestIdx] = pool[last];
            caps[bestIdx] = caps[last];
        }
        pool[last] = null;
        this.chunking$count = last;
        return best;
    }

    /**
     * @author Chunking
     * @reason Append directly to parallel arrays instead of ArrayList.
     */
    @Overwrite
    public void release(ScopedDensityBuffer buf) {
        int n = this.chunking$count;
        ScopedDensityBuffer[] pool = this.chunking$pool;
        int[] caps = this.chunking$caps;
        if (n == pool.length) {
            int next = n << 1;
            pool = Arrays.copyOf(pool, next);
            caps = Arrays.copyOf(caps, next);
            this.chunking$pool = pool;
            this.chunking$caps = caps;
        }
        pool[n] = buf;
        caps[n] = buf.capacity();
        this.chunking$count = n + 1;
    }

    /**
     * @author Chunking
     * @reason Compact expired entries in place on parallel arrays.
     */
    @Overwrite
    public void garbageCollect() {
        int n = this.chunking$count;
        if (n == 0) {
            return;
        }
        ScopedDensityBuffer[] pool = this.chunking$pool;
        int[] caps = this.chunking$caps;
        int w = 0;
        for (int i = 0; i < n; i++) {
            ScopedDensityBuffer buf = pool[i];
            if (!this.lambda$garbageCollect$0(buf)) {
                pool[w] = buf;
                caps[w] = caps[i];
                w++;
            }
        }
        if (w < n) {
            Arrays.fill(pool, w, n, null);
            this.chunking$count = w;
        }
    }

    /**
     * @author Chunking
     * @reason Clear parallel arrays directly.
     */
    @Overwrite
    public void clear() {
        int n = this.chunking$count;
        if (n > 0) {
            Arrays.fill(this.chunking$pool, 0, n, null);
            this.chunking$count = 0;
        }
    }

    /**
     * @author Chunking
     * @reason Return direct parallel array count.
     */
    @Overwrite
    int size() {
        return this.chunking$count;
    }

    /**
     * @author Chunking
     * @reason Return direct parallel array emptiness.
     */
    @Overwrite
    public boolean isEmpty() {
        return this.chunking$count == 0;
    }
}
