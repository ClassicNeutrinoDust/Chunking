package com.chunking.engine.worldgen.mixin.accessor.random;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(targets = "net.minecraft.world.level.levelgen.XoroshiroRandomSource$XoroshiroPositionalRandomFactory")
public interface XoroshiroPositionalAccessor {
    @Accessor("seedLo")
    long chunking$getSeedLo();

    @Accessor("seedHi")
    long chunking$getSeedHi();
}
