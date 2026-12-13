package com.chunking.engine.worldgen.mixin.accessor.feature;

import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementFilter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

// Exposes PlacementFilter.shouldPlace directly so
// com.chunking.engine.worldgen.mixin.feature.PlacedFeatureMixin can evaluate filter modifiers without
// constructing per-modifier Stream.of(pos).filter(...) pipelines.
@Mixin(PlacementFilter.class)
public interface PlacementFilterAccessor {
    @Invoker("shouldPlace")
    boolean chunking$shouldPlace(PlacementContext context, RandomSource random, BlockPos pos);
}
