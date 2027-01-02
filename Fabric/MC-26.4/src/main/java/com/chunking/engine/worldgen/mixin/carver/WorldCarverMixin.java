package com.chunking.engine.worldgen.mixin.carver;

import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.CarverOutput;
import net.minecraft.world.level.levelgen.carver.WorldCarver;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

// Tight ellipsoid bounds avoid iterating corner voxels outside the sphere (zero CallbackInfo alloc)
@Mixin(WorldCarver.class)
public interface WorldCarverMixin {
    /**
     * @author Chunking
     * @reason Tight ellipsoid bounds and zero-alloc @Overwrite (eliminates CallbackInfo per ellipsoid).
     */
    @Overwrite
    static void carveEllipsoid(
            ChunkPos chunkPos,
            double x,
            double y,
            double z,
            double horizontalRadius,
            double verticalRadius,
            CarverOutput output,
            WorldCarver.CarveSkipChecker skipChecker
    ) {
        double midX = chunkPos.getMiddleBlockX();
        double midZ = chunkPos.getMiddleBlockZ();
        double maxDist = 16.0D + horizontalRadius * 2.0D;
        if (Math.abs(x - midX) > maxDist || Math.abs(z - midZ) > maxDist) {
            return;
        }
        int minBX = chunkPos.getMinBlockX();
        int minBZ = chunkPos.getMinBlockZ();
        int minX = Math.max(Mth.floor(x - horizontalRadius) - minBX - 1, 0);
        int maxX = Math.min(Mth.floor(x + horizontalRadius) - minBX, 15);
        int minY = Math.max(Mth.floor(y - verticalRadius) - 1, output.minY());
        int maxY = Math.min(Mth.floor(y + verticalRadius) + 1, output.maxY());
        int minZ = Math.max(Mth.floor(z - horizontalRadius) - minBZ - 1, 0);
        int maxZ = Math.min(Mth.floor(z + horizontalRadius) - minBZ, 15);

        for (int lx = minX; lx <= maxX; lx++) {
            double dx = ((double) (minBX + lx) + 0.5D - x) / horizontalRadius;
            double dx2 = dx * dx;
            if (dx2 >= 1.0D) {
                continue;
            }
            int zLo = minZ;
            int zHi = maxZ;
            if (maxZ - minZ > 4) {
                double dzSpan = Math.sqrt(1.0D - dx2) * horizontalRadius;
                zLo = Math.max(minZ, Mth.floor(z - dzSpan - 0.5D) - minBZ - 1);
                zHi = Math.min(maxZ, Mth.ceil(z + dzSpan - 0.5D) - minBZ + 1);
            }
            for (int lz = zLo; lz <= zHi; lz++) {
                double dz = ((double) (minBZ + lz) + 0.5D - z) / horizontalRadius;
                double dxz2 = dx2 + dz * dz;
                if (dxz2 >= 1.0D) {
                    continue;
                }
                for (int by = maxY; by > minY; by--) {
                    double dy = ((double) by - 0.5D - y) / verticalRadius;
                    if (!skipChecker.shouldSkip(dx, dy, dz, by)) {
                        output.carve(lx, by, lz);
                    }
                }
            }
        }
    }
}
