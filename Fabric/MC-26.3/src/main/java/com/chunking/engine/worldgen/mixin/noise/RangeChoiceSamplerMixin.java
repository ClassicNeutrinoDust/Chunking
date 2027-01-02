package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import com.chunking.engine.worldgen.noise.GradientSamplerAccess;
import net.minecraft.core.Direction;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

// fast early-break scan for small volumes, shrinking-bound Y-crop for large volumes
@Mixin(targets = "net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction$Sampler")
public abstract class RangeChoiceSamplerMixin {
    @Unique
    private static final ThreadLocal<boolean[]> CHUNKING$IN_MASK_TL =
            ThreadLocal.withInitial(() -> new boolean[512]);
    @Shadow
    @Final
    private DensitySampler input;

    @Shadow
    @Final
    private float minInclusive;

    @Shadow
    @Final
    private float maxExclusive;

    @Shadow
    @Final
    private DensitySampler whenInRange;

    @Shadow
    @Final
    private DensitySampler whenOutOfRange;

    /**
     * @author Chunking
     * @reason Fast branch skip, shrinking-bound Y-crop on large volumes, and inline ConstantFunction fills.
     */
    @Overwrite
    public void sampleVolume(SamplerContext ctx, DensityBuffer outBuf, DensityVolume vol) {
        int sizeX = vol.sizeX();
        int sizeY = vol.sizeY();
        int sizeZ = vol.sizeZ();
        int cols = sizeX * sizeZ;
        int size = cols * sizeY;
        float minInc = this.minInclusive;
        float maxExc = this.maxExclusive;

        // 1D-Y gradient fast path: skip inBuf allocation and scan entirely
        if ((Object) this.input instanceof GradientSamplerAccess gsa && gsa.chunking$axis() == Direction.Axis.Y) {
            int minBY = vol.minBlockY();
            int stepY = vol.stepBlockY();
            int minInY = sizeY;
            int maxInY = -1;
            int minOutY = sizeY;
            int maxOutY = -1;
            boolean[] inMask = CHUNKING$IN_MASK_TL.get();
            if (inMask.length < sizeY) {
                inMask = new boolean[sizeY];
                CHUNKING$IN_MASK_TL.set(inMask);
            }
            for (int yi = 0; yi < sizeY; yi++) {
                float v = gsa.chunking$compute(minBY + yi * stepY);
                if (v >= minInc && v < maxExc) {
                    inMask[yi] = true;
                    if (yi < minInY) minInY = yi;
                    if (yi > maxInY) maxInY = yi;
                } else {
                    inMask[yi] = false;
                    if (yi < minOutY) minOutY = yi;
                    if (yi > maxOutY) maxOutY = yi;
                }
            }
            if (maxOutY < 0) {
                this.whenInRange.sampleVolume(ctx, outBuf, vol);
                return;
            }
            if (maxInY < 0) {
                this.whenOutOfRange.sampleVolume(ctx, outBuf, vol);
                return;
            }
            float[] dst = ((DensityBufferAccessor) outBuf).chunking$values();
            int inSpanY = maxInY - minInY + 1;
            int outSpanY = maxOutY - minOutY + 1;
            if (this.whenInRange instanceof ConstantFunction.Sampler inConst
                    && this.whenOutOfRange instanceof ConstantFunction.Sampler outConst) {
                float cvIn = inConst.value();
                float cvOut = outConst.value();
                for (int c = 0; c < cols; c++) {
                    int base = c * sizeY;
                    for (int yi = 0; yi < sizeY; yi++) {
                        dst[base + yi] = inMask[yi] ? cvIn : cvOut;
                    }
                }
                return;
            }
            if (this.whenOutOfRange instanceof ConstantFunction.Sampler outConst) {
                float cvOut = outConst.value();
                DensityVolume subVol = new DensityVolume(
                        sizeX, inSpanY, sizeZ,
                        vol.minBlockX(), minBY + minInY * stepY, vol.minBlockZ(),
                        vol.stepBlockX(), stepY, vol.stepBlockZ()
                );
                try (ScopedDensityBuffer subBuf = ctx.acquireBuffer(subVol)) {
                    this.whenInRange.sampleVolume(ctx, subBuf, subVol);
                    float[] subVals = ((DensityBufferAccessor) subBuf).chunking$values();
                    for (int c = 0; c < cols; c++) {
                        int dstBase = c * sizeY;
                        int subBase = c * inSpanY;
                        if (minInY > 0) {
                            java.util.Arrays.fill(dst, dstBase, dstBase + minInY, cvOut);
                        }
                        for (int yi = minInY; yi <= maxInY; yi++) {
                            dst[dstBase + yi] = inMask[yi] ? subVals[subBase + (yi - minInY)] : cvOut;
                        }
                        if (maxInY + 1 < sizeY) {
                            java.util.Arrays.fill(dst, dstBase + maxInY + 1, dstBase + sizeY, cvOut);
                        }
                    }
                }
                return;
            }
            if (this.whenInRange instanceof ConstantFunction.Sampler inConst) {
                float cvIn = inConst.value();
                DensityVolume subVol = new DensityVolume(
                        sizeX, outSpanY, sizeZ,
                        vol.minBlockX(), minBY + minOutY * stepY, vol.minBlockZ(),
                        vol.stepBlockX(), stepY, vol.stepBlockZ()
                );
                try (ScopedDensityBuffer subBuf = ctx.acquireBuffer(subVol)) {
                    this.whenOutOfRange.sampleVolume(ctx, subBuf, subVol);
                    float[] subVals = ((DensityBufferAccessor) subBuf).chunking$values();
                    for (int c = 0; c < cols; c++) {
                        int dstBase = c * sizeY;
                        int subBase = c * outSpanY;
                        if (minOutY > 0) {
                            java.util.Arrays.fill(dst, dstBase, dstBase + minOutY, cvIn);
                        }
                        for (int yi = minOutY; yi <= maxOutY; yi++) {
                            dst[dstBase + yi] = inMask[yi] ? cvIn : subVals[subBase + (yi - minOutY)];
                        }
                        if (maxOutY + 1 < sizeY) {
                            java.util.Arrays.fill(dst, dstBase + maxOutY + 1, dstBase + sizeY, cvIn);
                        }
                    }
                }
                return;
            }
            DensityVolume subInVol = new DensityVolume(
                    sizeX, inSpanY, sizeZ,
                    vol.minBlockX(), minBY + minInY * stepY, vol.minBlockZ(),
                    vol.stepBlockX(), stepY, vol.stepBlockZ()
            );
            DensityVolume subOutVol = new DensityVolume(
                    sizeX, outSpanY, sizeZ,
                    vol.minBlockX(), minBY + minOutY * stepY, vol.minBlockZ(),
                    vol.stepBlockX(), stepY, vol.stepBlockZ()
            );
            try (ScopedDensityBuffer subInBuf = ctx.acquireBuffer(subInVol);
                 ScopedDensityBuffer subOutBuf = ctx.acquireBuffer(subOutVol)) {
                this.whenInRange.sampleVolume(ctx, subInBuf, subInVol);
                this.whenOutOfRange.sampleVolume(ctx, subOutBuf, subOutVol);
                float[] subInVals = ((DensityBufferAccessor) subInBuf).chunking$values();
                float[] subOutVals = ((DensityBufferAccessor) subOutBuf).chunking$values();
                for (int c = 0; c < cols; c++) {
                    int dstBase = c * sizeY;
                    int inBase = c * inSpanY;
                    int outBase = c * outSpanY;
                    for (int yi = 0; yi < sizeY; yi++) {
                        dst[dstBase + yi] = inMask[yi]
                                ? subInVals[inBase + (yi - minInY)]
                                : subOutVals[outBase + (yi - minOutY)];
                    }
                }
            }
            return;
        }

        try (ScopedDensityBuffer inBuf = ctx.acquireBuffer(vol)) {
            this.input.sampleVolume(ctx, inBuf, vol);
            float[] inVals = ((DensityBufferAccessor) inBuf).chunking$values();

            // Small volumes: skip Y-crop overhead, just early-break scan
            if (sizeY < 32) {
                boolean anyIn = false;
                boolean anyOut = false;
                for (int i = 0; i < size; i++) {
                    float v = inVals[i];
                    if (v >= minInc && v < maxExc) {
                        anyIn = true;
                        if (anyOut) break;
                    } else {
                        anyOut = true;
                        if (anyIn) break;
                    }
                }
                if (!anyOut) {
                    this.whenInRange.sampleVolume(ctx, outBuf, vol);
                    return;
                }
                if (!anyIn) {
                    this.whenOutOfRange.sampleVolume(ctx, outBuf, vol);
                    return;
                }
                float[] dst = ((DensityBufferAccessor) outBuf).chunking$values();
                if (this.whenInRange instanceof ConstantFunction.Sampler inConst
                        && this.whenOutOfRange instanceof ConstantFunction.Sampler outConst) {
                    float cvIn = inConst.value();
                    float cvOut = outConst.value();
                    for (int i = 0; i < size; i++) {
                        float v = inVals[i];
                        dst[i] = (v >= minInc && v < maxExc) ? cvIn : cvOut;
                    }
                    return;
                }
                if (this.whenOutOfRange instanceof ConstantFunction.Sampler outConst) {
                    float cvOut = outConst.value();
                    this.whenInRange.sampleVolume(ctx, outBuf, vol);
                    for (int i = 0; i < size; i++) {
                        float v = inVals[i];
                        if (!(v >= minInc && v < maxExc)) dst[i] = cvOut;
                    }
                    return;
                }
                if (this.whenInRange instanceof ConstantFunction.Sampler inConst) {
                    float cvIn = inConst.value();
                    this.whenOutOfRange.sampleVolume(ctx, outBuf, vol);
                    for (int i = 0; i < size; i++) {
                        float v = inVals[i];
                        if (v >= minInc && v < maxExc) dst[i] = cvIn;
                    }
                    return;
                }
                this.whenInRange.sampleVolume(ctx, outBuf, vol);
                try (ScopedDensityBuffer outRangeBuf = ctx.acquireBuffer(vol)) {
                    this.whenOutOfRange.sampleVolume(ctx, outRangeBuf, vol);
                    float[] outVals = ((DensityBufferAccessor) outRangeBuf).chunking$values();
                    for (int i = 0; i < size; i++) {
                        float v = inVals[i];
                        if (!(v >= minInc && v < maxExc)) dst[i] = outVals[i];
                    }
                }
                return;
            }

            // shrinking-bound scan for min/max Y
            int minInY = sizeY;
            int maxInY = -1;
            int minOutY = sizeY;
            int maxOutY = -1;
            for (int c = 0; c < cols; c++) {
                int base = c * sizeY;
                for (int yi = 0; yi < minInY; yi++) {
                    float v = inVals[base + yi];
                    if (v >= minInc && v < maxExc) { minInY = yi; break; }
                }
                for (int yi = sizeY - 1; yi > maxInY; yi--) {
                    float v = inVals[base + yi];
                    if (v >= minInc && v < maxExc) { maxInY = yi; break; }
                }
                for (int yi = 0; yi < minOutY; yi++) {
                    float v = inVals[base + yi];
                    if (!(v >= minInc && v < maxExc)) { minOutY = yi; break; }
                }
                for (int yi = sizeY - 1; yi > maxOutY; yi--) {
                    float v = inVals[base + yi];
                    if (!(v >= minInc && v < maxExc)) { maxOutY = yi; break; }
                }
                if (minInY == 0 && maxInY == sizeY - 1 && minOutY == 0 && maxOutY == sizeY - 1) {
                    break;
                }
            }

            if (maxOutY < 0) {
                this.whenInRange.sampleVolume(ctx, outBuf, vol);
                return;
            }
            if (maxInY < 0) {
                this.whenOutOfRange.sampleVolume(ctx, outBuf, vol);
                return;
            }

            float[] dst = ((DensityBufferAccessor) outBuf).chunking$values();

            if (this.whenInRange instanceof ConstantFunction.Sampler inConst
                    && this.whenOutOfRange instanceof ConstantFunction.Sampler outConst) {
                float cvIn = inConst.value();
                float cvOut = outConst.value();
                for (int i = 0; i < size; i++) {
                    float v = inVals[i];
                    dst[i] = (v >= minInc && v < maxExc) ? cvIn : cvOut;
                }
                return;
            }

            if (this.whenOutOfRange instanceof ConstantFunction.Sampler outConst) {
                float cvOut = outConst.value();
                int inSpanY = maxInY - minInY + 1;
                if (inSpanY < sizeY) {
                    DensityVolume subVol = new DensityVolume(
                            sizeX, inSpanY, sizeZ,
                            vol.minBlockX(), vol.minBlockY() + minInY * vol.stepBlockY(), vol.minBlockZ(),
                            vol.stepBlockX(), vol.stepBlockY(), vol.stepBlockZ()
                    );
                    try (ScopedDensityBuffer subBuf = ctx.acquireBuffer(subVol)) {
                        this.whenInRange.sampleVolume(ctx, subBuf, subVol);
                        float[] subVals = ((DensityBufferAccessor) subBuf).chunking$values();
                        for (int c = 0; c < cols; c++) {
                            int dstBase = c * sizeY;
                            int subBase = c * inSpanY;
                            if (minInY > 0) {
                                java.util.Arrays.fill(dst, dstBase, dstBase + minInY, cvOut);
                            }
                            for (int yi = minInY; yi <= maxInY; yi++) {
                                float v = inVals[dstBase + yi];
                                dst[dstBase + yi] = (v >= minInc && v < maxExc) ? subVals[subBase + (yi - minInY)] : cvOut;
                            }
                            if (maxInY + 1 < sizeY) {
                                java.util.Arrays.fill(dst, dstBase + maxInY + 1, dstBase + sizeY, cvOut);
                            }
                        }
                    }
                    return;
                }
                this.whenInRange.sampleVolume(ctx, outBuf, vol);
                for (int i = 0; i < size; i++) {
                    float v = inVals[i];
                    if (!(v >= minInc && v < maxExc)) dst[i] = cvOut;
                }
                return;
            }

            if (this.whenInRange instanceof ConstantFunction.Sampler inConst) {
                float cvIn = inConst.value();
                int outSpanY = maxOutY - minOutY + 1;
                if (outSpanY < sizeY) {
                    DensityVolume subVol = new DensityVolume(
                            sizeX, outSpanY, sizeZ,
                            vol.minBlockX(), vol.minBlockY() + minOutY * vol.stepBlockY(), vol.minBlockZ(),
                            vol.stepBlockX(), vol.stepBlockY(), vol.stepBlockZ()
                    );
                    try (ScopedDensityBuffer subBuf = ctx.acquireBuffer(subVol)) {
                        this.whenOutOfRange.sampleVolume(ctx, subBuf, subVol);
                        float[] subVals = ((DensityBufferAccessor) subBuf).chunking$values();
                        for (int c = 0; c < cols; c++) {
                            int dstBase = c * sizeY;
                            int subBase = c * outSpanY;
                            if (minOutY > 0) {
                                java.util.Arrays.fill(dst, dstBase, dstBase + minOutY, cvIn);
                            }
                            for (int yi = minOutY; yi <= maxOutY; yi++) {
                                float v = inVals[dstBase + yi];
                                dst[dstBase + yi] = (v >= minInc && v < maxExc) ? cvIn : subVals[subBase + (yi - minOutY)];
                            }
                            if (maxOutY + 1 < sizeY) {
                                java.util.Arrays.fill(dst, dstBase + maxOutY + 1, dstBase + sizeY, cvIn);
                            }
                        }
                    }
                    return;
                }
                this.whenOutOfRange.sampleVolume(ctx, outBuf, vol);
                for (int i = 0; i < size; i++) {
                    float v = inVals[i];
                    if (v >= minInc && v < maxExc) dst[i] = cvIn;
                }
                return;
            }

            int inSpanY = maxInY - minInY + 1;
            int outSpanY = maxOutY - minOutY + 1;
            if (inSpanY < sizeY) {
                DensityVolume subInVol = new DensityVolume(
                        sizeX, inSpanY, sizeZ,
                        vol.minBlockX(), vol.minBlockY() + minInY * vol.stepBlockY(), vol.minBlockZ(),
                        vol.stepBlockX(), vol.stepBlockY(), vol.stepBlockZ()
                );
                try (ScopedDensityBuffer subInBuf = ctx.acquireBuffer(subInVol)) {
                    this.whenInRange.sampleVolume(ctx, subInBuf, subInVol);
                    float[] subInVals = ((DensityBufferAccessor) subInBuf).chunking$values();
                    if (outSpanY < sizeY) {
                        DensityVolume subOutVol = new DensityVolume(
                                sizeX, outSpanY, sizeZ,
                                vol.minBlockX(), vol.minBlockY() + minOutY * vol.stepBlockY(), vol.minBlockZ(),
                                vol.stepBlockX(), vol.stepBlockY(), vol.stepBlockZ()
                        );
                        try (ScopedDensityBuffer subOutBuf = ctx.acquireBuffer(subOutVol)) {
                            this.whenOutOfRange.sampleVolume(ctx, subOutBuf, subOutVol);
                            float[] subOutVals = ((DensityBufferAccessor) subOutBuf).chunking$values();
                            int ovLo = Math.max(minInY, minOutY);
                            int ovHi = Math.min(maxInY, maxOutY);
                            boolean prefixIsIn = (minInY == 0);
                            boolean suffixIsIn = (maxInY == sizeY - 1);
                            for (int c = 0; c < cols; c++) {
                                int dstBase = c * sizeY;
                                int inBase = c * inSpanY;
                                int outBase = c * outSpanY;
                                if (ovLo > 0) {
                                    if (prefixIsIn) {
                                        System.arraycopy(subInVals, inBase, dst, dstBase, ovLo);
                                    } else {
                                        System.arraycopy(subOutVals, outBase, dst, dstBase, ovLo);
                                    }
                                }
                                for (int yi = ovLo; yi <= ovHi; yi++) {
                                    float v = inVals[dstBase + yi];
                                    dst[dstBase + yi] = (v >= minInc && v < maxExc)
                                            ? subInVals[inBase + (yi - minInY)]
                                            : subOutVals[outBase + (yi - minOutY)];
                                }
                                int sufStart = ovHi + 1;
                                if (sufStart < sizeY) {
                                    int sufLen = sizeY - sufStart;
                                    if (suffixIsIn) {
                                        System.arraycopy(subInVals, inBase + (sufStart - minInY), dst, dstBase + sufStart, sufLen);
                                    } else {
                                        System.arraycopy(subOutVals, outBase + (sufStart - minOutY), dst, dstBase + sufStart, sufLen);
                                    }
                                }
                            }
                        }
                    } else {
                        this.whenOutOfRange.sampleVolume(ctx, outBuf, vol);
                        for (int c = 0; c < cols; c++) {
                            int dstBase = c * sizeY;
                            int inBase = c * inSpanY;
                            for (int yi = minInY; yi <= maxInY; yi++) {
                                float v = inVals[dstBase + yi];
                                if (v >= minInc && v < maxExc) {
                                    dst[dstBase + yi] = subInVals[inBase + (yi - minInY)];
                                }
                            }
                        }
                    }
                }
                return;
            }

            this.whenInRange.sampleVolume(ctx, outBuf, vol);
            if (outSpanY < sizeY) {
                DensityVolume subVol = new DensityVolume(
                        sizeX, outSpanY, sizeZ,
                        vol.minBlockX(), vol.minBlockY() + minOutY * vol.stepBlockY(), vol.minBlockZ(),
                        vol.stepBlockX(), vol.stepBlockY(), vol.stepBlockZ()
                );
                try (ScopedDensityBuffer subBuf = ctx.acquireBuffer(subVol)) {
                    this.whenOutOfRange.sampleVolume(ctx, subBuf, subVol);
                    float[] subVals = ((DensityBufferAccessor) subBuf).chunking$values();
                    for (int c = 0; c < cols; c++) {
                        int dstBase = c * sizeY;
                        int subBase = c * outSpanY;
                        for (int yi = minOutY; yi <= maxOutY; yi++) {
                            float v = inVals[dstBase + yi];
                            if (!(v >= minInc && v < maxExc)) {
                                dst[dstBase + yi] = subVals[subBase + (yi - minOutY)];
                            }
                        }
                    }
                }
            } else {
                try (ScopedDensityBuffer outRangeBuf = ctx.acquireBuffer(vol)) {
                    this.whenOutOfRange.sampleVolume(ctx, outRangeBuf, vol);
                    float[] outVals = ((DensityBufferAccessor) outRangeBuf).chunking$values();
                    for (int i = 0; i < size; i++) {
                        float v = inVals[i];
                        if (!(v >= minInc && v < maxExc)) dst[i] = outVals[i];
                    }
                }
            }
        }
    }
}
