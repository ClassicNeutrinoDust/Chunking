package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.worldgen.noise.NoiseStackAccess;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.synth.Noise;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

// skip buffer zero-fill when native NoiseStack kernel overwrites octave 0 directly
@Mixin(NoiseFunction.Sampler.class)
public abstract class NoiseFunctionSamplerMixin {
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
     * @reason Overwrite octave 0 directly in native AVX2 instead of calling buffer.fill(0.0F) first.
     */
    @Overwrite
    public void sampleVolume(SamplerContext ctx, DensityBuffer outBuf, DensityVolume vol) {
        if ((Object) this.noise instanceof NoiseStackAccess sa
                && sa.chunking$writeToVolume(outBuf, vol, this.xzScale, this.yScale, 1.0F)) {
            return;
        }
        outBuf.fill(0.0F);
        this.noise.addToVolume(outBuf, vol, this.xzScale, this.yScale, 1.0F);
    }
}
