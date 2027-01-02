package com.chunking.engine.worldgen.mixin.surface;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.HotPathAudit;
import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import com.chunking.engine.worldgen.mixin.accessor.random.XoroshiroPositionalAccessor;
import com.chunking.engine.worldgen.noise.NoiseStackAccess;
import com.chunking.engine.worldgen.random.XoroshiroAccess;
import com.chunking.engine.worldgen.surface.MaterialSystemAccess;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.material.MaterialSystem;
import net.minecraft.world.level.levelgen.synth.Noise;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

// Batches 16x16 surface noise once per chunk via AVX2 and reuses a thread-local XoroshiroRandomSource.
@Mixin(MaterialSystem.class)
public abstract class MaterialSystemMixin implements MaterialSystemAccess {
    @Shadow
    @Final
    private PositionalRandomFactory noiseRandom;

    @Shadow
    @Final
    private Noise surfaceNoise;

    @Unique
    private static final class SurfaceScratch {
        final XoroshiroRandomSource depthRng = new XoroshiroRandomSource(0L, 0L);
        final DensityBuffer surfNoiseBuf = DensityBuffer.createUnpooled(256);
        final float[] vals = new float[256];
        final long[] computedMask = new long[4];
        Object owner;
        int chunkX;
        int chunkZ;
        boolean active;
        boolean prefilled;
    }

    @Unique
    private static final ThreadLocal<SurfaceScratch> CHUNKING$SCRATCH =
            ThreadLocal.withInitial(SurfaceScratch::new);

    @Override
    public int chunking$beginChunkSurfaceNoise(int minBX, int minBZ) {
        if (!ModConfig.FAST_SURFACE_RULES) {
            return -8;
        }
        SurfaceScratch scratch = CHUNKING$SCRATCH.get();
        scratch.owner = this;
        scratch.chunkX = minBX >> 4;
        scratch.chunkZ = minBZ >> 4;
        scratch.active = true;
        if (this.surfaceNoise instanceof NoiseStackAccess nsa) {
            DensityVolume vol = new DensityVolume(16, 1, 16, minBX, 0, minBZ);
            if (nsa.chunking$writeToVolume(scratch.surfNoiseBuf, vol, 1.0D, 0.0D, 1.0F)) {
                scratch.prefilled = true;
                if (HotPathAudit.ENABLED) {
                    HotPathAudit.SURFACE_NOISE_BATCH_HITS.increment();
                }
                float[] sVals = ((DensityBufferAccessor) scratch.surfNoiseBuf).chunking$values();
                float minS = Float.POSITIVE_INFINITY;
                for (int i = 0; i < 256; i++) {
                    float v = sVals[i];
                    if (v < minS) {
                        minS = v;
                    }
                }
                return Float.isFinite(minS) ? Mth.floor(minS * 2.75D + 3.0D) - 1 : -8;
            }
        }
        scratch.prefilled = false;
        scratch.computedMask[0] = 0L;
        scratch.computedMask[1] = 0L;
        scratch.computedMask[2] = 0L;
        scratch.computedMask[3] = 0L;
        return -8;
    }

    @Override
    public void chunking$endChunkSurfaceNoise() {
        SurfaceScratch scratch = CHUNKING$SCRATCH.get();
        scratch.active = false;
        scratch.prefilled = false;
        scratch.owner = null;
    }

    /**
     * @author Chunking
     * @reason Use batched 16x16 surface noise cache and zero-alloc thread-local XoroshiroRandomSource.
     */
    @Overwrite
    protected int getSurfaceDepth(int x, int z) {
        double d;
        double rand;
        if (ModConfig.FAST_SURFACE_RULES) {
            SurfaceScratch scratch = CHUNKING$SCRATCH.get();
            if (scratch.active && scratch.owner == this
                    && (x >> 4) == scratch.chunkX && (z >> 4) == scratch.chunkZ) {
                int lx = x & 15;
                int lz = z & 15;
                if (scratch.prefilled) {
                    // DensityVolume(16, 1, 16) X-major layout is (lx * 16 + lz)
                    d = ((DensityBufferAccessor) scratch.surfNoiseBuf).chunking$values()[(lx << 4) | lz];
                } else {
                    int idx = (lz << 4) | lx;
                    int word = idx >>> 6;
                    long bit = 1L << (idx & 63);
                    if ((scratch.computedMask[word] & bit) != 0L) {
                        d = scratch.vals[idx];
                    } else {
                        float fv = this.surfaceNoise.get(x, 0.0D, z);
                        scratch.vals[idx] = fv;
                        scratch.computedMask[word] |= bit;
                        d = fv;
                    }
                }
            } else {
                d = this.surfaceNoise.get(x, 0.0D, z);
            }
            if (this.noiseRandom instanceof XoroshiroPositionalAccessor xoro) {
                XoroshiroRandomSource rng = scratch.depthRng;
                long lo = Mth.getSeed(x, 0, z) ^ xoro.chunking$getSeedLo();
                long hi = xoro.chunking$getSeedHi();
                ((XoroshiroAccess) rng).chunking$reset128(lo, hi);
                rand = rng.nextDouble();
            } else {
                rand = this.noiseRandom.at(x, 0, z).nextDouble();
            }
        } else {
            d = this.surfaceNoise.get(x, 0.0D, z);
            rand = this.noiseRandom.at(x, 0, z).nextDouble();
        }
        return (int) (d * 2.75D + 3.0D + rand * 0.25D);
    }
}
