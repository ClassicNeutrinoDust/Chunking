package com.chunking.engine.worldgen.noise;

import net.minecraft.world.level.block.state.BlockState;

// Aquifer fast-path bridge for NoiseGeneratorExecMixin
public interface Aquifer263Access {
    int chunking$skipSamplingAboveY();

    boolean chunking$isGlobalFluidAirRange(int bx, int minY, int maxY, int bz);

    BlockState chunking$computeSubstanceFast(int x, int y, int z, double density);

    boolean chunking$shouldScheduleFluidUpdateFast();

    BlockState chunking$getUniformBoxFluid(int x0, int y0, int z0, int cw, int ch);

    int chunking$getSectionMaxFluidY(int x0, int y0, int z0, int sizeXZ, int sizeY);
}
