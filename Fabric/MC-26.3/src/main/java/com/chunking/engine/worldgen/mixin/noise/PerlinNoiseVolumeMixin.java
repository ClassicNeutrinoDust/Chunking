package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.noise.NativeAvx2;
import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import com.chunking.engine.worldgen.noise.NoiseStackAccess;
import java.lang.foreign.MemorySegment;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.synth.GradientNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;

// addToVolume (native AVX2/NEON or cached tables) and branchless LUT
@Mixin(PerlinNoise.class)
public abstract class PerlinNoiseVolumeMixin extends GradientNoise implements NoiseStackAccess {
    @Unique
    private static final float[] CHUNKING$GX = {
            1, -1, 1, -1, 1, -1, 1, -1, 0, 0, 0, 0, 1, 0, -1, 0
    };
    @Unique
    private static final float[] CHUNKING$GY = {
            1, 1, -1, -1, 0, 0, 0, 0, 1, -1, 1, -1, 1, -1, 1, -1
    };
    @Unique
    private static final float[] CHUNKING$GZ = {
            0, 0, 0, 0, 1, 1, -1, -1, 1, 1, -1, -1, 0, 1, 0, -1
    };
    @Unique
    private static final double CHUNKING$WRAP_HALF = 1.6777216E7D;

    @Unique
    private static final class VolumeScratch {
        int[] xGrid = new int[32];
        float[] fx = new float[32];
        float[] sx = new float[32];
        MemorySegment xGridSeg = MemorySegment.ofArray(this.xGrid);
        MemorySegment fxSeg = MemorySegment.ofArray(this.fx);
        MemorySegment sxSeg = MemorySegment.ofArray(this.sx);

        int[] yGrid = new int[512];
        float[] fy = new float[512];
        float[] sy = new float[512];
        MemorySegment yGridSeg = MemorySegment.ofArray(this.yGrid);
        MemorySegment fySeg = MemorySegment.ofArray(this.fy);
        MemorySegment sySeg = MemorySegment.ofArray(this.sy);

        int[] zGrid = new int[32];
        float[] fz = new float[32];
        float[] sz = new float[32];
        MemorySegment zGridSeg = MemorySegment.ofArray(this.zGrid);
        MemorySegment fzSeg = MemorySegment.ofArray(this.fz);
        MemorySegment szSeg = MemorySegment.ofArray(this.sz);

        void ensure(int nx, int ny, int nz) {
            if (nx > this.xGrid.length) {
                this.xGrid = new int[nx];
                this.fx = new float[nx];
                this.sx = new float[nx];
                this.xGridSeg = MemorySegment.ofArray(this.xGrid);
                this.fxSeg = MemorySegment.ofArray(this.fx);
                this.sxSeg = MemorySegment.ofArray(this.sx);
            }
            if (ny > this.yGrid.length) {
                this.yGrid = new int[ny];
                this.fy = new float[ny];
                this.sy = new float[ny];
                this.yGridSeg = MemorySegment.ofArray(this.yGrid);
                this.fySeg = MemorySegment.ofArray(this.fy);
                this.sySeg = MemorySegment.ofArray(this.sy);
            }
            if (nz > this.zGrid.length) {
                this.zGrid = new int[nz];
                this.fz = new float[nz];
                this.sz = new float[nz];
                this.zGridSeg = MemorySegment.ofArray(this.zGrid);
                this.fzSeg = MemorySegment.ofArray(this.fz);
                this.szSeg = MemorySegment.ofArray(this.sz);
            }
        }
    }

    @Unique
    private static final ThreadLocal<VolumeScratch> CHUNKING$SCRATCH = ThreadLocal.withInitial(VolumeScratch::new);

    @Unique
    private MemorySegment chunking$permSeg;

    @Unique
    private volatile MemorySegment chunking$packed1;

    @Unique
    private volatile boolean chunking$pack1Attempted;

    @Override
    public int chunking$octaveCount() {
        return 1;
    }

    @Override
    public MemorySegment chunking$getPackedF32() {
        if ((Object) this instanceof SmearedPerlinNoise) {
            return null;
        }
        if (this.chunking$pack1Attempted) {
            return this.chunking$packed1;
        }
        if (!NativeAvx2.hasNoiseStackVolumeF32Kernel()) {
            this.chunking$pack1Attempted = true;
            return null;
        }
        synchronized (this) {
            if (this.chunking$pack1Attempted) {
                return this.chunking$packed1;
            }
            MemorySegment seg = NativeAvx2.packNoiseStackF32(
                    new double[]{1.0D},
                    new float[]{1.0F},
                    new double[]{this.offsetX},
                    new double[]{this.offsetY},
                    new double[]{this.offsetZ},
                    null,
                    new byte[][]{this.perms}
            );
            this.chunking$packed1 = seg;
            this.chunking$pack1Attempted = true;
            return seg;
        }
    }

    @Override
    public boolean chunking$writeToVolume(
            DensityBuffer buffer,
            DensityVolume volume,
            double xzScale,
            double yScale,
            float factor
    ) {
        int sizeX = volume.sizeX();
        int sizeY = volume.sizeY();
        int sizeZ = volume.sizeZ();
        if (!ModConfig.NATIVE_ACCELERATION || sizeX <= 0 || sizeY <= 0 || sizeZ <= 0
                || sizeX > 64 || sizeY > 512 || sizeZ > 64 || sizeX * sizeY * sizeZ < 16) {
            return false;
        }
        MemorySegment seg = this.chunking$getPackedF32();
        if (seg == null) {
            return false;
        }
        float[] out = ((DensityBufferAccessor) buffer).chunking$values();
        NativeAvx2.evalNoiseStackVolumeF32(
                seg, 1,
                volume.minBlockX(), volume.minBlockY(), volume.minBlockZ(),
                volume.stepBlockX(), volume.stepBlockY(), volume.stepBlockZ(),
                sizeX, sizeY, sizeZ,
                xzScale, yScale, factor, true, out
        );
        return true;
    }

    protected PerlinNoiseVolumeMixin() {
        super(null);
    }

    /**
     * @author Chunking
     * @reason Flat gradient LUTs avoid 2D SimplexNoise.GRADIENT indirection on every PerlinNoise.get() call.
     */
    @Overwrite
    protected float sampleAndLerp(int ix, int iy, int iz, float fx, float fy, float fz, float fadeY) {
        byte[] p = this.perms;
        int px0 = p[ix & 255] & 255;
        int px1 = p[(ix + 1) & 255] & 255;
        int py00 = p[(px0 + iy) & 255] & 255;
        int py01 = p[(px0 + iy + 1) & 255] & 255;
        int py10 = p[(px1 + iy) & 255] & 255;
        int py11 = p[(px1 + iy + 1) & 255] & 255;

        int g000 = p[(py00 + iz) & 255] & 15;
        int g100 = p[(py10 + iz) & 255] & 15;
        int g010 = p[(py01 + iz) & 255] & 15;
        int g110 = p[(py11 + iz) & 255] & 15;
        int g001 = p[(py00 + iz + 1) & 255] & 15;
        int g101 = p[(py10 + iz + 1) & 255] & 15;
        int g011 = p[(py01 + iz + 1) & 255] & 15;
        int g111 = p[(py11 + iz + 1) & 255] & 15;

        float fx1 = fx - 1.0F;
        float fy1 = fy - 1.0F;
        float fz1 = fz - 1.0F;

        float d000 = CHUNKING$GX[g000] * fx + CHUNKING$GY[g000] * fy + CHUNKING$GZ[g000] * fz;
        float d100 = CHUNKING$GX[g100] * fx1 + CHUNKING$GY[g100] * fy + CHUNKING$GZ[g100] * fz;
        float d010 = CHUNKING$GX[g010] * fx + CHUNKING$GY[g010] * fy1 + CHUNKING$GZ[g010] * fz;
        float d110 = CHUNKING$GX[g110] * fx1 + CHUNKING$GY[g110] * fy1 + CHUNKING$GZ[g110] * fz;
        float d001 = CHUNKING$GX[g001] * fx + CHUNKING$GY[g001] * fy + CHUNKING$GZ[g001] * fz1;
        float d101 = CHUNKING$GX[g101] * fx1 + CHUNKING$GY[g101] * fy + CHUNKING$GZ[g101] * fz1;
        float d011 = CHUNKING$GX[g011] * fx + CHUNKING$GY[g011] * fy1 + CHUNKING$GZ[g011] * fz1;
        float d111 = CHUNKING$GX[g111] * fx1 + CHUNKING$GY[g111] * fy1 + CHUNKING$GZ[g111] * fz1;

        float sx = fx * fx * fx * (fx * (fx * 6.0F - 15.0F) + 10.0F);
        float sy = fadeY * fadeY * fadeY * (fadeY * (fadeY * 6.0F - 15.0F) + 10.0F);
        float sz = fz * fz * fz * (fz * (fz * 6.0F - 15.0F) + 10.0F);

        float x00 = d000 + sx * (d100 - d000);
        float x10 = d010 + sx * (d110 - d010);
        float x01 = d001 + sx * (d101 - d001);
        float x11 = d011 + sx * (d111 - d011);
        float y0 = x00 + sy * (x10 - x00);
        float y1 = x01 + sy * (x11 - x01);
        return y0 + sz * (y1 - y0);
    }

    /**
     * @author Chunking
     * @reason Precomputed axis tables + native AVX2/NEON dispatch with zero CallbackInfo overhead.
     */
    @Overwrite
    public void addToVolume(
            DensityBuffer buffer,
            DensityVolume volume,
            double xzScale,
            double yScale,
            float factor
    ) {
        int sizeX = volume.sizeX();
        int sizeY = volume.sizeY();
        int sizeZ = volume.sizeZ();
        if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) {
            return;
        }

        byte[] p = this.perms;
        double ox = this.offsetX;
        double oy = this.offsetY;
        double oz = this.offsetZ;
        int minBX = volume.minBlockX();
        int minBY = volume.minBlockY();
        int minBZ = volume.minBlockZ();
        int stepX = volume.stepBlockX();
        int stepY = volume.stepBlockY();
        int stepZ = volume.stepBlockZ();
        float[] out = ((DensityBufferAccessor) buffer).chunking$values();

        VolumeScratch sc = CHUNKING$SCRATCH.get();
        sc.ensure(sizeX, sizeY, sizeZ);
        int[] xGrid = sc.xGrid;
        float[] fxArr = sc.fx;
        float[] sxArr = sc.sx;
        double dx = stepX * xzScale;
        double rawStartX = minBX * xzScale;
        double rawEndX = (minBX + (sizeX - 1L) * stepX) * xzScale;
        if (rawStartX >= -CHUNKING$WRAP_HALF && rawStartX < CHUNKING$WRAP_HALF
                && rawEndX >= -CHUNKING$WRAP_HALF && rawEndX < CHUNKING$WRAP_HALF) {
            double baseX = rawStartX + ox;
            for (int xi = 0; xi < sizeX; xi++) {
                double x = baseX + xi * dx;
                int ix = Mth.floor(x);
                float fx = (float) (x - ix);
                xGrid[xi] = ix;
                fxArr[xi] = fx;
                sxArr[xi] = fx * fx * fx * (fx * (fx * 6.0F - 15.0F) + 10.0F);
            }
        } else {
            for (int xi = 0; xi < sizeX; xi++) {
                double x = wrap((minBX + xi * stepX) * xzScale) + ox;
                int ix = Mth.floor(x);
                float fx = (float) (x - ix);
                xGrid[xi] = ix;
                fxArr[xi] = fx;
                sxArr[xi] = fx * fx * fx * (fx * (fx * 6.0F - 15.0F) + 10.0F);
            }
        }

        int[] yGrid = sc.yGrid;
        float[] fyArr = sc.fy;
        float[] syArr = sc.sy;
        double dy = stepY * yScale;
        double rawStartY = minBY * yScale;
        double rawEndY = (minBY + (sizeY - 1L) * stepY) * yScale;
        if (rawStartY >= -CHUNKING$WRAP_HALF && rawStartY < CHUNKING$WRAP_HALF
                && rawEndY >= -CHUNKING$WRAP_HALF && rawEndY < CHUNKING$WRAP_HALF) {
            double baseY = rawStartY + oy;
            for (int yi = 0; yi < sizeY; yi++) {
                double y = baseY + yi * dy;
                int iy = Mth.floor(y);
                float fy = (float) (y - iy);
                yGrid[yi] = iy;
                fyArr[yi] = fy;
                syArr[yi] = fy * fy * fy * (fy * (fy * 6.0F - 15.0F) + 10.0F);
            }
        } else {
            for (int yi = 0; yi < sizeY; yi++) {
                double y = wrap((minBY + yi * stepY) * yScale) + oy;
                int iy = Mth.floor(y);
                float fy = (float) (y - iy);
                yGrid[yi] = iy;
                fyArr[yi] = fy;
                syArr[yi] = fy * fy * fy * (fy * (fy * 6.0F - 15.0F) + 10.0F);
            }
        }

        int[] zGrid = sc.zGrid;
        float[] fzArr = sc.fz;
        float[] szArr = sc.sz;
        double dz = stepZ * xzScale;
        double rawStartZ = minBZ * xzScale;
        double rawEndZ = (minBZ + (sizeZ - 1L) * stepZ) * xzScale;
        if (rawStartZ >= -CHUNKING$WRAP_HALF && rawStartZ < CHUNKING$WRAP_HALF
                && rawEndZ >= -CHUNKING$WRAP_HALF && rawEndZ < CHUNKING$WRAP_HALF) {
            double baseZ = rawStartZ + oz;
            for (int zi = 0; zi < sizeZ; zi++) {
                double z = baseZ + zi * dz;
                int iz = Mth.floor(z);
                float fz = (float) (z - iz);
                zGrid[zi] = iz;
                fzArr[zi] = fz;
                szArr[zi] = fz * fz * fz * (fz * (fz * 6.0F - 15.0F) + 10.0F);
            }
        } else {
            for (int zi = 0; zi < sizeZ; zi++) {
                double z = wrap((minBZ + zi * stepZ) * xzScale) + oz;
                int iz = Mth.floor(z);
                float fz = (float) (z - iz);
                zGrid[zi] = iz;
                fzArr[zi] = fz;
                szArr[zi] = fz * fz * fz * (fz * (fz * 6.0F - 15.0F) + 10.0F);
            }
        }

        if (ModConfig.NATIVE_ACCELERATION && NativeAvx2.hasPerlinVolumeF32Kernel() && sizeY >= 8 && sizeX * sizeY * sizeZ >= 64) {
            MemorySegment permSeg = this.chunking$permSeg;
            if (permSeg == null) {
                permSeg = MemorySegment.ofArray(p);
                this.chunking$permSeg = permSeg;
            }
            NativeAvx2.addPerlinVolumeF32(
                    permSeg,
                    sc.xGridSeg, sc.fxSeg, sc.sxSeg,
                    sc.yGridSeg, sc.fySeg, sc.sySeg,
                    sc.zGridSeg, sc.fzSeg, sc.szSeg,
                    sizeX, sizeY, sizeZ, factor, out
            );
            return;
        }

        // 2D fast path (sizeY==1): hoist iy/fy/sy
        if (sizeY == 1) {
            int iy = yGrid[0];
            float fy = fyArr[0];
            float fy1 = fy - 1.0F;
            float sy = syArr[0];
            int idx = 0;
            for (int zi = 0; zi < sizeZ; zi++) {
                int iz = zGrid[zi];
                float fz = fzArr[zi];
                float fz1 = fz - 1.0F;
                float sz = szArr[zi];
                for (int xi = 0; xi < sizeX; xi++) {
                    int ix = xGrid[xi];
                    float fx = fxArr[xi];
                    float fx1 = fx - 1.0F;
                    float sx = sxArr[xi];
                    int px0 = p[ix & 255] & 255;
                    int px1 = p[(ix + 1) & 255] & 255;
                    int py00 = p[(px0 + iy) & 255] & 255;
                    int py01 = p[(px0 + iy + 1) & 255] & 255;
                    int py10 = p[(px1 + iy) & 255] & 255;
                    int py11 = p[(px1 + iy + 1) & 255] & 255;

                    int g000 = p[(py00 + iz) & 255] & 15;
                    int g100 = p[(py10 + iz) & 255] & 15;
                    int g010 = p[(py01 + iz) & 255] & 15;
                    int g110 = p[(py11 + iz) & 255] & 15;
                    int g001 = p[(py00 + iz + 1) & 255] & 15;
                    int g101 = p[(py10 + iz + 1) & 255] & 15;
                    int g011 = p[(py01 + iz + 1) & 255] & 15;
                    int g111 = p[(py11 + iz + 1) & 255] & 15;

                    float n000 = CHUNKING$GX[g000] * fx + CHUNKING$GY[g000] * fy + CHUNKING$GZ[g000] * fz;
                    float n100 = CHUNKING$GX[g100] * fx1 + CHUNKING$GY[g100] * fy + CHUNKING$GZ[g100] * fz;
                    float n010 = CHUNKING$GX[g010] * fx + CHUNKING$GY[g010] * fy1 + CHUNKING$GZ[g010] * fz;
                    float n110 = CHUNKING$GX[g110] * fx1 + CHUNKING$GY[g110] * fy1 + CHUNKING$GZ[g110] * fz;
                    float n001 = CHUNKING$GX[g001] * fx + CHUNKING$GY[g001] * fy + CHUNKING$GZ[g001] * fz1;
                    float n101 = CHUNKING$GX[g101] * fx1 + CHUNKING$GY[g101] * fy + CHUNKING$GZ[g101] * fz1;
                    float n011 = CHUNKING$GX[g011] * fx + CHUNKING$GY[g011] * fy1 + CHUNKING$GZ[g011] * fz1;
                    float n111 = CHUNKING$GX[g111] * fx1 + CHUNKING$GY[g111] * fy1 + CHUNKING$GZ[g111] * fz1;

                    float x00 = n000 + sx * (n100 - n000);
                    float x10 = n010 + sx * (n110 - n010);
                    float x01 = n001 + sx * (n101 - n001);
                    float x11 = n011 + sx * (n111 - n011);
                    float y0 = x00 + sy * (x10 - x00);
                    float y1 = x01 + sy * (x11 - x01);
                    out[idx++] += (y0 + sz * (y1 - y0)) * factor;
                }
            }
            return;
        }

        int idx = 0;
        for (int zi = 0; zi < sizeZ; zi++) {
            int iz = zGrid[zi];
            float fz = fzArr[zi];
            float fz1 = fz - 1.0F;
            float sz = szArr[zi];

            for (int xi = 0; xi < sizeX; xi++) {
                int ix = xGrid[xi];
                float fx = fxArr[xi];
                float fx1 = fx - 1.0F;
                float sx = sxArr[xi];
                int px0 = p[ix & 255] & 255;
                int px1 = p[(ix + 1) & 255] & 255;

                int lastY = Integer.MIN_VALUE;
                float d000 = 0, d100 = 0, d010 = 0, d110 = 0, d001 = 0, d101 = 0, d011 = 0, d111 = 0;
                float gy000 = 0, gy100 = 0, gy010 = 0, gy110 = 0, gy001 = 0, gy101 = 0, gy011 = 0, gy111 = 0;

                for (int yi = 0; yi < sizeY; yi++) {
                    int iy = yGrid[yi];
                    float fy = fyArr[yi];
                    float sy = syArr[yi];
                    if (iy != lastY) {
                        lastY = iy;
                        int py00 = p[(px0 + iy) & 255] & 255;
                        int py01 = p[(px0 + iy + 1) & 255] & 255;
                        int py10 = p[(px1 + iy) & 255] & 255;
                        int py11 = p[(px1 + iy + 1) & 255] & 255;

                        int g000 = p[(py00 + iz) & 255] & 15;
                        int g100 = p[(py10 + iz) & 255] & 15;
                        int g010 = p[(py01 + iz) & 255] & 15;
                        int g110 = p[(py11 + iz) & 255] & 15;
                        int g001 = p[(py00 + iz + 1) & 255] & 15;
                        int g101 = p[(py10 + iz + 1) & 255] & 15;
                        int g011 = p[(py01 + iz + 1) & 255] & 15;
                        int g111 = p[(py11 + iz + 1) & 255] & 15;

                        d000 = CHUNKING$GX[g000] * fx + CHUNKING$GZ[g000] * fz;
                        gy000 = CHUNKING$GY[g000];
                        d100 = CHUNKING$GX[g100] * fx1 + CHUNKING$GZ[g100] * fz;
                        gy100 = CHUNKING$GY[g100];
                        d010 = CHUNKING$GX[g010] * fx + CHUNKING$GZ[g010] * fz;
                        gy010 = CHUNKING$GY[g010];
                        d110 = CHUNKING$GX[g110] * fx1 + CHUNKING$GZ[g110] * fz;
                        gy110 = CHUNKING$GY[g110];
                        d001 = CHUNKING$GX[g001] * fx + CHUNKING$GZ[g001] * fz1;
                        gy001 = CHUNKING$GY[g001];
                        d101 = CHUNKING$GX[g101] * fx1 + CHUNKING$GZ[g101] * fz1;
                        gy101 = CHUNKING$GY[g101];
                        d011 = CHUNKING$GX[g011] * fx + CHUNKING$GZ[g011] * fz1;
                        gy011 = CHUNKING$GY[g011];
                        d111 = CHUNKING$GX[g111] * fx1 + CHUNKING$GZ[g111] * fz1;
                        gy111 = CHUNKING$GY[g111];
                    }
                    float fy1 = fy - 1.0F;
                    float v000 = d000 + gy000 * fy;
                    float v100 = d100 + gy100 * fy;
                    float v010 = d010 + gy010 * fy1;
                    float v110 = d110 + gy110 * fy1;
                    float v001 = d001 + gy001 * fy;
                    float v101 = d101 + gy101 * fy;
                    float v011 = d011 + gy011 * fy1;
                    float v111 = d111 + gy111 * fy1;

                    float x00 = v000 + sx * (v100 - v000);
                    float x10 = v010 + sx * (v110 - v010);
                    float x01 = v001 + sx * (v101 - v001);
                    float x11 = v011 + sx * (v111 - v011);
                    float y0 = x00 + sy * (x10 - x00);
                    float y1 = x01 + sy * (x11 - x01);
                    out[idx++] += factor * (y0 + sz * (y1 - y0));
                }
            }
        }
    }
}
