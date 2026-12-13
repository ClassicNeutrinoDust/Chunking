package com.chunking.engine.worldgen.mixin.accessor.random;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

// Exposes internal 128-bit state of XoroshiroRandomSource.XoroshiroPositionalRandomFactory for
// zero-allocation VerticalGradientCondition RNG checks.
@Mixin(targets = "net.minecraft.world.level.levelgen.XoroshiroRandomSource$XoroshiroPositionalRandomFactory")
public interface XoroshiroPositionalAccessor {
    @Accessor("seedLo")
    long chunking$getSeedLo();

    @Accessor("seedHi")
    long chunking$getSeedHi();
}
