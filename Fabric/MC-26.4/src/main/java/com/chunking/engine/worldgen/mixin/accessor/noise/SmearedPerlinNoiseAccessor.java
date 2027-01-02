package com.chunking.engine.worldgen.mixin.accessor.noise;

import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SmearedPerlinNoise.class)
public interface SmearedPerlinNoiseAccessor {
    @Accessor("fudgeYScale")
    double chunking$fudgeYScale();
}
