package com.chunking.engine.worldgen.mixin.accessor.noise;

import net.minecraft.world.level.levelgen.synth.GradientNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(GradientNoise.class)
public interface GradientNoiseAccessor {
    @Accessor("perms")
    byte[] chunking$perms();

    @Accessor("offsetX")
    double chunking$offsetX();

    @Accessor("offsetY")
    double chunking$offsetY();

    @Accessor("offsetZ")
    double chunking$offsetZ();
}
