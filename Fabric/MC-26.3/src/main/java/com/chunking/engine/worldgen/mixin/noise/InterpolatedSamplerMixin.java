package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Arrays;

// fillCell with uniform-cell fast path and ILP-friendly 4x8x4 unroll
@Mixin(targets = "net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction$Sampler")
public abstract class InterpolatedSamplerMixin {
    @Shadow
    @Final
    private int cellSizeXz;

    @Shadow
    @Final
    private int cellSizeY;

    @Shadow
    @Final
    private float cellSizeXzInv;

    @Shadow
    @Final
    private float cellSizeYInv;

    /**
     * @author Chunking
     * @reason Direct float[] writes, uniform-cell Arrays.fill, and parallelized 4x8x4 trilinear unroll.
     */
    @Overwrite
    private void fillCell(
            DensityBuffer targetBuf,
            DensityVolume targetVol,
            DensityVolume coarseVol,
            int cx,
            int cy,
            int cz,
            float v000,
            float v100,
            float v010,
            float v110,
            float v001,
            float v101,
            float v011,
            float v111
    ) {
        int xBase = coarseVol.blockX(cx) - targetVol.minBlockX();
        int yBase = coarseVol.blockY(cy) - targetVol.minBlockY();
        int zBase = coarseVol.blockZ(cz) - targetVol.minBlockZ();

        int startX = Math.max(0, -xBase);
        int startY = Math.max(0, -yBase);
        int startZ = Math.max(0, -zBase);
        int endX = Math.min(this.cellSizeXz, targetVol.sizeX() - xBase) - 1;
        int endY = Math.min(this.cellSizeY, targetVol.sizeY() - yBase) - 1;
        int endZ = Math.min(this.cellSizeXz, targetVol.sizeZ() - zBase) - 1;

        if (startX > endX || startY > endY || startZ > endZ) {
            return;
        }

        float[] out = ((DensityBufferAccessor) targetBuf).chunking$values();
        int sizeY = targetVol.sizeY();
        int strideZ = targetVol.sizeX() * sizeY;

        if (v000 == v100 && v000 == v010 && v000 == v110
                && v000 == v001 && v000 == v101 && v000 == v011 && v000 == v111) {
            int lenY = endY - startY + 1;
            int yOff = yBase + startY;
            for (int dz = startZ; dz <= endZ; dz++) {
                int zOff = (zBase + dz) * strideZ + yOff;
                for (int dx = startX; dx <= endX; dx++) {
                    int idx = zOff + (xBase + dx) * sizeY;
                    Arrays.fill(out, idx, idx + lenY, v000);
                }
            }
            return;
        }

        if (this.cellSizeXz == 4 && this.cellSizeY == 8
                && startX == 0 && endX == 3 && startY == 0 && endY == 7 && startZ == 0 && endZ == 3) {
            int baseIdx = zBase * strideZ + xBase * sizeY + yBase;
            float d00z = (v001 - v000) * 0.25F;
            float d01z = (v011 - v010) * 0.25F;
            float d10z = (v101 - v100) * 0.25F;
            float d11z = (v111 - v110) * 0.25F;
            for (int dz = 0; dz < 4; dz++) {
                float c00 = v000 + d00z * dz;
                float c01 = v010 + d01z * dz;
                float c10 = v100 + d10z * dz;
                float c11 = v110 + d11z * dz;
                float dbx = (c10 - c00) * 0.25F;
                float dtx = (c11 - c01) * 0.25F;
                int zIdx = baseIdx + dz * strideZ;
                for (int dx = 0; dx < 4; dx++) {
                    float bottom = c00 + dbx * dx;
                    float top = c01 + dtx * dx;
                    float s1 = (top - bottom) * 0.125F;
                    float s2 = s1 + s1;
                    float s3 = s2 + s1;
                    float mid = bottom + s2 + s2;
                    int idx = zIdx + dx * sizeY;
                    out[idx] = bottom;
                    out[idx + 1] = bottom + s1;
                    out[idx + 2] = bottom + s2;
                    out[idx + 3] = bottom + s3;
                    out[idx + 4] = mid;
                    out[idx + 5] = mid + s1;
                    out[idx + 6] = mid + s2;
                    out[idx + 7] = mid + s3;
                }
            }
            return;
        }

        float xzInv = this.cellSizeXzInv;
        float yInv = this.cellSizeYInv;
        int yOff = yBase + startY;
        for (int dz = startZ; dz <= endZ; dz++) {
            float tz = dz * xzInv;
            float c00 = Mth.lerp(tz, v000, v001);
            float c01 = Mth.lerp(tz, v010, v011);
            float c10 = Mth.lerp(tz, v100, v101);
            float c11 = Mth.lerp(tz, v110, v111);
            int zOff = (zBase + dz) * strideZ + yOff;
            for (int dx = startX; dx <= endX; dx++) {
                float tx = dx * xzInv;
                float bottom = Mth.lerp(tx, c00, c10);
                float top = Mth.lerp(tx, c01, c11);
                float dyStep = (top - bottom) * yInv;
                float val = bottom + dyStep * startY;
                int idx = zOff + (xBase + dx) * sizeY;
                for (int dy = startY; dy <= endY; dy++) {
                    out[idx++] = val;
                    val += dyStep;
                }
            }
        }
    }
}
