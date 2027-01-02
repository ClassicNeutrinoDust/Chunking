package com.chunking.engine.chunk.access;

import net.minecraft.world.level.block.state.BlockState;

public interface LevelChunkSectionAccess {
    void chunking$fillUniformSolidCell(int localBaseX, int localBaseY, int localBaseZ, int cw, int ch, BlockState state);

    boolean chunking$fillMixedDensityCell(
            int localBaseX,
            int localBaseY,
            int localBaseZ,
            int cellBaseY,
            int cw,
            int ch,
            double[] fullVals,
            BlockState defaultState,
            BlockState fluidState,
            int fluidMaxExclusiveY
    );

    boolean chunking$writeStateCell(
            int localBaseX,
            int localBaseY,
            int localBaseZ,
            int cw,
            int ch,
            BlockState[] cellStates,
            BlockState defaultState
    );

    BlockState chunking$setBlockStateUnchecked(int x, int y, int z, BlockState state);

    default boolean chunking$tryFillUniformSolid(BlockState state) { return false; }

    void chunking$installFromLocal(
            net.minecraft.world.level.chunk.LevelChunkSection incoming,
            net.minecraft.core.Registry<net.minecraft.world.level.biome.Biome> clientBiomes
    );

    default short chunking$nonEmptyBlockCount() { return 0; }
    default short chunking$fluidCount() { return 0; }
    default short chunking$tickingBlockCount() { return 0; }
    default short chunking$tickingFluidCount() { return 0; }

    default void chunking$installFromLocalSnapshot(
            PalettedDataAccess<BlockState> blockData,
            PalettedDataAccess<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> biomeData,
            short nonEmpty,
            short fluid,
            short tickingBlock,
            short tickingFluid,
            net.minecraft.core.Registry<net.minecraft.world.level.biome.Biome> clientBiomes
    ) {}

    default boolean chunking$fillSectionFromDensityF32(
            float[] vals,
            int sizeY,
            int yStart,
            BlockState solidState,
            BlockState nonSolidState,
            net.minecraft.world.level.levelgen.Heightmap oceanFloor,
            net.minecraft.world.level.levelgen.Heightmap worldSurface,
            long[] oceanDone,
            long[] surfDone,
            int secBaseY
    ) {
        return false;
    }

    default boolean chunking$fillAquiferSectionFromDensityF32(
            float[] vals,
            int sizeY,
            int yStart,
            BlockState defaultBlock,
            BlockState waterState,
            BlockState lavaState,
            net.minecraft.world.level.levelgen.Aquifer aquifer,
            boolean airAboveSkip,
            int skipAboveY,
            net.minecraft.world.level.levelgen.Heightmap oceanFloor,
            net.minecraft.world.level.levelgen.Heightmap worldSurface,
            long[] oceanDone,
            long[] surfDone,
            net.minecraft.world.level.chunk.ChunkAccess chunk,
            net.minecraft.core.BlockPos.MutableBlockPos mutPos,
            int minBX,
            int secBaseY,
            int minBZ
    ) {
        return false;
    }
}
