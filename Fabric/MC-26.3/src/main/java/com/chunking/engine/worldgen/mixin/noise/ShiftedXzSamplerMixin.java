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
import net.minecraft.world.level.levelgen.synth.Noise;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.lang.foreign.MemorySegment;

// evaluate ShiftedXzSampler in one native C++ downcall for NoiseStack$Perlin
@Mixin(NoiseFunction.ShiftedXzSampler.class)
public abstract class ShiftedXzSamplerMixin {
    @Shadow
    @Final
    private DensitySampler shiftX;

    @Shadow
    @Final
    private DensitySampler shiftZ;

    @Shadow
    @Final
    private Noise noise;

    @Shadow
    @Final
    private double xzScale;

    @Shadow
    @Final
    private double yScale;

    /**
     * @author Chunking
     * @reason Single native downcall eliminates per-voxel virtual Noise.get overhead in ShiftedXzSampler.
     */
    @Overwrite
    public void sampleVolume(SamplerContext ctx, DensityBuffer outBuf, DensityVolume vol) {
        this.shiftX.sampleVolume(ctx, outBuf, vol);
        float[] sxVals = ((DensityBufferAccessor) outBuf).chunking$values();
        try (ScopedDensityBuffer szBuf = ctx.acquireBuffer(vol)) {
            this.shiftZ.sampleVolume(ctx, szBuf, vol);
            float[] szVals = ((DensityBufferAccessor) szBuf).chunking$values();
            int sizeX = vol.sizeX();
            int sizeY = vol.sizeY();
            int sizeZ = vol.sizeZ();

            if (ModConfig.NATIVE_ACCELERATION
                    && NativeAvx2.hasShiftedXzNoiseStackF32Kernel()
                    && (Object) this.noise instanceof NoiseStackAccess nsa) {
                MemorySegment packed = nsa.chunking$getPackedF32();
                if (packed != null) {
                    NativeAvx2.evalShiftedXzNoiseStackF32(
                            packed, nsa.chunking$octaveCount(),
                            sxVals, szVals,
                            vol.minBlockX(), vol.minBlockY(), vol.minBlockZ(),
                            vol.stepBlockX(), vol.stepBlockY(), vol.stepBlockZ(),
                            sizeX, sizeY, sizeZ,
                            this.xzScale, this.yScale,
                            sxVals
                    );
                    return;
                }
            }

            double xzs = this.xzScale;
            double ys = this.yScale;
            int minBX = vol.minBlockX();
            int minBY = vol.minBlockY();
            int minBZ = vol.minBlockZ();
            int stepX = vol.stepBlockX();
            int stepY = vol.stepBlockY();
            int stepZ = vol.stepBlockZ();
            Noise n = this.noise;
            int idx = 0;
            for (int zi = 0; zi < sizeZ; zi++) {
                double bz = (minBZ + zi * stepZ) * xzs;
                for (int xi = 0; xi < sizeX; xi++) {
                    double bx = (minBX + xi * stepX) * xzs;
                    for (int yi = 0; yi < sizeY; yi++) {
                        sxVals[idx] = n.get(bx + sxVals[idx], (minBY + yi * stepY) * ys, bz + szVals[idx]);
                        idx++;
                    }
                }
            }
        }
    }
}
