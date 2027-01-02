package com.chunking.engine.worldgen.mixin.accessor.noise;

import net.minecraft.world.level.levelgen.synth.NoiseStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(NoiseStack.class)
public interface NoiseStackAccessor {
    @Accessor("layers")
    NoiseStack.Layer[] chunking$layers();
}
