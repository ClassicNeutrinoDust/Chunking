package com.chunking.engine.worldgen.mixin.biome;

import com.chunking.engine.chunk.access.PalettedContainerAccess;
import com.chunking.engine.chunk.access.PalettedDataAccess;
import com.chunking.engine.worldgen.biome.access.CachedBiomeResolverAccess;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.CachedChunkBiomeResolver;
import net.minecraft.world.level.biome.NoiseBiomeResolver;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.Arrays;

// Reusable TL resolver (zero per-chunk array alloc) + Voronoi lower-bound pruning
@Mixin(CachedChunkBiomeResolver.class)
public abstract class CachedChunkBiomeResolverMixin implements CachedBiomeResolverAccess {
    @Unique
    private static final double[] CHUNKING$MIN_SQ_0 = { 0.0D, 0.0D, 0.0024D, 0.0899D };

    @Unique
    private static final double[] CHUNKING$MIN_SQ_1 = { 0.3024D, 0.0899D, 0.0024D, 0.0D };

    @Shadow
    @Final
    @Mutable
    private Holder<Biome>[] noiseBiomes;

    @Shadow
    @Final
    @Mutable
    private double[] fiddle;

    @Shadow
    @Final
    @Mutable
    private int ySize;

    @Shadow
    @Final
    @Mutable
    private int minQuartX;

    @Shadow
    @Final
    @Mutable
    private int minQuartY;

    @Shadow
    @Final
    @Mutable
    private int minQuartZ;

    @Shadow
    public abstract void fill(NoiseBiomeResolver source, long seed);

    @Override
    @SuppressWarnings("unchecked")
    public void chunking$reinit(ChunkAccess chunk, NoiseBiomeResolver source, long seed) {
        ChunkPos pos = chunk.getPos();
        this.minQuartX = QuartPos.fromSection(pos.x()) - 1;
        this.minQuartY = QuartPos.fromSection(chunk.getMinSectionY()) - 1;
        this.minQuartZ = QuartPos.fromSection(pos.z()) - 1;
        int newYSize = chunk.getSectionsCount() * 4 + 2;
        if (newYSize != this.ySize) {
            this.ySize = newYSize;
            int needed = 6 * newYSize * 6;
            if (this.noiseBiomes == null || this.noiseBiomes.length < needed) {
                this.noiseBiomes = (Holder<Biome>[]) new Holder[needed];
                this.fiddle = new double[needed * 3];
            }
        }
        this.fill(source, seed);
    }

    /**
     * @author Chunking
     * @reason Hoist 8 corner biomes/fiddles and factor dx^2+dz^2 out of inner y loop.
     */
    @Overwrite
    private void fillWithQuery(
            PalettedContainer<Holder<Biome>> container,
            int minX,
            int minY,
            int minZ,
            int xStart,
            int yStart,
            int zStart,
            int xEnd,
            int zEnd,
            int yEnd
    ) {
        int i0 = minX + xStart - 2;
        int j0 = minY + yStart - 2;
        int k0 = minZ + zStart - 2;
        int qx = (i0 >> 2) - this.minQuartX;
        int qy = (j0 >> 2) - this.minQuartY;
        int qz = (k0 >> 2) - this.minQuartZ;
        if (((minX + xEnd - 2) >> 2) - this.minQuartX != qx
                || ((minY + yEnd - 2) >> 2) - this.minQuartY != qy
                || ((minZ + zEnd - 2) >> 2) - this.minQuartZ != qz) {
            for (int x = xStart; x <= xEnd; x++) {
                for (int z = zStart; z <= zEnd; z++) {
                    for (int y = yStart; y <= yEnd; y++) {
                        container.setUnchecked(x, y, z, this.getBiome(minX + x, minY + y, minZ + z));
                    }
                }
            }
            return;
        }
        int ys = this.ySize;
        int strideX = 6 * ys;
        int g0 = (qx * 6 + qz) * ys + qy;
        int g1 = g0 + 1;
        int g2 = g0 + ys;
        int g3 = g2 + 1;
        int g4 = g0 + strideX;
        int g5 = g4 + 1;
        int g6 = g4 + ys;
        int g7 = g6 + 1;

        Holder<Biome>[] nb = this.noiseBiomes;
        Holder<Biome> b0 = nb[g0], b1 = nb[g1], b2 = nb[g2], b3 = nb[g3];
        Holder<Biome> b4 = nb[g4], b5 = nb[g5], b6 = nb[g6], b7 = nb[g7];

        // 8-corner uniform fast path: skip all Voronoi math and fiddle loads
        if (b0 == b1 && b0 == b2 && b0 == b3 && b0 == b4 && b0 == b5 && b0 == b6 && b0 == b7) {
            if ((Object) container instanceof PalettedContainerAccess<?> rawAcc) {
                @SuppressWarnings("unchecked")
                PalettedContainerAccess<Holder<Biome>> acc = (PalettedContainerAccess<Holder<Biome>>) rawAcc;
                PalettedDataAccess<Holder<Biome>> da = acc.chunking$dataAccess();
                if (da != null) {
                    int id0 = da.chunking$palette().idFor(b0, container);
                    PalettedDataAccess<Holder<Biome>> finalDa = acc.chunking$dataAccess();
                    if (finalDa != null) {
                        BitStorage st = finalDa.chunking$storage();
                        for (int x = xStart; x <= xEnd; x++) {
                            for (int z = zStart; z <= zEnd; z++) {
                                int zx = (z << 4) | x;
                                for (int y = yStart; y <= yEnd; y++) {
                                    st.set((y << 8) | zx, id0);
                                }
                            }
                        }
                        return;
                    }
                }
            }
            for (int x = xStart; x <= xEnd; x++) {
                for (int z = zStart; z <= zEnd; z++) {
                    for (int y = yStart; y <= yEnd; y++) {
                        container.setUnchecked(x, y, z, b0);
                    }
                }
            }
            return;
        }

        double[] fid = this.fiddle;
        int f0 = g0 * 3, f1 = g1 * 3, f2 = g2 * 3, f3 = g3 * 3;
        int f4 = g4 * 3, f5 = g5 * 3, f6 = g6 * 3, f7 = g7 * 3;

        double fx0 = fid[f0], fy0 = fid[f0 + 1], fz0 = fid[f0 + 2];
        double fx1 = fid[f1], fy1 = fid[f1 + 1], fz1 = fid[f1 + 2];
        double fx2 = fid[f2], fy2 = fid[f2 + 1], fz2 = fid[f2 + 2];
        double fx3 = fid[f3], fy3 = fid[f3 + 1], fz3 = fid[f3 + 2];
        double fx4 = fid[f4], fy4 = fid[f4 + 1], fz4 = fid[f4 + 2];
        double fx5 = fid[f5], fy5 = fid[f5 + 1], fz5 = fid[f5 + 2];
        double fx6 = fid[f6], fy6 = fid[f6 + 1], fz6 = fid[f6 + 2];
        double fx7 = fid[f7], fy7 = fid[f7 + 1], fz7 = fid[f7 + 2];

        // Pre-resolve corner palette IDs once (eliminates LinearPalette.idFor per block)
        BitStorage fastStorage = null;
        Strategy<Holder<Biome>> fastStrategy = null;
        int id0 = 0, id1 = 0, id2 = 0, id3 = 0, id4 = 0, id5 = 0, id6 = 0, id7 = 0;
        if ((Object) container instanceof PalettedContainerAccess<?> rawAcc) {
            @SuppressWarnings("unchecked")
            PalettedContainerAccess<Holder<Biome>> acc = (PalettedContainerAccess<Holder<Biome>>) rawAcc;
            PalettedDataAccess<Holder<Biome>> da = acc.chunking$dataAccess();
            Strategy<Holder<Biome>> st = acc.chunking$strategy();
            if (da != null && st != null) {
                Palette<Holder<Biome>> pal = da.chunking$palette();
                id0 = pal.idFor(b0, container);
                id1 = (b1 == b0) ? id0 : acc.chunking$dataAccess().chunking$palette().idFor(b1, container);
                id2 = (b2 == b0) ? id0 : (b2 == b1) ? id1 : acc.chunking$dataAccess().chunking$palette().idFor(b2, container);
                id3 = (b3 == b0) ? id0 : (b3 == b1) ? id1 : (b3 == b2) ? id2 : acc.chunking$dataAccess().chunking$palette().idFor(b3, container);
                id4 = (b4 == b0) ? id0 : (b4 == b1) ? id1 : (b4 == b2) ? id2 : (b4 == b3) ? id3 : acc.chunking$dataAccess().chunking$palette().idFor(b4, container);
                id5 = (b5 == b0) ? id0 : (b5 == b1) ? id1 : (b5 == b2) ? id2 : (b5 == b3) ? id3 : (b5 == b4) ? id4 : acc.chunking$dataAccess().chunking$palette().idFor(b5, container);
                id6 = (b6 == b0) ? id0 : (b6 == b1) ? id1 : (b6 == b2) ? id2 : (b6 == b3) ? id3 : (b6 == b4) ? id4 : (b6 == b5) ? id5 : acc.chunking$dataAccess().chunking$palette().idFor(b6, container);
                id7 = (b7 == b0) ? id0 : (b7 == b1) ? id1 : (b7 == b2) ? id2 : (b7 == b3) ? id3 : (b7 == b4) ? id4 : (b7 == b5) ? id5 : (b7 == b6) ? id6 : acc.chunking$dataAccess().chunking$palette().idFor(b7, container);
                PalettedDataAccess<Holder<Biome>> finalDa = acc.chunking$dataAccess();
                if (finalDa != null && finalDa == da) {
                    fastStorage = finalDa.chunking$storage();
                    fastStrategy = st;
                } else if (finalDa != null) {
                    // Palette resized during resolution — re-resolve IDs against the final palette
                    Palette<Holder<Biome>> fp = finalDa.chunking$palette();
                    id0 = fp.idFor(b0, container);
                    id1 = (b1 == b0) ? id0 : fp.idFor(b1, container);
                    id2 = (b2 == b0) ? id0 : (b2 == b1) ? id1 : fp.idFor(b2, container);
                    id3 = (b3 == b0) ? id0 : (b3 == b1) ? id1 : (b3 == b2) ? id2 : fp.idFor(b3, container);
                    id4 = (b4 == b0) ? id0 : (b4 == b1) ? id1 : (b4 == b2) ? id2 : (b4 == b3) ? id3 : fp.idFor(b4, container);
                    id5 = (b5 == b0) ? id0 : (b5 == b1) ? id1 : (b5 == b2) ? id2 : (b5 == b3) ? id3 : (b5 == b4) ? id4 : fp.idFor(b5, container);
                    id6 = (b6 == b0) ? id0 : (b6 == b1) ? id1 : (b6 == b2) ? id2 : (b6 == b3) ? id3 : (b6 == b4) ? id4 : (b6 == b5) ? id5 : fp.idFor(b6, container);
                    id7 = (b7 == b0) ? id0 : (b7 == b1) ? id1 : (b7 == b2) ? id2 : (b7 == b3) ? id3 : (b7 == b4) ? id4 : (b7 == b5) ? id5 : (b7 == b6) ? id6 : fp.idFor(b7, container);
                    fastStorage = finalDa.chunking$storage();
                    fastStrategy = st;
                }
            }
        }

        if (fastStorage != null) {
            for (int x = xStart; x <= xEnd; x++) {
                double dx = ((minX + x - 2) & 3) * 0.25D;
                double dx1 = dx - 1.0D;
                double tx0 = dx + fx0, tx1 = dx + fx1, tx2 = dx + fx2, tx3 = dx + fx3;
                double tx4 = dx1 + fx4, tx5 = dx1 + fx5, tx6 = dx1 + fx6, tx7 = dx1 + fx7;
                double x2_0 = tx0 * tx0, x2_1 = tx1 * tx1, x2_2 = tx2 * tx2, x2_3 = tx3 * tx3;
                double x2_4 = tx4 * tx4, x2_5 = tx5 * tx5, x2_6 = tx6 * tx6, x2_7 = tx7 * tx7;

                for (int z = zStart; z <= zEnd; z++) {
                    double dz = ((minZ + z - 2) & 3) * 0.25D;
                    double dz1 = dz - 1.0D;
                    double tz0 = dz + fz0, tz1 = dz + fz1, tz2 = dz1 + fz2, tz3 = dz1 + fz3;
                    double tz4 = dz + fz4, tz5 = dz + fz5, tz6 = dz1 + fz6, tz7 = dz1 + fz7;
                    double xz0 = x2_0 + tz0 * tz0, xz1 = x2_1 + tz1 * tz1;
                    double xz2 = x2_2 + tz2 * tz2, xz3 = x2_3 + tz3 * tz3;
                    double xz4 = x2_4 + tz4 * tz4, xz5 = x2_5 + tz5 * tz5;
                    double xz6 = x2_6 + tz6 * tz6, xz7 = x2_7 + tz7 * tz7;

                    for (int y = yStart; y <= yEnd; y++) {
                        double dy = ((minY + y - 2) & 3) * 0.25D;
                        double dy1 = dy - 1.0D;
                        double ty0 = dy + fy0, ty1 = dy1 + fy1, ty2 = dy + fy2, ty3 = dy1 + fy3;
                        double ty4 = dy + fy4, ty5 = dy1 + fy5, ty6 = dy + fy6, ty7 = dy1 + fy7;

                        double best = xz0 + ty0 * ty0;
                        int bestId = id0;
                        double d;
                        if ((d = xz1 + ty1 * ty1) < best) { best = d; bestId = id1; }
                        if ((d = xz2 + ty2 * ty2) < best) { best = d; bestId = id2; }
                        if ((d = xz3 + ty3 * ty3) < best) { best = d; bestId = id3; }
                        if ((d = xz4 + ty4 * ty4) < best) { best = d; bestId = id4; }
                        if ((d = xz5 + ty5 * ty5) < best) { best = d; bestId = id5; }
                        if ((d = xz6 + ty6 * ty6) < best) { best = d; bestId = id6; }
                        if ((d = xz7 + ty7 * ty7) < best) { bestId = id7; }
                        fastStorage.set((y << 8) | (z << 4) | x, bestId);
                    }
                }
            }
            return;
        }

        for (int x = xStart; x <= xEnd; x++) {
            double dx = ((minX + x - 2) & 3) * 0.25D;
            double dx1 = dx - 1.0D;
            double tx0 = dx + fx0, tx1 = dx + fx1, tx2 = dx + fx2, tx3 = dx + fx3;
            double tx4 = dx1 + fx4, tx5 = dx1 + fx5, tx6 = dx1 + fx6, tx7 = dx1 + fx7;
            double x2_0 = tx0 * tx0, x2_1 = tx1 * tx1, x2_2 = tx2 * tx2, x2_3 = tx3 * tx3;
            double x2_4 = tx4 * tx4, x2_5 = tx5 * tx5, x2_6 = tx6 * tx6, x2_7 = tx7 * tx7;

            for (int z = zStart; z <= zEnd; z++) {
                double dz = ((minZ + z - 2) & 3) * 0.25D;
                double dz1 = dz - 1.0D;
                double tz0 = dz + fz0, tz1 = dz + fz1, tz2 = dz1 + fz2, tz3 = dz1 + fz3;
                double tz4 = dz + fz4, tz5 = dz + fz5, tz6 = dz1 + fz6, tz7 = dz1 + fz7;
                double xz0 = x2_0 + tz0 * tz0, xz1 = x2_1 + tz1 * tz1;
                double xz2 = x2_2 + tz2 * tz2, xz3 = x2_3 + tz3 * tz3;
                double xz4 = x2_4 + tz4 * tz4, xz5 = x2_5 + tz5 * tz5;
                double xz6 = x2_6 + tz6 * tz6, xz7 = x2_7 + tz7 * tz7;

                for (int y = yStart; y <= yEnd; y++) {
                    double dy = ((minY + y - 2) & 3) * 0.25D;
                    double dy1 = dy - 1.0D;
                    double ty0 = dy + fy0, ty1 = dy1 + fy1, ty2 = dy + fy2, ty3 = dy1 + fy3;
                    double ty4 = dy + fy4, ty5 = dy1 + fy5, ty6 = dy + fy6, ty7 = dy1 + fy7;

                    double best = xz0 + ty0 * ty0;
                    Holder<Biome> bestB = b0;
                    double d;
                    if ((d = xz1 + ty1 * ty1) < best) { best = d; bestB = b1; }
                    if ((d = xz2 + ty2 * ty2) < best) { best = d; bestB = b2; }
                    if ((d = xz3 + ty3 * ty3) < best) { best = d; bestB = b3; }
                    if ((d = xz4 + ty4 * ty4) < best) { best = d; bestB = b4; }
                    if ((d = xz5 + ty5 * ty5) < best) { best = d; bestB = b5; }
                    if ((d = xz6 + ty6 * ty6) < best) { best = d; bestB = b6; }
                    if ((d = xz7 + ty7 * ty7) < best) { bestB = b7; }
                    container.setUnchecked(x, y, z, bestB);
                }
            }
        }
    }

    /**
     * @author Chunking
     * @reason Nearest-corner-first Voronoi pruning with inline fiddle[] reads.
     */
    @Overwrite
    public Holder<Biome> getBiome(int bx, int by, int bz) {
        int i = bx - 2;
        int j = by - 2;
        int k = bz - 2;
        int qx = (i >> 2) - this.minQuartX;
        int qy = (j >> 2) - this.minQuartY;
        int qz = (k >> 2) - this.minQuartZ;
        int ix = i & 3;
        int iy = j & 3;
        int iz = k & 3;
        double dx = ix * 0.25D;
        double dy = iy * 0.25D;
        double dz = iz * 0.25D;
        double dx1 = dx - 1.0D;
        double dy1 = dy - 1.0D;
        double dz1 = dz - 1.0D;

        double minX0 = CHUNKING$MIN_SQ_0[ix];
        double minX1 = CHUNKING$MIN_SQ_1[ix];
        double minY0 = CHUNKING$MIN_SQ_0[iy];
        double minY1 = CHUNKING$MIN_SQ_1[iy];
        double minZ0 = CHUNKING$MIN_SQ_0[iz];
        double minZ1 = CHUNKING$MIN_SQ_1[iz];

        int ys = this.ySize;
        int strideX = 6 * ys;
        int baseIdx = (qx * 6 + qz) * ys + qy;
        double[] fid = this.fiddle;

        int c0 = ((ix >= 2) ? 4 : 0) | ((iy >= 2) ? 2 : 0) | ((iz >= 2) ? 1 : 0);
        int bestIdx = c0;
        int bestGrid = baseIdx + ((c0 & 4) != 0 ? strideX : 0) + ((c0 & 1) != 0 ? ys : 0) + ((c0 & 2) != 0 ? 1 : 0);
        int f0 = bestGrid * 3;
        double fx0 = ((c0 & 4) == 0 ? dx : dx1) + fid[f0];
        double fy0 = ((c0 & 2) == 0 ? dy : dy1) + fid[f0 + 1];
        double fz0 = ((c0 & 1) == 0 ? dz : dz1) + fid[f0 + 2];
        double bestDist = fx0 * fx0 + fy0 * fy0 + fz0 * fz0;

        for (int c = 0; c < 8; c++) {
            if (c == c0) {
                continue;
            }
            boolean z0 = (c & 1) == 0;
            boolean y0 = (c & 2) == 0;
            boolean x0 = (c & 4) == 0;
            double minSq = (x0 ? minX0 : minX1) + (y0 ? minY0 : minY1) + (z0 ? minZ0 : minZ1);
            if (minSq <= bestDist) {
                int g = baseIdx + (x0 ? 0 : strideX) + (z0 ? 0 : ys) + (y0 ? 0 : 1);
                int f = g * 3;
                double fx = (x0 ? dx : dx1) + fid[f];
                double fy = (y0 ? dy : dy1) + fid[f + 1];
                double fz = (z0 ? dz : dz1) + fid[f + 2];
                double dist = fx * fx + fy * fy + fz * fz;
                if (dist < bestDist || (dist == bestDist && c < bestIdx)) {
                    bestIdx = c;
                    bestGrid = g;
                    bestDist = dist;
                }
            }
        }
        return this.noiseBiomes[bestGrid];
    }
}
