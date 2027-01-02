package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import com.chunking.engine.worldgen.noise.GradientSamplerAccess;
import net.minecraft.core.Direction;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.Arrays;

// cache-friendly column copy for Y-axis gradients instead of Y-outer strided writes
@Mixin(targets = "net.minecraft.world.level.levelgen.densityfunction.generator.GradientFunction$ClampedSampler")
public abstract class GradientClampedSamplerMixin implements GradientSamplerAccess {
    @Shadow
    @Final
    private Direction.Axis axis;

    @Shadow
    public abstract float compute(int coord);

    @Unique
    private static final ThreadLocal<float[]> CHUNKING$Y_COL = ThreadLocal.withInitial(() -> new float[512]);

    @Override
    public Direction.Axis chunking$axis() {
        return this.axis;
    }

    @Override
    public float chunking$compute(int coord) {
        return this.compute(coord);
    }

    /**
     * @author Chunking
     * @reason Precompute Y gradient once and System.arraycopy across columns instead of Y-outer strided writes.
     */
    @Overwrite
    public void sampleVolume(SamplerContext ctx, DensityBuffer outBuf, DensityVolume vol) {
        float[] dst = ((DensityBufferAccessor) outBuf).chunking$values();
        int sizeX = vol.sizeX();
        int sizeY = vol.sizeY();
        int sizeZ = vol.sizeZ();
        switch (this.axis) {
            case Y -> {
                int minBY = vol.minBlockY();
                int stepY = vol.stepBlockY();
                int cols = sizeX * sizeZ;
                if (sizeY == 1) {
                    Arrays.fill(dst, 0, cols, this.compute(minBY));
                    return;
                }
                float[] yCol = CHUNKING$Y_COL.get();
                if (yCol.length < sizeY) {
                    yCol = new float[sizeY];
                    CHUNKING$Y_COL.set(yCol);
                }
                for (int yi = 0; yi < sizeY; yi++) {
                    yCol[yi] = this.compute(minBY + yi * stepY);
                }
                for (int c = 0; c < cols; c++) {
                    System.arraycopy(yCol, 0, dst, c * sizeY, sizeY);
                }
            }
            case X -> {
                int minBX = vol.minBlockX();
                int stepX = vol.stepBlockX();
                int strideZ = sizeX * sizeY;
                for (int xi = 0; xi < sizeX; xi++) {
                    float v = this.compute(minBX + xi * stepX);
                    int xOff = xi * sizeY;
                    for (int zi = 0; zi < sizeZ; zi++) {
                        int base = zi * strideZ + xOff;
                        Arrays.fill(dst, base, base + sizeY, v);
                    }
                }
            }
            case Z -> {
                int minBZ = vol.minBlockZ();
                int stepZ = vol.stepBlockZ();
                int strideZ = sizeX * sizeY;
                for (int zi = 0; zi < sizeZ; zi++) {
                    float v = this.compute(minBZ + zi * stepZ);
                    int base = zi * strideZ;
                    Arrays.fill(dst, base, base + strideZ, v);
                }
            }
        }
    }
}
