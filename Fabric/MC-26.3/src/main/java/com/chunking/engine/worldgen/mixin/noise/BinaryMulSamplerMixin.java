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

// direct float[] multiply without virtual DensityBuffer get/set
@Mixin(BinaryFunction.MulSampler.class)
public abstract class BinaryMulSamplerMixin {
    @Shadow
    @Final
    private DensitySampler left;

    @Shadow
    @Final
    private DensitySampler right;

    /**
     * @author Chunking
     * @reason Direct float[] multiply loop.
     */
    @Overwrite
    public void sampleVolume(SamplerContext ctx, DensityBuffer outBuf, DensityVolume vol) {
        this.left.sampleVolume(ctx, outBuf, vol);
        float[] lVals = ((DensityBufferAccessor) outBuf).chunking$values();
        int size = outBuf.size();
        try (ScopedDensityBuffer rBuf = ctx.acquireBuffer(vol)) {
            this.right.sampleVolume(ctx, rBuf, vol);
            float[] rVals = ((DensityBufferAccessor) rBuf).chunking$values();
            for (int i = 0; i < size; i++) {
                lVals[i] *= rVals[i];
            }
        }
    }
}
