package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.op.upscale.UpscaleFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.upscale.Upscaler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Arrays;

// Direct float[] fast paths for linear/bilinear UpscaleFunction (replaces 26.3 InterpolatedSamplerMixin)
@Mixin(targets = "net.minecraft.world.level.levelgen.densityfunction.op.upscale.UpscaleFunction$Sampler")
public abstract class UpscaleFunctionSamplerMixin {
    @WrapOperation(
            method = "sampleAndUpscale",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/densityfunction/op/upscale/Upscaler;upscale(Lnet/minecraft/world/level/levelgen/densityfunction/op/upscale/Upscaler$Cache;Lnet/minecraft/world/level/levelgen/densityfunction/op/upscale/Upscaler$AxisPlan;Lnet/minecraft/world/level/levelgen/densityfunction/op/upscale/Upscaler$AxisPlan;Lnet/minecraft/world/level/levelgen/densityfunction/op/upscale/Upscaler$AxisPlan;Lnet/minecraft/world/level/levelgen/densityfunction/DensityBuffer;Lnet/minecraft/world/level/levelgen/densityfunction/DensityVolume;Lnet/minecraft/world/level/levelgen/densityfunction/DensityBuffer;Lnet/minecraft/world/level/levelgen/densityfunction/DensityVolume;)V"
            )
    )
    private void chunking$fastLinearUpscale(
            Upscaler.Cache cache,
            Upscaler.AxisPlan xPlan,
            Upscaler.AxisPlan yPlan,
            Upscaler.AxisPlan zPlan,
            DensityBuffer targetBuf,
            DensityVolume targetVol,
            DensityBuffer coarseBuf,
            DensityVolume coarseVol,
            Operation<Void> original
    ) {
        UpscaleFunction.Mode mx = xPlan.mode();
        UpscaleFunction.Mode my = yPlan.mode();
        UpscaleFunction.Mode mz = zPlan.mode();
        if (mx == UpscaleFunction.Mode.INTERPOLATE_LINEAR
                && mz == UpscaleFunction.Mode.INTERPOLATE_LINEAR) {
            if (my == UpscaleFunction.Mode.INTERPOLATE_LINEAR) {
                chunking$upscaleTrilinear(xPlan, yPlan, zPlan, targetBuf, targetVol, coarseBuf, coarseVol);
                return;
            }
            if (my == UpscaleFunction.Mode.NEAREST_NEIGHBOR) {
                chunking$upscaleBilinearXz(xPlan, yPlan, zPlan, targetBuf, targetVol, coarseBuf, coarseVol);
                return;
            }
        }
        original.call(cache, xPlan, yPlan, zPlan, targetBuf, targetVol, coarseBuf, coarseVol);
    }

    @Unique
    private static void chunking$upscaleTrilinear(
            Upscaler.AxisPlan xPlan,
            Upscaler.AxisPlan yPlan,
            Upscaler.AxisPlan zPlan,
            DensityBuffer targetBuf,
            DensityVolume targetVol,
            DensityBuffer coarseBuf,
            DensityVolume coarseVol
    ) {
        float[] in = ((DensityBufferAccessor) coarseBuf).chunking$values();
        float[] out = ((DensityBufferAccessor) targetBuf).chunking$values();
        int csx = coarseVol.sizeX();
        int csy = coarseVol.sizeY();
        int csz = coarseVol.sizeZ();
        int cStrideX = csz * csy;

        int tsx = targetVol.sizeX();
        int tsy = targetVol.sizeY();
        int tsz = targetVol.sizeZ();
        int tStrideX = tsz * tsy;

        int cellX = xPlan.cellSize();
        int cellY = yPlan.cellSize();
        int cellZ = zPlan.cellSize();
        float invX = 1.0F / cellX;
        float invY = 1.0F / cellY;
        float invZ = 1.0F / cellZ;

        int outCountX = xPlan.cellOutputCount();
        int outCountY = yPlan.cellOutputCount();
        int outCountZ = zPlan.cellOutputCount();
        int minOutX = xPlan.minCellOutput();
        int minOutY = yPlan.minCellOutput();
        int minOutZ = zPlan.minCellOutput();
        int maxCx = csx - 1;
        int maxCy = csy - 1;
        int maxCz = csz - 1;

        for (int cx = 0; cx < outCountX; cx++) {
            int xBase = minOutX + cx * cellX;
            int startX = Math.max(0, -xBase);
            int endX = Math.min(cellX, tsx - xBase) - 1;
            if (startX > endX) continue;
            int cx0 = Math.min(cx, maxCx);
            int cx1 = Math.min(cx + 1, maxCx);
            int xOff0 = cx0 * cStrideX;
            int xOff1 = cx1 * cStrideX;

            for (int cz = 0; cz < outCountZ; cz++) {
                int zBase = minOutZ + cz * cellZ;
                int startZ = Math.max(0, -zBase);
                int endZ = Math.min(cellZ, tsz - zBase) - 1;
                if (startZ > endZ) continue;
                int cz0 = Math.min(cz, maxCz);
                int cz1 = Math.min(cz + 1, maxCz);
                int xz00 = xOff0 + cz0 * csy;
                int xz01 = xOff0 + cz1 * csy;
                int xz10 = xOff1 + cz0 * csy;
                int xz11 = xOff1 + cz1 * csy;

                for (int cy = 0; cy < outCountY; cy++) {
                    int yBase = minOutY + cy * cellY;
                    int startY = Math.max(0, -yBase);
                    int endY = Math.min(cellY, tsy - yBase) - 1;
                    if (startY > endY) continue;
                    int cy0 = Math.min(cy, maxCy);
                    int cy1 = Math.min(cy + 1, maxCy);

                    float v000 = in[xz00 + cy0];
                    float v010 = in[xz00 + cy1];
                    float v100 = in[xz10 + cy0];
                    float v110 = in[xz10 + cy1];
                    float v001 = in[xz01 + cy0];
                    float v011 = in[xz01 + cy1];
                    float v101 = in[xz11 + cy0];
                    float v111 = in[xz11 + cy1];

                    if (v000 == v100 && v000 == v010 && v000 == v110
                            && v000 == v001 && v000 == v101 && v000 == v011 && v000 == v111) {
                        int lenY = endY - startY + 1;
                        int yOff = yBase + startY;
                        for (int dx = startX; dx <= endX; dx++) {
                            int xOff = (xBase + dx) * tStrideX + yOff;
                            for (int dz = startZ; dz <= endZ; dz++) {
                                int idx = xOff + (zBase + dz) * tsy;
                                Arrays.fill(out, idx, idx + lenY, v000);
                            }
                        }
                        continue;
                    }

                    if (cellX == 4 && cellY == 8 && cellZ == 4
                            && startX == 0 && endX == 3
                            && startY == 0 && endY == 7
                            && startZ == 0 && endZ == 3) {
                        int baseIdx = xBase * tStrideX + zBase * tsy + yBase;
                        float d00x = (v100 - v000) * 0.25F;
                        float d01x = (v110 - v010) * 0.25F;
                        float d10x = (v101 - v001) * 0.25F;
                        float d11x = (v111 - v011) * 0.25F;
                        for (int dx = 0; dx < 4; dx++) {
                            float c00 = v000 + d00x * dx;
                            float c01 = v010 + d01x * dx;
                            float c10 = v001 + d10x * dx;
                            float c11 = v011 + d11x * dx;
                            float dbz = (c10 - c00) * 0.25F;
                            float dtz = (c11 - c01) * 0.25F;
                            int xIdx = baseIdx + dx * tStrideX;
                            for (int dz = 0; dz < 4; dz++) {
                                float bottom = c00 + dbz * dz;
                                float top = c01 + dtz * dz;
                                float s1 = (top - bottom) * 0.125F;
                                float s2 = s1 + s1;
                                float s3 = s2 + s1;
                                float mid = bottom + s2 + s2;
                                int idx = xIdx + dz * tsy;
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
                        continue;
                    }

                    int yOff = yBase + startY;
                    for (int dx = startX; dx <= endX; dx++) {
                        float tx = dx * invX;
                        float c00 = Mth.lerp(tx, v000, v100);
                        float c01 = Mth.lerp(tx, v010, v110);
                        float c10 = Mth.lerp(tx, v001, v101);
                        float c11 = Mth.lerp(tx, v011, v111);
                        int xOff = (xBase + dx) * tStrideX + yOff;
                        for (int dz = startZ; dz <= endZ; dz++) {
                            float tz = dz * invZ;
                            float bottom = Mth.lerp(tz, c00, c10);
                            float top = Mth.lerp(tz, c01, c11);
                            float dyStep = (top - bottom) * invY;
                            float val = bottom + dyStep * startY;
                            int idx = xOff + (zBase + dz) * tsy;
                            for (int dy = startY; dy <= endY; dy++) {
                                out[idx++] = val;
                                val += dyStep;
                            }
                        }
                    }
                }
            }
        }
    }

    @Unique
    private static void chunking$upscaleBilinearXz(
            Upscaler.AxisPlan xPlan,
            Upscaler.AxisPlan yPlan,
            Upscaler.AxisPlan zPlan,
            DensityBuffer targetBuf,
            DensityVolume targetVol,
            DensityBuffer coarseBuf,
            DensityVolume coarseVol
    ) {
        float[] in = ((DensityBufferAccessor) coarseBuf).chunking$values();
        float[] out = ((DensityBufferAccessor) targetBuf).chunking$values();
        int csx = coarseVol.sizeX();
        int csy = coarseVol.sizeY();
        int csz = coarseVol.sizeZ();
        int cStrideX = csz * csy;

        int tsx = targetVol.sizeX();
        int tsy = targetVol.sizeY();
        int tsz = targetVol.sizeZ();
        int tStrideX = tsz * tsy;

        int cellX = xPlan.cellSize();
        int cellY = yPlan.cellSize();
        int cellZ = zPlan.cellSize();
        float invX = 1.0F / cellX;
        float invZ = 1.0F / cellZ;

        int outCountX = xPlan.cellOutputCount();
        int outCountY = yPlan.cellOutputCount();
        int outCountZ = zPlan.cellOutputCount();
        int minOutX = xPlan.minCellOutput();
        int minOutY = yPlan.minCellOutput();
        int minOutZ = zPlan.minCellOutput();
        int maxCx = csx - 1;
        int maxCy = csy - 1;
        int maxCz = csz - 1;

        for (int cx = 0; cx < outCountX; cx++) {
            int xBase = minOutX + cx * cellX;
            int startX = Math.max(0, -xBase);
            int endX = Math.min(cellX, tsx - xBase) - 1;
            if (startX > endX) continue;
            int cx0 = Math.min(cx, maxCx);
            int cx1 = Math.min(cx + 1, maxCx);
            int xOff0 = cx0 * cStrideX;
            int xOff1 = cx1 * cStrideX;

            for (int cz = 0; cz < outCountZ; cz++) {
                int zBase = minOutZ + cz * cellZ;
                int startZ = Math.max(0, -zBase);
                int endZ = Math.min(cellZ, tsz - zBase) - 1;
                if (startZ > endZ) continue;
                int cz0 = Math.min(cz, maxCz);
                int cz1 = Math.min(cz + 1, maxCz);
                int xz00 = xOff0 + cz0 * csy;
                int xz01 = xOff0 + cz1 * csy;
                int xz10 = xOff1 + cz0 * csy;
                int xz11 = xOff1 + cz1 * csy;

                for (int cy = 0; cy < outCountY; cy++) {
                    int yBase = minOutY + cy * cellY;
                    int startY = Math.max(0, -yBase);
                    int endY = Math.min(cellY, tsy - yBase) - 1;
                    if (startY > endY) continue;
                    int cy0 = Math.min(cy, maxCy);

                    float v00 = in[xz00 + cy0];
                    float v10 = in[xz10 + cy0];
                    float v01 = in[xz01 + cy0];
                    float v11 = in[xz11 + cy0];
                    int lenY = endY - startY + 1;
                    int yOff = yBase + startY;

                    if (v00 == v10 && v00 == v01 && v00 == v11) {
                        for (int dx = startX; dx <= endX; dx++) {
                            int xOff = (xBase + dx) * tStrideX + yOff;
                            for (int dz = startZ; dz <= endZ; dz++) {
                                int idx = xOff + (zBase + dz) * tsy;
                                Arrays.fill(out, idx, idx + lenY, v00);
                            }
                        }
                        continue;
                    }

                    for (int dx = startX; dx <= endX; dx++) {
                        float tx = dx * invX;
                        float c0 = Mth.lerp(tx, v00, v10);
                        float c1 = Mth.lerp(tx, v01, v11);
                        int xOff = (xBase + dx) * tStrideX + yOff;
                        for (int dz = startZ; dz <= endZ; dz++) {
                            float val = Mth.lerp(dz * invZ, c0, c1);
                            int idx = xOff + (zBase + dz) * tsy;
                            if (lenY == 1) {
                                out[idx] = val;
                            } else {
                                Arrays.fill(out, idx, idx + lenY, val);
                            }
                        }
                    }
                }
            }
        }
    }
}
