package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

// direct float[] scalar multiply
@Mixin(BinaryFunction.ConstMulSampler.class)
public abstract class BinaryConstMulSamplerMixin {
    @Shadow
    @Final
    private DensitySampler left;

    @Shadow
    @Final
    private float right;

    /**
     * @author Chunking
     * @reason Direct float[] in-place scalar multiply.
     */
    @Overwrite
    public void sampleVolume(SamplerContext ctx, DensityBuffer outBuf, DensityVolume vol) {
        this.left.sampleVolume(ctx, outBuf, vol);
        float k = this.right;
        if (k == 1.0F) {
            return;
        }
        float[] vals = ((DensityBufferAccessor) outBuf).chunking$values();
        int size = outBuf.size();
        for (int i = 0; i < size; i++) {
            vals[i] *= k;
        }
    }
}
