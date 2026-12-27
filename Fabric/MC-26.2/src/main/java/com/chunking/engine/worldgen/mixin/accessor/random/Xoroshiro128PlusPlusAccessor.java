package com.chunking.engine.worldgen.mixin.accessor.random;

import net.minecraft.world.level.levelgen.Xoroshiro128PlusPlus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

// Exposes seedLo and seedHi setters on Xoroshiro128PlusPlus so XoroshiroRandomSource can reset
// its RNG state in place without allocating a new Xoroshiro128PlusPlus instance.
@Mixin(Xoroshiro128PlusPlus.class)
public interface Xoroshiro128PlusPlusAccessor {
    @Accessor("seedLo")
    void chunking$setSeedLo(long seedLo);

    @Accessor("seedHi")
    void chunking$setSeedHi(long seedHi);
}
