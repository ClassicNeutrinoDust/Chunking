package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.noise.NativeAvx2;
import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import com.chunking.engine.worldgen.noise.NoiseStackAccess;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.LerpFunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.lang.foreign.MemorySegment;

// skip unused Lerp branches when alpha is all 0/1, or run masked AVX2
@Mixin(LerpFunction.Sampler.class)
public abstract class LerpSamplerMixin {
    @Shadow
    @Final
    private DensitySampler alpha;

    @Shadow
    @Final
    private DensitySampler first;

    @Shadow
    @Final
    private DensitySampler second;

    /**
     * @author Chunking
     * @reason Skip unused Lerp branch, fuse dual NoiseStack lerps in one native AVX2 call, direct float[] fallback.
     */
    @Overwrite
    public void sampleVolume(SamplerContext ctx, DensityBuffer outBuf, DensityVolume vol) {
        this.alpha.sampleVolume(ctx, outBuf, vol);
        float[] aVals = ((DensityBufferAccessor) outBuf).chunking$values();
        int size = outBuf.size();

        boolean allZero = true;
        boolean allOne = true;
        for (int i = 0; i < size; i++) {
            float a = aVals[i];
            if (a != 0.0F) allZero = false;
            if (a != 1.0F) allOne = false;
            if (!allZero && !allOne) break;
        }
        if (allZero) {
            this.first.sampleVolume(ctx, outBuf, vol);
            return;
        }
        if (allOne) {
            this.second.sampleVolume(ctx, outBuf, vol);
            return;
        }

        if (ModConfig.NATIVE_ACCELERATION && size <= 4096
                && NativeAvx2.hasLerpNoiseStackVolumeF32Kernel()
                && this.first instanceof NoiseFunction.Sampler ns1
                && this.second instanceof NoiseFunction.Sampler ns2
                && (Object) ns1.noise() instanceof NoiseStackAccess sa1
                && (Object) ns2.noise() instanceof NoiseStackAccess sa2
                && vol.sizeX() <= 64 && vol.sizeY() <= 512 && vol.sizeZ() <= 64) {
            MemorySegment p1 = sa1.chunking$getPackedF32();
            MemorySegment p2 = sa2.chunking$getPackedF32();
            if (p1 != null && p2 != null) {
                NativeAvx2.lerpNoiseStackVolumeF32(
                        p1, sa1.chunking$octaveCount(), ns1.xzScale(), ns1.yScale(),
                        p2, sa2.chunking$octaveCount(), ns2.xzScale(), ns2.yScale(),
                        vol.minBlockX(), vol.minBlockY(), vol.minBlockZ(),
                        vol.stepBlockX(), vol.stepBlockY(), vol.stepBlockZ(),
                        vol.sizeX(), vol.sizeY(), vol.sizeZ(),
                        aVals
                );
                return;
            }
        }

        try (ScopedDensityBuffer b1 = ctx.acquireBuffer(vol);
             ScopedDensityBuffer b2 = ctx.acquireBuffer(vol)) {
            this.first.sampleVolume(ctx, b1, vol);
            this.second.sampleVolume(ctx, b2, vol);
            float[] v1 = ((DensityBufferAccessor) b1).chunking$values();
            float[] v2 = ((DensityBufferAccessor) b2).chunking$values();
            for (int i = 0; i < size; i++) {
                float a = aVals[i];
                if (a == 0.0F) {
                    aVals[i] = v1[i];
                } else if (a == 1.0F) {
                    aVals[i] = v2[i];
                } else {
                    float f1 = v1[i];
                    aVals[i] = f1 + a * (v2[i] - f1);
                }
            }
        }
    }
}
