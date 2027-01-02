package com.chunking.engine.chunk.access;

import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.function.Consumer;

public interface PalettedContainerAccess<T> {
    default Strategy<T> chunking$strategy() {
        return null;
    }

    default PalettedDataAccess<T> chunking$dataAccess() {
        return null;
    }

    default void chunking$detachIfCow() {}

    default void chunking$installDataFromLocal(PalettedDataAccess<T> srcData) {}

    default boolean chunking$trySetUniformSingleValue(T value) {
        return false;
    }

    default T chunking$getSingleUniformValue() {
        return null;
    }

    int chunking$fillCellBox(
            int localBaseX,
            int localBaseY,
            int localBaseZ,
            int cw,
            int ch,
            T value,
            T airValue,
            Consumer<T> nonAirOverwriteHandler
    );

    // -1L = fallback; else (fluid << 32) | solid prev-air
    long chunking$fillMixedDensityCell(
            int localBaseX,
            int localBaseY,
            int localBaseZ,
            int cellBaseY,
            int cw,
            int ch,
            double[] fullVals,
            T defaultVal,
            T fluidVal,
            int fluidMaxExclusiveY,
            T airValue,
            Consumer<T> nonAirOverwriteHandler
    );

    // -1 = fallback; extra=[tick, fluid, tickFluid]
    int chunking$writeStateCell(
            int localBaseX,
            int localBaseY,
            int localBaseZ,
            int cw,
            int ch,
            T[] cellStates,
            T defaultVal,
            T airValue,
            int[] outExtraCounts
    );

    // -1L = fallback; else (fluidCount << 32) | nonEmptyCount
    default long chunking$fillSectionFromDensityF32(
            float[] vals,
            int sizeY,
            int yStart,
            T solidVal,
            T nonSolidVal,
            T airVal,
            Heightmap oceanFloor,
            Heightmap worldSurface,
            long[] oceanDone,
            long[] surfDone,
            int secBaseY
    ) {
        return -1L;
    }

    default boolean chunking$fillAquiferSectionFromDensityF32(
            float[] vals,
            int sizeY,
            int yStart,
            T defaultBlock,
            T airState,
            T waterState,
            T lavaState,
            net.minecraft.world.level.levelgen.Aquifer aquifer,
            boolean airAboveSkip,
            int skipAboveY,
            Heightmap oceanFloor,
            Heightmap worldSurface,
            long[] oceanDone,
            long[] surfDone,
            net.minecraft.world.level.chunk.ChunkAccess chunk,
            net.minecraft.core.BlockPos.MutableBlockPos mutPos,
            int minBX,
            int secBaseY,
            int minBZ,
            int[] outCounts
    ) {
        return false;
    }
}
