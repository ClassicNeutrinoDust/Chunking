package com.chunking.engine.worldgen.mixin.accessor.surface;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.MaterialSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.Set;
import java.util.function.Function;

@Mixin(MaterialRuleContext.class)
public interface MaterialRuleContextAccessor {
    @Invoker("<init>")
    static MaterialRuleContext chunking$create(
            MaterialSystem system,
            RandomState randomState,
            DensityVolume expectedVolume,
            DensitySamplerSet densitySamplers,
            Function<BlockPos, Holder<Biome>> biomeGetter,
            WorldGenerationContext context,
            Set<Holder<Biome>> possibleBiomes
    ) {
        throw new AssertionError();
    }

    @Invoker("updateXZ")
    void chunking$updateXZ(int blockX, int blockZ, int surfaceGradientX, int surfaceGradientZ);

    @Invoker("updateY")
    void chunking$updateY(int stoneDepthAbove, int stoneDepthBelow, int waterHeight, int blockY);

    @Accessor("lastUpdateY")
    long chunking$lastUpdateY();

    @Accessor("lastUpdateXZ")
    long chunking$lastUpdateXZ();

    @Accessor("system")
    MaterialSystem chunking$system();

    @Accessor("preliminarySurfaceVolume")
    DensityVolume chunking$preliminarySurfaceVolume();

    @Accessor("preliminarySurfaceBuffer")
    DensityBuffer chunking$preliminarySurfaceBuffer();

    @Accessor("preliminarySurfaceBuffer")
    void chunking$setPreliminarySurfaceBuffer(DensityBuffer buf);

    @Accessor("expectedVolume")
    DensityVolume chunking$expectedVolume();

    @Accessor("densitySamplers")
    DensitySamplerSet chunking$densitySamplers();
}
