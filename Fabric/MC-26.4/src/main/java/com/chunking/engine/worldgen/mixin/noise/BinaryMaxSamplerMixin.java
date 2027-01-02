package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

// shrinking-bound Y-crop when sizeY >= 32, early-break scan for smaller volumes
@Mixin(BinaryFunction.MaxSampler.class)
public abstract class BinaryMaxSamplerMixin {
    @Shadow
    @Final
    private DensitySampler left;

    @Shadow
    @Final
    private DensitySampler right;

    @Shadow
    @Final
    private float rightMaxValue;

    /**
     * @author Chunking
     * @reason Skip or Y-crop right.sampleVolume when left >= rightMaxValue.
     */
    @Overwrite
    public void sampleVolume(SamplerContext ctx, DensityBuffer outBuf, DensityVolume vol) {
        this.left.sampleVolume(ctx, outBuf, vol);
        float[] lVals = ((DensityBufferAccessor) outBuf).chunking$values();
        int sizeX = vol.sizeX();
        int sizeY = vol.sizeY();
        int sizeZ = vol.sizeZ();
        int cols = sizeX * sizeZ;
        int size = cols * sizeY;
        float rMax = this.rightMaxValue;
        if (sizeY < 32) {
            boolean need = false;
            for (int i = 0; i < size; i++) {
                if (!(lVals[i] >= rMax)) { need = true; break; }
            }
            if (!need) return;
            try (ScopedDensityBuffer rBuf = ctx.acquireBuffer(vol)) {
                this.right.sampleVolume(ctx, rBuf, vol);
                float[] rVals = ((DensityBufferAccessor) rBuf).chunking$values();
                for (int i = 0; i < size; i++) {
                    float rv = rVals[i];
                    if (rv > lVals[i]) lVals[i] = rv;
                }
            }
            return;
        }
        int minY = sizeY;
        int maxY = -1;
        for (int c = 0; c < cols; c++) {
            int base = c * sizeY;
            for (int yi = 0; yi < minY; yi++) {
                if (!(lVals[base + yi] >= rMax)) { minY = yi; break; }
            }
            for (int yi = sizeY - 1; yi > maxY; yi--) {
                if (!(lVals[base + yi] >= rMax)) { maxY = yi; break; }
            }
            if (minY == 0 && maxY == sizeY - 1) break;
        }
        if (maxY < 0) return;
        int spanY = maxY - minY + 1;
        if (spanY < sizeY) {
            DensityVolume subVol = new DensityVolume(
                    sizeX, spanY, sizeZ,
                    vol.minBlockX(), vol.minBlockY() + minY * vol.stepBlockY(), vol.minBlockZ(),
                    vol.stepBlockX(), vol.stepBlockY(), vol.stepBlockZ()
            );
            try (ScopedDensityBuffer rBuf = ctx.acquireBuffer(subVol)) {
                this.right.sampleVolume(ctx, rBuf, subVol);
                float[] rVals = ((DensityBufferAccessor) rBuf).chunking$values();
                for (int c = 0; c < cols; c++) {
                    int lBase = c * sizeY;
                    int rBase = c * spanY;
                    for (int yi = minY; yi <= maxY; yi++) {
                        float rv = rVals[rBase + (yi - minY)];
                        if (rv > lVals[lBase + yi]) lVals[lBase + yi] = rv;
                    }
                }
            }
            return;
        }
        try (ScopedDensityBuffer rBuf = ctx.acquireBuffer(vol)) {
            this.right.sampleVolume(ctx, rBuf, vol);
            float[] rVals = ((DensityBufferAccessor) rBuf).chunking$values();
            for (int i = 0; i < size; i++) {
                float rv = rVals[i];
                if (rv > lVals[i]) lVals[i] = rv;
            }
        }
    }
}
