package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.noise.NativeAvx2;
import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import com.chunking.engine.worldgen.mixin.accessor.noise.GradientNoiseAccessor;
import com.chunking.engine.worldgen.mixin.accessor.noise.NoiseStackAccessor;
import com.chunking.engine.worldgen.noise.NoiseStackAccess;
import com.chunking.engine.worldgen.mixin.accessor.noise.SmearedPerlinNoiseAccessor;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NoiseStack;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;

import java.lang.foreign.MemorySegment;

// pack all NoiseStack$SmearedPerlin octaves into one native AVX2 downcall
@Mixin(targets = "net.minecraft.world.level.levelgen.synth.NoiseStack$SmearedPerlin")
public abstract class NoiseStackSmearedMixin implements NoiseStackAccess {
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
    private volatile MemorySegment chunking$packed;
    @Unique
    private volatile boolean chunking$packAttempted;

    @Unique
    private MemorySegment chunking$getPacked(NoiseStack.Layer[] ls) {
        if (this.chunking$packAttempted) {
            return this.chunking$packed;
        }
        synchronized (this) {
            if (this.chunking$packAttempted) {
                return this.chunking$packed;
            }
            if (!NativeAvx2.hasNoiseStackVolumeF32Kernel()) {
                this.chunking$packAttempted = true;
                return null;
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
            double[] fys = new double[n];
            byte[][] perms = new byte[n][];
            for (int i = 0; i < n; i++) {
                NoiseStack.Layer l = ls[i];
                Noise noise = l.noise();
                if (!((Object) noise instanceof GradientNoiseAccessor gna)) {
                    this.chunking$packAttempted = true;
                    return null;
                }
                if (noise instanceof SmearedPerlinNoise && (Object) noise instanceof SmearedPerlinNoiseAccessor sna) {
                    fys[i] = sna.chunking$fudgeYScale();
                } else if (noise instanceof net.minecraft.world.level.levelgen.synth.PerlinNoise) {
                    fys[i] = 0.0D;
                } else {
                    this.chunking$packAttempted = true;
                    return null;
                }
                freqs[i] = l.frequency();
                amps[i] = l.amplitude();
                ox[i] = gna.chunking$offsetX();
                oy[i] = gna.chunking$offsetY();
                oz[i] = gna.chunking$offsetZ();
                perms[i] = gna.chunking$perms();
            }
            MemorySegment seg = NativeAvx2.packNoiseStackF32(freqs, amps, ox, oy, oz, fys, perms);
            this.chunking$packed = seg;
            this.chunking$packAttempted = true;
            return seg;
        }
    }

    /**
     * @author Chunking
     * @reason Run all SmearedPerlin octaves in a single native AVX2 downcall.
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
