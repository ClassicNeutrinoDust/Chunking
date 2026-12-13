package com.chunking.engine.worldgen.mixin.accessor.random;

import net.minecraft.world.level.levelgen.LegacyRandomSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(LegacyRandomSource.LegacyPositionalRandomFactory.class)
public interface LegacyPositionalAccessor {
    @Accessor("seed")
    long chunking$getSeed();
}
