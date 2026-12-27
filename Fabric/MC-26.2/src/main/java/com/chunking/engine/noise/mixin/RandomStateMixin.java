package com.chunking.engine.noise.mixin;

import com.chunking.engine.noise.access.RandomStateAccess;
import com.chunking.engine.base.config.ModConfig;
import net.minecraft.world.level.levelgen.RandomState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReferenceArray;

// Shared non-blocking caches on RandomState for preliminary surface levels, border noise slices, and
// base heights.
@Mixin(RandomState.class)
public abstract class RandomStateMixin implements RandomStateAccess {
    @Unique
    private volatile AtomicLongArray chunking$prelimSurfaceCache;

    @Unique
    private volatile BorderSliceSlab chunking$borderSliceSlab;

    @Unique
    private volatile BorderSliceSlab chunking$columnSliceSlab;

    @Unique
    private volatile AtomicReferenceArray<BorderSliceEntry> chunking$borderSliceCache;

    @Unique
    private volatile AtomicReferenceArray<BorderSliceEntry> chunking$columnSliceCache;

    @Unique
    private volatile AtomicReferenceArray<BaseHeightEntry> chunking$baseHeightCache;

    @Unique
    private volatile boolean[] chunking$oreInterpolatorMask;

    @Override
    public AtomicLongArray chunking$prelimSurfaceCache() {
        AtomicLongArray cache = this.chunking$prelimSurfaceCache;
        if (cache == null) {
            synchronized (this) {
                cache = this.chunking$prelimSurfaceCache;
                if (cache == null) {
                    cache = new AtomicLongArray(16384);
                    this.chunking$prelimSurfaceCache = cache;
                }
            }
        }
        return cache;
    }

    @Override
    public BorderSliceSlab chunking$borderSliceSlab() {
        BorderSliceSlab slab = this.chunking$borderSliceSlab;
        if (slab == null) {
            synchronized (this) {
                slab = this.chunking$borderSliceSlab;
                if (slab == null) {
                    int size = ModConfig.isClientEnvironment() ? CLIENT_BORDER_SLICE_CACHE_SIZE : BORDER_SLICE_CACHE_SIZE;
                    slab = new BorderSliceSlab(size);
                    this.chunking$borderSliceSlab = slab;
                }
            }
        }
        return slab;
    }

    @Override
    public BorderSliceSlab chunking$columnSliceSlab() {
        BorderSliceSlab slab = this.chunking$columnSliceSlab;
        if (slab == null) {
            synchronized (this) {
                slab = this.chunking$columnSliceSlab;
                if (slab == null) {
                    slab = new BorderSliceSlab(COLUMN_SLICE_CACHE_SIZE);
                    this.chunking$columnSliceSlab = slab;
                }
            }
        }
        return slab;
    }

    @Override
    public AtomicReferenceArray<BorderSliceEntry> chunking$borderSliceCache() {
        AtomicReferenceArray<BorderSliceEntry> cache = this.chunking$borderSliceCache;
        if (cache == null) {
            synchronized (this) {
                cache = this.chunking$borderSliceCache;
                if (cache == null) {
                    int size = ModConfig.isClientEnvironment() ? CLIENT_BORDER_SLICE_CACHE_SIZE : BORDER_SLICE_CACHE_SIZE;
                    cache = new AtomicReferenceArray<>(size);
                    this.chunking$borderSliceCache = cache;
                }
            }
        }
        return cache;
    }

    @Override
    public AtomicReferenceArray<BorderSliceEntry> chunking$columnSliceCache() {
        AtomicReferenceArray<BorderSliceEntry> cache = this.chunking$columnSliceCache;
        if (cache == null) {
            synchronized (this) {
                cache = this.chunking$columnSliceCache;
                if (cache == null) {
                    cache = new AtomicReferenceArray<>(COLUMN_SLICE_CACHE_SIZE);
                    this.chunking$columnSliceCache = cache;
                }
            }
        }
        return cache;
    }

    @Override
    public AtomicReferenceArray<BaseHeightEntry> chunking$baseHeightCache() {
        AtomicReferenceArray<BaseHeightEntry> cache = this.chunking$baseHeightCache;
        if (cache == null) {
            synchronized (this) {
                cache = this.chunking$baseHeightCache;
                if (cache == null) {
                    int size = ModConfig.isClientEnvironment() ? CLIENT_BASE_HEIGHT_CACHE_SIZE : BASE_HEIGHT_CACHE_SIZE;
                    cache = new AtomicReferenceArray<>(size);
                    this.chunking$baseHeightCache = cache;
                }
            }
        }
        return cache;
    }

    @Override
    public boolean[] chunking$getOreInterpolatorMask() {
        return this.chunking$oreInterpolatorMask;
    }

    @Override
    public void chunking$setOreInterpolatorMask(boolean[] mask) {
        this.chunking$oreInterpolatorMask = mask;
    }
}
