package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.noise.NativeAvx2;
import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import com.chunking.engine.worldgen.mixin.accessor.noise.GradientNoiseAccessor;
import com.chunking.engine.worldgen.mixin.accessor.noise.NoiseStackAccessor;
import com.chunking.engine.worldgen.noise.NoiseStackAccess;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NoiseStack;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;

import java.lang.foreign.MemorySegment;

// pack all NoiseStack$Perlin octaves into one native AVX2 downcall
@Mixin(targets = "net.minecraft.world.level.levelgen.synth.NoiseStack$Perlin")
public abstract class NoiseStackPerlinMixin implements NoiseStackAccess {
    @Override
    public MemorySegment chunking$getPackedF32() {
        return this.chunking$getPacked(((NoiseStackAccessor) this).chunking$layers());
    }

    @Override
    public int chunking$octaveCount() {
        return ((NoiseStackAccessor) this).chunking$layers().length;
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
        NoiseStack.Layer[] ls = ((NoiseStackAccessor) this).chunking$layers();
        MemorySegment seg = this.chunking$getPacked(ls);
        if (seg == null) {
            return false;
        }
        float[] out = ((DensityBufferAccessor) buffer).chunking$values();
        NativeAvx2.evalNoiseStackVolumeF32(
                seg, ls.length,
                volume.minBlockX(), volume.minBlockY(), volume.minBlockZ(),
                volume.stepBlockX(), volume.stepBlockY(), volume.stepBlockZ(),
                sizeX, sizeY, sizeZ,
                xzScale, yScale, factor, true, out
        );
        return true;
    }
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
    private volatile MemorySegment chunking$packed;
    @Unique
    private volatile boolean chunking$packAttempted;
    @Unique
    private volatile boolean chunking$flatInit;
    @Unique
    private double[] chunking$freqs;
    @Unique
    private float[] chunking$amps;
    @Unique
    private double[] chunking$ox;
    @Unique
    private double[] chunking$oy;
    @Unique
    private double[] chunking$oz;
    @Unique
    private byte[][] chunking$perms;

    @Unique
    private boolean chunking$ensureFlat() {
        if (this.chunking$flatInit) {
            return this.chunking$perms != null;
        }
        NoiseStack.Layer[] ls = ((NoiseStackAccessor) this).chunking$layers();
        int n = ls.length;
        double[] freqs = new double[n];
        float[] amps = new float[n];
        double[] ox = new double[n];
        double[] oy = new double[n];
        double[] oz = new double[n];
        byte[][] perms = new byte[n][];
        for (int i = 0; i < n; i++) {
            NoiseStack.Layer l = ls[i];
            Noise noise = l.noise();
            if (!(noise instanceof PerlinNoise) || noise instanceof SmearedPerlinNoise
                    || !((Object) noise instanceof GradientNoiseAccessor gna)) {
                this.chunking$flatInit = true;
                return false;
            }
            freqs[i] = l.frequency();
            amps[i] = l.amplitude();
            ox[i] = gna.chunking$offsetX();
            oy[i] = gna.chunking$offsetY();
            oz[i] = gna.chunking$offsetZ();
            byte[] rawPerm = gna.chunking$perms();
            byte[] doubled = new byte[512];
            System.arraycopy(rawPerm, 0, doubled, 0, 256);
            System.arraycopy(rawPerm, 0, doubled, 256, 256);
            perms[i] = doubled;
        }
        this.chunking$freqs = freqs;
        this.chunking$amps = amps;
        this.chunking$ox = ox;
        this.chunking$oy = oy;
        this.chunking$oz = oz;
        this.chunking$perms = perms;
        this.chunking$flatInit = true;
        return true;
    }

    @Unique
    private static float chunking$gradDot(int h, float x, float y, float z) {
        return CHUNKING$GX[h] * x + CHUNKING$GY[h] * y + CHUNKING$GZ[h] * z;
    }

    /**
     * @author Chunking
     * @reason Flat octave arrays with doubled perm[512] and zero-multiply gradDot avoid per-sample overhead.
     */
    @Overwrite
    public float get(double x, double y, double z) {
        if (!chunking$ensureFlat()) {
            NoiseStack.Layer[] ls = ((NoiseStackAccessor) this).chunking$layers();
            float acc = 0.0F;
            for (int i = 0, n = ls.length; i < n; i++) {
                NoiseStack.Layer l = ls[i];
                double f = l.frequency();
                acc += l.amplitude() * l.noise().get(x * f, y * f, z * f);
            }
            return acc;
        }
        double[] freqs = this.chunking$freqs;
        float[] amps = this.chunking$amps;
        double[] ox = this.chunking$ox;
        double[] oy = this.chunking$oy;
        double[] oz = this.chunking$oz;
        byte[][] perms = this.chunking$perms;
        boolean zeroY = (y == 0.0D);
        float acc = 0.0F;
        for (int i = 0, n = freqs.length; i < n; i++) {
            double f = freqs[i];
            double sx = x * f;
            double sy = zeroY ? 0.0D : y * f;
            double sz = z * f;
            if (sx < -CHUNKING$WRAP_HALF || sx >= CHUNKING$WRAP_HALF) {
                sx -= Mth.floor(sx / 3.3554432E7D + 0.5D) * 3.3554432E7D;
            }
            if (!zeroY && (sy < -CHUNKING$WRAP_HALF || sy >= CHUNKING$WRAP_HALF)) {
                sy -= Mth.floor(sy / 3.3554432E7D + 0.5D) * 3.3554432E7D;
            }
            if (sz < -CHUNKING$WRAP_HALF || sz >= CHUNKING$WRAP_HALF) {
                sz -= Mth.floor(sz / 3.3554432E7D + 0.5D) * 3.3554432E7D;
            }
            double wx = sx + ox[i];
            double wy = sy + oy[i];
            double wz = sz + oz[i];
            int ix = Mth.floor(wx);
            int iy = Mth.floor(wy);
            int iz = Mth.floor(wz);
            float fx = (float) (wx - ix);
            float fy = (float) (wy - iy);
            float fz = (float) (wz - iz);
            byte[] p = perms[i];
            int ix0 = ix & 255;
            int iy0 = iy & 255;
            int iz0 = iz & 255;
            int px0 = p[ix0] & 255;
            int px1 = p[ix0 + 1] & 255;
            int py00 = p[px0 + iy0] & 255;
            int py01 = p[px0 + iy0 + 1] & 255;
            int py10 = p[px1 + iy0] & 255;
            int py11 = p[px1 + iy0 + 1] & 255;
            int g000 = p[py00 + iz0] & 15;
            int g100 = p[py10 + iz0] & 15;
            int g010 = p[py01 + iz0] & 15;
            int g110 = p[py11 + iz0] & 15;
            int g001 = p[py00 + iz0 + 1] & 15;
            int g101 = p[py10 + iz0 + 1] & 15;
            int g011 = p[py01 + iz0 + 1] & 15;
            int g111 = p[py11 + iz0 + 1] & 15;
            float fx1 = fx - 1.0F;
            float fy1 = fy - 1.0F;
            float fz1 = fz - 1.0F;
            float d000 = CHUNKING$GX[g000] * fx  + CHUNKING$GY[g000] * fy  + CHUNKING$GZ[g000] * fz;
            float d100 = CHUNKING$GX[g100] * fx1 + CHUNKING$GY[g100] * fy  + CHUNKING$GZ[g100] * fz;
            float d010 = CHUNKING$GX[g010] * fx  + CHUNKING$GY[g010] * fy1 + CHUNKING$GZ[g010] * fz;
            float d110 = CHUNKING$GX[g110] * fx1 + CHUNKING$GY[g110] * fy1 + CHUNKING$GZ[g110] * fz;
            float d001 = CHUNKING$GX[g001] * fx  + CHUNKING$GY[g001] * fy  + CHUNKING$GZ[g001] * fz1;
            float d101 = CHUNKING$GX[g101] * fx1 + CHUNKING$GY[g101] * fy  + CHUNKING$GZ[g101] * fz1;
            float d011 = CHUNKING$GX[g011] * fx  + CHUNKING$GY[g011] * fy1 + CHUNKING$GZ[g011] * fz1;
            float d111 = CHUNKING$GX[g111] * fx1 + CHUNKING$GY[g111] * fy1 + CHUNKING$GZ[g111] * fz1;
            float ux = fx * fx * fx * (fx * (fx * 6.0F - 15.0F) + 10.0F);
            float uy = fy * fy * fy * (fy * (fy * 6.0F - 15.0F) + 10.0F);
            float uz = fz * fz * fz * (fz * (fz * 6.0F - 15.0F) + 10.0F);
            float x00 = d000 + ux * (d100 - d000);
            float x10 = d010 + ux * (d110 - d010);
            float x01 = d001 + ux * (d101 - d001);
            float x11 = d011 + ux * (d111 - d011);
            float y0 = x00 + uy * (x10 - x00);
            float y1 = x01 + uy * (x11 - x01);
            acc += amps[i] * (y0 + uz * (y1 - y0));
        }
        return acc;
    }

    @Unique
    private MemorySegment chunking$getPacked(NoiseStack.Layer[] ls) {
        if (this.chunking$packAttempted) {
            return this.chunking$packed;
        }
        if (!NativeAvx2.hasNoiseStackVolumeF32Kernel()) {
            this.chunking$packAttempted = true;
            return null;
        }
        synchronized (this) {
            if (this.chunking$packAttempted) {
                return this.chunking$packed;
            }
            int n = ls.length;
            if (n <= 0) {
                this.chunking$packAttempted = true;
                return null;
            }
            double[] freqs = new double[n];
            float[] amps = new float[n];
            double[] ox = new double[n];
            double[] oy = new double[n];
            double[] oz = new double[n];
            byte[][] perms = new byte[n][];
            for (int i = 0; i < n; i++) {
                NoiseStack.Layer l = ls[i];
                Noise noise = l.noise();
                if (!(noise instanceof PerlinNoise) || noise instanceof SmearedPerlinNoise
                        || !((Object) noise instanceof GradientNoiseAccessor gna)) {
                    this.chunking$packAttempted = true;
                    return null;
                }
                freqs[i] = l.frequency();
                amps[i] = l.amplitude();
                ox[i] = gna.chunking$offsetX();
                oy[i] = gna.chunking$offsetY();
                oz[i] = gna.chunking$offsetZ();
                byte[] rawPerm = gna.chunking$perms();
                byte[] doubled = new byte[512];
                System.arraycopy(rawPerm, 0, doubled, 0, 256);
                System.arraycopy(rawPerm, 0, doubled, 256, 256);
                perms[i] = doubled;
            }
            MemorySegment seg = NativeAvx2.packNoiseStackF32(freqs, amps, ox, oy, oz, null, perms);
            this.chunking$packed = seg;
            this.chunking$packAttempted = true;
            return seg;
        }
    }

    /**
     * @author Chunking
     * @reason Run all Perlin octaves in a single native AVX2 downcall.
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
        NoiseStack.Layer[] ls = ((NoiseStackAccessor) this).chunking$layers();
        if (ModConfig.NATIVE_ACCELERATION && sizeX <= 64 && sizeY <= 512 && sizeZ <= 64
                && sizeX * sizeY * sizeZ >= 16) {
            MemorySegment seg = this.chunking$getPacked(ls);
            if (seg != null) {
                float[] out = ((DensityBufferAccessor) buffer).chunking$values();
                NativeAvx2.addNoiseStackVolumeF32(
                        seg, ls.length,
                        volume.minBlockX(), volume.minBlockY(), volume.minBlockZ(),
                        volume.stepBlockX(), volume.stepBlockY(), volume.stepBlockZ(),
                        sizeX, sizeY, sizeZ,
                        xzScale, yScale, factor, out
                );
                return;
            }
        }
        for (int i = 0; i < ls.length; i++) {
            NoiseStack.Layer l = ls[i];
            double f = l.frequency();
            l.noise().addToVolume(buffer, volume, xzScale * f, yScale * f, factor * l.amplitude());
        }
    }
}
