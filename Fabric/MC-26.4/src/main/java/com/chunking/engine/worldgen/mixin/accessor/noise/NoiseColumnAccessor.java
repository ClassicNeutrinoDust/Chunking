package com.chunking.engine.worldgen.mixin.accessor.noise;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.NoiseColumn;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.BitSet;

@Mixin(NoiseColumn.class)
public interface NoiseColumnAccessor {
    @Accessor("blocks")
    BlockState[] chunking$blocks();

    @Accessor("fluidUpdates")
    BitSet chunking$fluidUpdates();

    @Accessor("topIndexY")
    void chunking$setTopIndexY(int topIndexY);

    @Accessor("surfaceGradientX")
    void chunking$setSurfaceGradientX(int g);

    @Accessor("surfaceGradientZ")
    void chunking$setSurfaceGradientZ(int g);
}
