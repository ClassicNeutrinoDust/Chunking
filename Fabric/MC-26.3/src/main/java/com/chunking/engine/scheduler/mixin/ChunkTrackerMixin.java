package com.chunking.engine.scheduler.mixin;

import net.minecraft.server.level.ChunkTracker;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.lighting.DynamicGraphMinFixedPoint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

// Eliminates ChunkPos.unpack(long) heap allocation on every BFS distance-graph node visit.
@Mixin(ChunkTracker.class)
public abstract class ChunkTrackerMixin extends DynamicGraphMinFixedPoint {
    protected ChunkTrackerMixin(int firstQueuedLevel, int width, int height) {
        super(firstQueuedLevel, width, height);
    }

    /**
     * @author Chunking
     * @reason Use primitive ChunkPos.getX/getZ instead of allocating ChunkPos via unpack().
     */
    @Overwrite
    protected void checkNeighborsAfterUpdate(long pos, int level, boolean isDecreasing) {
        if (isDecreasing && level >= this.levelCount - 2) {
            return;
        }
        int cx = ChunkPos.getX(pos);
        int cz = ChunkPos.getZ(pos);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                long neighbor = ChunkPos.pack(cx + dx, cz + dz);
                if (neighbor != pos) {
                    this.checkNeighbor(pos, neighbor, level, isDecreasing);
                }
            }
        }
    }

    /**
     * @author Chunking
     * @reason Use primitive ChunkPos.getX/getZ instead of allocating ChunkPos via unpack().
     */
    @Overwrite
    protected int getComputedLevel(long pos, long excludedSourcePos, int level) {
        int best = level;
        int cx = ChunkPos.getX(pos);
        int cz = ChunkPos.getZ(pos);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                long neighbor = ChunkPos.pack(cx + dx, cz + dz);
                if (neighbor == pos) {
                    neighbor = ChunkPos.INVALID_CHUNK_POS;
                }
                if (neighbor != excludedSourcePos) {
                    int candidate = this.computeLevelFromNeighbor(neighbor, pos, this.getLevel(neighbor));
                    if (best > candidate) {
                        best = candidate;
                    }
                    if (best == 0) {
                        return best;
                    }
                }
            }
        }
        return best;
    }
}
