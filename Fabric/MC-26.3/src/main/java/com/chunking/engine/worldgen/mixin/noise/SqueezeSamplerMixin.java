package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

// direct float[] in-place squeeze without virtual DensityBuffer get/set
@Mixin(UnaryFunction.SqueezeSampler.class)
public abstract class SqueezeSamplerMixin {
    @Shadow
    @Final
    private DensitySampler input;

    /**
     * @author Chunking
     * @reason Direct in-place float[] loop avoids DensityBuffer.get/set and Mth helper overhead.
     */
    @Overwrite
    public void sampleVolume(SamplerContext ctx, DensityBuffer outBuf, DensityVolume vol) {
        this.input.sampleVolume(ctx, outBuf, vol);
        float[] vals = ((DensityBufferAccessor) outBuf).chunking$values();
        int size = outBuf.size();
        for (int i = 0; i < size; i++) {
            float c = Math.max(-1.0F, Math.min(1.0F, vals[i]));
            vals[i] = c * 0.5F - (c * c * c) / 24.0F;
        }
    }
}
