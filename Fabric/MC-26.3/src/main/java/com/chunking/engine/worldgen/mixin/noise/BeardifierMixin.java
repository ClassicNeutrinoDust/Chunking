package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import com.chunking.engine.worldgen.noise.BeardifierAccess;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.pools.JigsawJunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;
import java.util.List;

// flat arrays, cached LUTs, and piece-outer Y-clamped loops matching 26.3
@Mixin(Beardifier.class)
public abstract class BeardifierMixin implements BeardifierAccess {
    @Shadow
    @Final
    private List<Beardifier.Rigid> pieces;

    @Shadow
    @Final
    private List<JigsawJunction> junctions;

    @Shadow
    @Final
    private BoundingBox affectedBox;

    @Shadow
    private static float getBeardContribution(int dx, int dy, int dz, int dyToGround) {
        throw new AssertionError();
    }

    @Shadow
    private static float getBuryContribution(float dx, float dy, float dz) {
        throw new AssertionError();
    }

    // dx, dz in [0..11], dy in [-12..11] -> ((dz * 12 + dx) * 24) + (dy + 12)
    @Unique
    private static final float[] CHUNKING$BEARD_SCALED = chunking$buildBeardScaledTable();
    // dx, dz in [0..5], |dy| in [0..11] -> ((dz * 6 + dx) * 12) + |dy|
    @Unique
    private static final float[] CHUNKING$BURY_TABLE = chunking$buildBuryTable();
    // dx, dz, dy in [0..11] -> ((dz * 12 + dx) * 12) + dy
    @Unique
    private static final float[] CHUNKING$ENCAP_TABLE = chunking$buildEncapTable();

    @Unique
    private static float[] chunking$buildBeardScaledTable() {
        float[] t = new float[12 * 12 * 24];
        for (int dz = 0; dz < 12; dz++) {
            for (int dx = 0; dx < 12; dx++) {
                int base = (dz * 12 + dx) * 24;
                for (int dy = -12; dy < 12; dy++) {
                    t[base + (dy + 12)] = getBeardContribution(dx, dy, dz, dy) * 0.8F;
                }
            }
        }
        return t;
    }

    @Unique
    private static float[] chunking$buildBuryTable() {
        float[] t = new float[6 * 6 * 12];
        for (int dz = 0; dz < 6; dz++) {
            for (int dx = 0; dx < 6; dx++) {
                int base = (dz * 6 + dx) * 12;
                for (int ady = 0; ady < 12; ady++) {
                    t[base + ady] = getBuryContribution((float) dx, (float) ady / 2.0F, (float) dz);
                }
            }
        }
        return t;
    }

    @Unique
    private static float[] chunking$buildEncapTable() {
        float[] t = new float[12 * 12 * 12];
        for (int dz = 0; dz < 12; dz++) {
            for (int dx = 0; dx < 12; dx++) {
                int base = (dz * 12 + dx) * 12;
                for (int dy = 0; dy < 12; dy++) {
                    t[base + dy] = getBuryContribution((float) dx / 2.0F, (float) dy / 2.0F, (float) dz / 2.0F) * 0.8F;
                }
            }
        }
        return t;
    }

    @Unique
    private static int chunking$ceilDiv(int a, int step) {
        return Math.floorDiv(a + step - 1, step);
    }

    @Unique
    private int chunking$pieceCount;

    @Unique
    private JigsawJunction[] chunking$junctionsArr;

    @Unique
    private int[] chunking$boxMinX;
    @Unique
    private int[] chunking$boxMaxX;
    @Unique
    private int[] chunking$boxMinY;
    @Unique
    private int[] chunking$boxMaxY;
    @Unique
    private int[] chunking$boxMinZ;
    @Unique
    private int[] chunking$boxMaxZ;
    @Unique
    private int[] chunking$groundY;
    @Unique
    private byte[] chunking$mode; // 1=BURY, 2=BEARD_THIN, 3=BEARD_BOX, 4=ENCAPSULATE

    @Inject(method = "<init>", at = @At("RETURN"))
    private void chunking$initFlatArrays(CallbackInfo ci) {
        int rawCount = this.pieces.size();
        if (rawCount > 0) {
            int active = 0;
            for (int i = 0; i < rawCount; i++) {
                byte m = switch (this.pieces.get(i).terrainAdjustment()) {
                    case NONE -> 0;
                    case BURY -> 1;
                    case BEARD_THIN -> 2;
                    case BEARD_BOX -> 3;
                    case ENCAPSULATE -> 4;
                };
                if (m != 0) {
                    active++;
                }
            }
            if (active > 0) {
                this.chunking$pieceCount = active;
                int[] minX = new int[active], maxX = new int[active];
                int[] minY = new int[active], maxY = new int[active];
                int[] minZ = new int[active], maxZ = new int[active];
                int[] groundY = new int[active];
                byte[] mode = new byte[active];
                int w = 0;
                for (int i = 0; i < rawCount; i++) {
                    Beardifier.Rigid r = this.pieces.get(i);
                    byte m = switch (r.terrainAdjustment()) {
                        case NONE -> 0;
                        case BURY -> 1;
                        case BEARD_THIN -> 2;
                        case BEARD_BOX -> 3;
                        case ENCAPSULATE -> 4;
                    };
                    if (m == 0) {
                        continue;
                    }
                    BoundingBox b = r.box();
                    minX[w] = b.minX();
                    maxX[w] = b.maxX();
                    minY[w] = b.minY();
                    maxY[w] = b.maxY();
                    minZ[w] = b.minZ();
                    maxZ[w] = b.maxZ();
                    groundY[w] = b.minY() + r.groundLevelDelta();
                    mode[w] = m;
                    w++;
                }
                this.chunking$boxMinX = minX;
                this.chunking$boxMaxX = maxX;
                this.chunking$boxMinY = minY;
                this.chunking$boxMaxY = maxY;
                this.chunking$boxMinZ = minZ;
                this.chunking$boxMaxZ = maxZ;
                this.chunking$groundY = groundY;
                this.chunking$mode = mode;
            }
        }
        int nj = this.junctions.size();
        if (nj > 0) {
            this.chunking$junctionsArr = this.junctions.toArray(new JigsawJunction[0]);
        }
    }

    @Override
    public boolean chunking$isEmptyFor(DensityVolume vol) {
        BoundingBox box = this.affectedBox;
        return box == null || (this.chunking$pieceCount == 0 && this.chunking$junctionsArr == null) || !vol.intersects(box);
    }

    @Override
    public int chunking$maxBlockY() {
        BoundingBox box = this.affectedBox;
        return box != null ? box.maxY() : Integer.MIN_VALUE;
    }

    /**
     * @author Chunking
     * @reason Piece-outer Y-clamped loops with precomputed LUTs avoid per-column piece scanning.
     */
    @Overwrite
    public void sampleVolume(SamplerContext ctx, DensityBuffer buffer, DensityVolume volume) {
        float[] out = ((DensityBufferAccessor) buffer).chunking$values();
        int size = buffer.size();
        Arrays.fill(out, 0, size, 0.0F);
        this.chunking$addToVolume(out, volume);
    }

    @Override
    public void chunking$addToVolume(float[] out, DensityVolume volume) {
        BoundingBox box = this.affectedBox;
        if (box == null || !volume.intersects(box)) {
            return;
        }
        int np = this.chunking$pieceCount;
        JigsawJunction[] ja = this.chunking$junctionsArr;
        if (np == 0 && ja == null) {
            return;
        }

        int minBX = volume.minBlockX();
        int minBY = volume.minBlockY();
        int minBZ = volume.minBlockZ();
        int stepX = volume.stepBlockX();
        int stepY = volume.stepBlockY();
        int stepZ = volume.stepBlockZ();
        int sizeX = volume.sizeX();
        int sizeY = volume.sizeY();
        int sizeZ = volume.sizeZ();

        int startX = Math.max(0, chunking$ceilDiv(box.minX() - minBX, stepX));
        int startY = Math.max(0, chunking$ceilDiv(box.minY() - minBY, stepY));
        int startZ = Math.max(0, chunking$ceilDiv(box.minZ() - minBZ, stepZ));
        int endX = Math.min(sizeX - 1, Math.floorDiv(box.maxX() - minBX, stepX));
        int endY = Math.min(sizeY - 1, Math.floorDiv(box.maxY() - minBY, stepY));
        int endZ = Math.min(sizeZ - 1, Math.floorDiv(box.maxZ() - minBZ, stepZ));
        if (startX > endX || startY > endY || startZ > endZ) {
            return;
        }

        int strideZ = sizeX * sizeY;
        if (np > 0) {
            int[] minXArr = this.chunking$boxMinX, maxXArr = this.chunking$boxMaxX;
            int[] minYArr = this.chunking$boxMinY, maxYArr = this.chunking$boxMaxY;
            int[] minZArr = this.chunking$boxMinZ, maxZArr = this.chunking$boxMaxZ;
            int[] groundYArr = this.chunking$groundY;
            byte[] modeArr = this.chunking$mode;
            float[] beardTable = CHUNKING$BEARD_SCALED;
            float[] buryTable = CHUNKING$BURY_TABLE;
            float[] encapTable = CHUNKING$ENCAP_TABLE;

            for (int i = 0; i < np; i++) {
                byte m = modeArr[i];
                int pMinX = minXArr[i], pMaxX = maxXArr[i];
                int pMinZ = minZArr[i], pMaxZ = maxZArr[i];
                int reachXZ = (m == 1) ? 5 : 11;
                int pxStart = Math.max(startX, chunking$ceilDiv(pMinX - reachXZ - minBX, stepX));
                int pxEnd = Math.min(endX, Math.floorDiv(pMaxX + reachXZ - minBX, stepX));
                if (pxStart > pxEnd) continue;
                int pzStart = Math.max(startZ, chunking$ceilDiv(pMinZ - reachXZ - minBZ, stepZ));
                int pzEnd = Math.min(endZ, Math.floorDiv(pMaxZ + reachXZ - minBZ, stepZ));
                if (pzStart > pzEnd) continue;

                int groundY = groundYArr[i];
                if (m == 1) {
                    int pyStart = Math.max(startY, chunking$ceilDiv(groundY - 11 - minBY, stepY));
                    int pyEnd = Math.min(endY, Math.floorDiv(groundY + 11 - minBY, stepY));
                    if (pyStart > pyEnd) continue;
                    for (int zi = pzStart; zi <= pzEnd; zi++) {
                        int bz = minBZ + zi * stepZ;
                        int dz = Math.max(0, Math.max(pMinZ - bz, bz - pMaxZ));
                        int dz2 = dz * dz;
                        int zOff = zi * strideZ;
                        int dzBase = dz * 6;
                        for (int xi = pxStart; xi <= pxEnd; xi++) {
                            int bx = minBX + xi * stepX;
                            int dx = Math.max(0, Math.max(pMinX - bx, bx - pMaxX));
                            if (dx * dx + dz2 >= 36) continue;
                            int zxOff = zOff + xi * sizeY;
                            int base = (dzBase + dx) * 12;
                            for (int yi = pyStart; yi <= pyEnd; yi++) {
                                int ady = Math.abs((minBY + yi * stepY) - groundY);
                                out[zxOff + yi] += buryTable[base + ady];
                            }
                        }
                    }
                } else if (m == 2) {
                    int pyStart = Math.max(startY, chunking$ceilDiv(groundY - 12 - minBY, stepY));
                    int pyEnd = Math.min(endY, Math.floorDiv(groundY + 11 - minBY, stepY));
                    if (pyStart > pyEnd) continue;
                    for (int zi = pzStart; zi <= pzEnd; zi++) {
                        int bz = minBZ + zi * stepZ;
                        int dz = Math.max(0, Math.max(pMinZ - bz, bz - pMaxZ));
                        int zOff = zi * strideZ;
                        int dzBase = dz * 12;
                        for (int xi = pxStart; xi <= pxEnd; xi++) {
                            int bx = minBX + xi * stepX;
                            int dx = Math.max(0, Math.max(pMinX - bx, bx - pMaxX));
                            int zxOff = zOff + xi * sizeY;
                            int base = (dzBase + dx) * 24 + 12;
                            if (stepY == 1) {
                                int dy = (minBY + pyStart) - groundY;
                                for (int yi = pyStart; yi <= pyEnd; yi++, dy++) {
                                    out[zxOff + yi] += beardTable[base + dy];
                                }
                            } else {
                                for (int yi = pyStart; yi <= pyEnd; yi++) {
                                    int dy = (minBY + yi * stepY) - groundY;
                                    out[zxOff + yi] += beardTable[base + dy];
                                }
                            }
                        }
                    }
                } else if (m == 3) {
                    int pMaxY = maxYArr[i];
                    int pyStart = Math.max(startY, chunking$ceilDiv(groundY - 11 - minBY, stepY));
                    int pyEnd = Math.min(endY, Math.floorDiv(pMaxY + 11 - minBY, stepY));
                    if (pyStart > pyEnd) continue;
                    for (int zi = pzStart; zi <= pzEnd; zi++) {
                        int bz = minBZ + zi * stepZ;
                        int dz = Math.max(0, Math.max(pMinZ - bz, bz - pMaxZ));
                        int zOff = zi * strideZ;
                        for (int xi = pxStart; xi <= pxEnd; xi++) {
                            int bx = minBX + xi * stepX;
                            int dx = Math.max(0, Math.max(pMinX - bx, bx - pMaxX));
                            int zxOff = zOff + xi * sizeY;
                            for (int yi = pyStart; yi <= pyEnd; yi++) {
                                int by = minBY + yi * stepY;
                                int dy = Math.max(0, Math.max(groundY - by, by - pMaxY));
                                out[zxOff + yi] += getBeardContribution(dx, dy, dz, by - groundY) * 0.8F;
                            }
                        }
                    }
                } else {
                    int pMinY = minYArr[i];
                    int pMaxY = maxYArr[i];
                    int pyStart = Math.max(startY, chunking$ceilDiv(pMinY - 11 - minBY, stepY));
                    int pyEnd = Math.min(endY, Math.floorDiv(pMaxY + 11 - minBY, stepY));
                    if (pyStart > pyEnd) continue;
                    for (int zi = pzStart; zi <= pzEnd; zi++) {
                        int bz = minBZ + zi * stepZ;
                        int dz = Math.max(0, Math.max(pMinZ - bz, bz - pMaxZ));
                        int dz2 = dz * dz;
                        int zOff = zi * strideZ;
                        int dzBase = dz * 12;
                        for (int xi = pxStart; xi <= pxEnd; xi++) {
                            int bx = minBX + xi * stepX;
                            int dx = Math.max(0, Math.max(pMinX - bx, bx - pMaxX));
                            if (dx * dx + dz2 >= 144) continue;
                            int zxOff = zOff + xi * sizeY;
                            int base = (dzBase + dx) * 12;
                            for (int yi = pyStart; yi <= pyEnd; yi++) {
                                int by = minBY + yi * stepY;
                                int dy = Math.max(0, Math.max(pMinY - by, by - pMaxY));
                                out[zxOff + yi] += encapTable[base + dy];
                            }
                        }
                    }
                }
            }
        }

        if (ja != null) {
            for (int k = 0, nj = ja.length; k < nj; k++) {
                JigsawJunction jj = ja[k];
                int sx = jj.getSourceX();
                int sgY = jj.getSourceGroundY();
                int sz = jj.getSourceZ();
                int pxStart = Math.max(startX, chunking$ceilDiv(sx - 12 - minBX, stepX));
                int pxEnd = Math.min(endX, Math.floorDiv(sx + 11 - minBX, stepX));
                if (pxStart > pxEnd) continue;
                int pzStart = Math.max(startZ, chunking$ceilDiv(sz - 12 - minBZ, stepZ));
                int pzEnd = Math.min(endZ, Math.floorDiv(sz + 11 - minBZ, stepZ));
                if (pzStart > pzEnd) continue;
                int pyStart = Math.max(startY, chunking$ceilDiv(sgY - 12 - minBY, stepY));
                int pyEnd = Math.min(endY, Math.floorDiv(sgY + 11 - minBY, stepY));
                if (pyStart > pyEnd) continue;
                for (int zi = pzStart; zi <= pzEnd; zi++) {
                    int jz = (minBZ + zi * stepZ) - sz;
                    int zOff = zi * strideZ;
                    for (int xi = pxStart; xi <= pxEnd; xi++) {
                        int jx = (minBX + xi * stepX) - sx;
                        int zxOff = zOff + xi * sizeY;
                        for (int yi = pyStart; yi <= pyEnd; yi++) {
                            int jy = (minBY + yi * stepY) - sgY;
                            out[zxOff + yi] += getBeardContribution(jx, jy, jz, jy) * 0.4F;
                        }
                    }
                }
            }
        }
    }

    /**
     * @author Chunking
     * @reason Primitive float return (no CIR<Float> boxing) with flat primitive arrays and LUTs matching vanilla MC 26.3.
     */
    @Overwrite
    private float sampleValueUnchecked(int x, int y, int z) {
        float acc = 0.0F;
        int np = this.chunking$pieceCount;
        if (np > 0) {
            int[] minX = this.chunking$boxMinX, maxX = this.chunking$boxMaxX;
            int[] minY = this.chunking$boxMinY, maxY = this.chunking$boxMaxY;
            int[] minZ = this.chunking$boxMinZ, maxZ = this.chunking$boxMaxZ;
            int[] groundYArr = this.chunking$groundY;
            byte[] mode = this.chunking$mode;
            float[] beardTable = CHUNKING$BEARD_SCALED;
            float[] buryTable = CHUNKING$BURY_TABLE;
            float[] encapTable = CHUNKING$ENCAP_TABLE;
            for (int i = 0; i < np; i++) {
                byte m = mode[i];
                int dx = Math.max(0, Math.max(minX[i] - x, x - maxX[i]));
                int reach = (m == 1) ? 5 : 11;
                if (dx > reach) continue;
                int dz = Math.max(0, Math.max(minZ[i] - z, z - maxZ[i]));
                if (dz > reach) continue;
                int groundY = groundYArr[i];
                if (m == 1) {
                    int ady = Math.abs(y - groundY);
                    if (ady < 12) {
                        acc += buryTable[(dz * 6 + dx) * 12 + ady];
                    }
                } else if (m == 2) {
                    int dy = y - groundY;
                    if (dy >= -12 && dy < 12) {
                        acc += beardTable[((dz * 12 + dx) * 24) + (dy + 12)];
                    }
                } else if (m == 3) {
                    int dy = Math.max(0, Math.max(groundY - y, y - maxY[i]));
                    if (dy < 12) {
                        acc += getBeardContribution(dx, dy, dz, y - groundY) * 0.8F;
                    }
                } else {
                    int dy = Math.max(0, Math.max(minY[i] - y, y - maxY[i]));
                    if (dy < 12) {
                        acc += encapTable[((dz * 12 + dx) * 12) + dy];
                    }
                }
            }
        }
        JigsawJunction[] ja = this.chunking$junctionsArr;
        if (ja != null) {
            for (int i = 0, n = ja.length; i < n; i++) {
                JigsawJunction jj = ja[i];
                int dx = x - jj.getSourceX();
                int dy = y - jj.getSourceGroundY();
                int dz = z - jj.getSourceZ();
                if (dx >= -12 && dx < 12 && dy >= -12 && dy < 12 && dz >= -12 && dz < 12) {
                    acc += getBeardContribution(dx, dy, dz, dy) * 0.4F;
                }
            }
        }
        return acc;
    }
}
