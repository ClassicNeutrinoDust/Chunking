package com.chunking.engine.noise.mixin;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.noise.JitSupport;
import com.chunking.engine.noise.access.NoiseInterpolatorAccess;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

// tag ore interpolators; skip above y=64
@Mixin(NoiseChunk.class)
public abstract class NoiseChunkOreInitMixin {
    @Shadow
    @Final
    private List<NoiseChunk.NoiseInterpolator> interpolators;

    @Shadow
    @Final
    private Aquifer aquifer;

    @Shadow
    @Final
    private DensityFunction preliminarySurfaceLevel;

    @Shadow
    @Final
    private DensityFunction fullNoiseDensity;

    @Shadow
    private int cellStartBlockX;

    @Shadow
    private int cellStartBlockY;

    @Shadow
    private int cellStartBlockZ;

    @Shadow
    private int inCellX;

    @Shadow
    private int inCellY;

    @Shadow
    private int inCellZ;

    @Shadow
    private long interpolationCounter;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void chunking$markOreVeinInterpolators(
            int cellCountXZ,
            RandomState randomState,
            int firstBlockX,
            int firstBlockZ,
            NoiseSettings noiseSettings,
            DensityFunctions.BeardifierOrMarker beardifier,
            NoiseGeneratorSettings settings,
            Aquifer.FluidPicker fluidPicker,
            Blender blender,
            CallbackInfo ci
    ) {
        if (ModConfig.SIMD_NOISE) {
            JitSupport.classifyAndMarkOreInterpolators(
                    randomState,
                    this.interpolators,
                    this.aquifer,
                    this.preliminarySurfaceLevel,
                    this.fullNoiseDensity
            );
        }
    }

    /**
     * @author Chunking
     * @reason Indexed loop, no Iterator alloc.
     */
    @Overwrite
    public void updateForY(int by, double ty) {
        this.inCellY = by - this.cellStartBlockY;
        if (ModConfig.SIMD_NOISE) {
            return;
        }
        for (int i = 0, n = this.interpolators.size(); i < n; i++) {
            ((NoiseInterpolatorAccess) this.interpolators.get(i)).chunking$updateForY(ty);
        }
    }

    /**
     * @author Chunking
     * @reason Indexed loop, no Iterator alloc.
     */
    @Overwrite
    public void updateForX(int bx, double tx) {
        this.inCellX = bx - this.cellStartBlockX;
        if (ModConfig.SIMD_NOISE) {
            return;
        }
        for (int i = 0, n = this.interpolators.size(); i < n; i++) {
            ((NoiseInterpolatorAccess) this.interpolators.get(i)).chunking$updateForX(tx);
        }
    }

    /**
     * @author Chunking
     * @reason Indexed loop, no Iterator alloc.
     */
    @Overwrite
    public void updateForZ(int bz, double tz) {
        this.inCellZ = bz - this.cellStartBlockZ;
        this.interpolationCounter++;
        if (ModConfig.SIMD_NOISE) {
            return;
        }
        for (int i = 0, n = this.interpolators.size(); i < n; i++) {
            ((NoiseInterpolatorAccess) this.interpolators.get(i)).chunking$updateForZ(tz);
        }
    }
}
