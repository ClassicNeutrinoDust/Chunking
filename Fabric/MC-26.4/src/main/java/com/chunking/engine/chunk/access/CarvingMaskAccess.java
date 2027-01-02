package com.chunking.engine.chunk.access;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Aquifer;

// Per-section carved mask query, direct column bit lookup, and section carving patch on CarvingMask.
public interface CarvingMaskAccess {
    boolean chunking$isSectionCarved(int secOffsetFromMinY);

    boolean chunking$isCarvedAt(int baseIndex, int y);

    int chunking$height();

    void chunking$applyCarvingToSection(
            int secMinY,
            float[] densityVals,
            int volSizeY,
            int yOff,
            Aquifer aquifer,
            LevelChunkSection sec,
            ChunkAccess chunk,
            BlockPos.MutableBlockPos mutPos,
            int volMinX,
            int volMinZ
    );
}
