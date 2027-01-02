package com.chunking.engine.worldgen.mixin.noise;

import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctionCompiler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Map;

// Lock-free lookup avoids ConcurrentHashMap.computeIfAbsent contention on 16-28 workers
@Mixin(DensityFunctionCompiler.class)
public abstract class DensityFunctionCompilerMixin {
    @Shadow
    @Final
    private Map<DensityFunction, DensitySampler> samplers;

    @Shadow
    private DensitySampler optimizeAndCompile(DensityFunction function) {
        throw new AssertionError();
    }

    /**
     * @author Chunking
     * @reason Fast get() fast-path + putIfAbsent avoids holding ConcurrentHashMap bin lock during compile.
     */
    @Overwrite
    public DensitySampler getSampler(DensityFunction function) {
        DensitySampler existing = this.samplers.get(function);
        if (existing != null) {
            return existing;
        }
        DensitySampler compiled = this.optimizeAndCompile(function);
        DensitySampler prev = this.samplers.putIfAbsent(function, compiled);
        return prev != null ? prev : compiled;
    }
}
