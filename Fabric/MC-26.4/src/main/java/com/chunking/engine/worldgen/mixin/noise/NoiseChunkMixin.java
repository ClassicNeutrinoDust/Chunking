package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.HotPathAudit;
import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import com.chunking.engine.worldgen.mixin.accessor.noise.NoiseColumnAccessor;
import com.chunking.engine.worldgen.noise.Aquifer263Access;
import com.chunking.engine.worldgen.noise.DoFillHints;
import com.chunking.engine.worldgen.noise.NoiseChunkFastAccess;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseColumn;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;
import java.util.BitSet;

// Fast findColumnMaxY / prepareColumn: chunk-level uniform section fluid cache + aquifer skip
@Mixin(NoiseChunk.class)
public abstract class NoiseChunkMixin implements NoiseChunkFastAccess {
    @Shadow
    @Final
    private DensityVolume volume;

    @Shadow
    @Final
    private Aquifer aquifer;

    @Shadow
    @Final
    private ScopedDensityBuffer densityBuffer;

    @Shadow
    @Final
    private NoiseColumn mutableColumn;

    @Shadow
    private int getColumnMaxY(int x, int z) {
        throw new AssertionError();
    }

    @Unique
    private int chunking$prevTopIndexY;

    @Unique
    private float[] chunking$densityValues;

    @Unique
    private Aquifer263Access chunking$aquiferFast;

    @Unique
    private BlockState[] chunking$secUniformFluid;

    @Unique
    private int[] chunking$secMaxFluidY;

    @Unique
    private int chunking$secMinY;

    @Unique
    private boolean chunking$secUniformInit;

    @Unique
    private boolean[] chunking$skipFullSec;

    @Unique
    private boolean[] chunking$skipPrepareSec;

    @Override
    public BlockState[] chunking$secUniformFluid() {
        return this.chunking$secUniformFluid;
    }

    @Override
    public int chunking$secMinY() {
        return this.chunking$secMinY;
    }

    @Override
    public void chunking$ensureSecUniformFluidPublic() {
        chunking$ensureSecUniformFluid(this.volume, this.aquifer);
    }

    @Override
    public void chunking$setBulkSectionHints(boolean[] skipFullSec, boolean[] skipPrepareSec) {
        this.chunking$skipFullSec = skipFullSec;
        this.chunking$skipPrepareSec = skipPrepareSec;
        this.chunking$prevTopIndexY = Integer.MAX_VALUE;
    }

    @WrapOperation(
            method = "<init>",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/densityfunction/DensitySampler$Bound;sampleVolume(Lnet/minecraft/world/level/levelgen/densityfunction/DensityVolume;)Lnet/minecraft/world/level/levelgen/densityfunction/ScopedDensityBuffer;"
            )
    )
    private ScopedDensityBuffer chunking$sampleFinalDensityWithSignHint(
            DensitySampler.Bound bound,
            DensityVolume vol,
            Operation<ScopedDensityBuffer> original
    ) {
        if (ModConfig.SIMD_NOISE
                && this.aquifer instanceof Aquifer.NoiseBasedAquifer
                && this.aquifer instanceof Aquifer263Access acc) {
            if (HotPathAudit.ENABLED) {
                HotPathAudit.DO_FILL_SIGN_HINT_HITS.increment();
            }
            DoFillHints.setSignOnlyAboveY(acc.chunking$skipSamplingAboveY());
            try {
                return original.call(bound, vol);
            } finally {
                DoFillHints.clear();
            }
        }
        return original.call(bound, vol);
    }

    @Unique
    private void chunking$ensureSecUniformFluid(DensityVolume vol, Aquifer aq) {
        if (this.chunking$secUniformInit) {
            return;
        }
        this.chunking$secUniformInit = true;
        if (!(aq instanceof Aquifer263Access acc)
                || vol == null
                || vol.sizeX() != 16 || vol.sizeZ() != 16
                || vol.stepBlockY() != 1) {
            return;
        }
        int minY = vol.minBlockY();
        int maxY = minY + vol.sizeY() - 1;
        int minSec = minY >> 4;
        int maxSec = maxY >> 4;
        int count = maxSec - minSec + 1;
        if (count <= 0) {
            return;
        }
        BlockState[] arr = new BlockState[count];
        int[] maxFluid = new int[count];
        int bx0 = vol.minBlockX();
        int bz0 = vol.minBlockZ();
        for (int s = 0; s < count; s++) {
            int sy = (minSec + s) << 4;
            BlockState uf = acc.chunking$getUniformBoxFluid(bx0, sy, bz0, 16, 16);
            if (uf != null) {
                arr[s] = uf.isAir() ? NoiseColumn.AIR : uf;
                maxFluid[s] = uf.isAir() ? Integer.MIN_VALUE : Integer.MAX_VALUE;
            } else {
                maxFluid[s] = acc.chunking$getSectionMaxFluidY(bx0, sy, bz0, 16, 16);
            }
        }
        this.chunking$secMinY = minSec;
        this.chunking$secUniformFluid = arr;
        this.chunking$secMaxFluidY = maxFluid;
    }

    @WrapOperation(
            method = "<init>",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/NoiseChunk;findColumnMaxY(Lnet/minecraft/world/level/levelgen/densityfunction/DensityVolume;IILnet/minecraft/world/level/levelgen/densityfunction/ScopedDensityBuffer;Lnet/minecraft/world/level/levelgen/Aquifer;)I"
            )
    )
    private int chunking$findColumnMaxYCached(
            DensityVolume vol,
            int ix,
            int iz,
            ScopedDensityBuffer db,
            Aquifer aq,
            Operation<Integer> original
    ) {
        chunking$ensureSecUniformFluid(vol, aq);
        BlockState[] secUni = this.chunking$secUniformFluid;
        if (secUni == null || !(aq instanceof Aquifer263Access acc)) {
            return original.call(vol, ix, iz, db, aq);
        }
        float[] vals = ((DensityBufferAccessor) (Object) db).chunking$values();
        int sizeY = vol.sizeY();
        int minY = vol.minBlockY();
        int bx = vol.blockX(ix);
        int bz = vol.blockZ(iz);
        int idx = vol.indexUnchecked(ix, sizeY - 1, iz);
        int skipAboveY = acc.chunking$skipSamplingAboveY();
        int topBy = minY + sizeY - 1;
        boolean airAboveSkip = (skipAboveY < topBy)
                && acc.chunking$isGlobalFluidAirRange(bx, skipAboveY + 1, topBy, bz);
        int secMin = this.chunking$secMinY;
        int secLen = secUni.length;
        int[] secMaxFluid = this.chunking$secMaxFluidY;
        for (int iy = sizeY - 1; iy >= 0; iy--) {
            float d = vals[idx--];
            if (d > 0.0F) {
                return iy;
            }
            int by = minY + iy;
            if (airAboveSkip && by > skipAboveY) {
                continue;
            }
            int sIdx = (by >> 4) - secMin;
            if (sIdx >= 0 && sIdx < secLen) {
                BlockState uf = secUni[sIdx];
                if (uf != null) {
                    if (uf != NoiseColumn.AIR) {
                        return iy;
                    }
                    continue;
                }
                if (secMaxFluid != null && by >= secMaxFluid[sIdx]) {
                    continue;
                }
            }
            if (acc.chunking$computeSubstanceFast(bx, by, bz, d) != NoiseColumn.AIR) {
                return iy;
            }
        }
        return -1;
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void chunking$initFastRefs(CallbackInfo ci) {
        this.chunking$prevTopIndexY = Integer.MAX_VALUE;
        if (this.densityBuffer != null) {
            this.chunking$densityValues = ((DensityBufferAccessor) (Object) this.densityBuffer).chunking$values();
        }
        if (this.aquifer instanceof Aquifer263Access acc) {
            this.chunking$aquiferFast = acc;
        }
    }

    /**
     * @author Chunking
     * @reason Direct density array reads + skip aquifer for solid (d > 0) and sky air above skipSamplingAboveY.
     */
    @Overwrite
    private static int findColumnMaxY(
            DensityVolume volume,
            int ix,
            int iz,
            ScopedDensityBuffer densityBuffer,
            Aquifer aquifer
    ) {
        float[] vals = ((DensityBufferAccessor) (Object) densityBuffer).chunking$values();
        int sizeY = volume.sizeY();
        int minY = volume.minBlockY();
        int stepY = volume.stepBlockY();
        int bx = volume.blockX(ix);
        int bz = volume.blockZ(iz);
        int idx = volume.indexUnchecked(ix, sizeY - 1, iz);
        if (aquifer instanceof Aquifer263Access acc) {
            int skipAboveY = acc.chunking$skipSamplingAboveY();
            int topBy = minY + (sizeY - 1) * stepY;
            boolean airAboveSkip = (skipAboveY < topBy)
                    && acc.chunking$isGlobalFluidAirRange(bx, skipAboveY + 1, topBy, bz);
            for (int iy = sizeY - 1; iy >= 0; iy--) {
                float d = vals[idx--];
                if (d > 0.0F) {
                    return iy;
                }
                int by = minY + iy * stepY;
                if (airAboveSkip && by > skipAboveY) {
                    continue;
                }
                if (acc.chunking$computeSubstanceFast(bx, by, bz, d) != NoiseColumn.AIR) {
                    return iy;
                }
            }
            return -1;
        }
        for (int iy = sizeY - 1; iy >= 0; iy--) {
            float d = vals[idx--];
            int by = minY + iy * stepY;
            if (aquifer.computeSubstance(bx, by, bz, d) != NoiseColumn.AIR) {
                return iy;
            }
        }
        return -1;
    }

    /**
     * @author Chunking
     * @reason Partial Arrays.fill clear, direct density float[] reads, and uniform-section Aquifer bypass.
     */
    @Overwrite
    public NoiseColumn prepareColumn(int ix, int iz) {
        int topIdx = this.getColumnMaxY(ix, iz);
        NoiseColumn col = this.mutableColumn;
        NoiseColumnAccessor colAcc = (NoiseColumnAccessor) (Object) col;
        BlockState[] blocks = colAcc.chunking$blocks();
        int prevTop = this.chunking$prevTopIndexY;
        if (prevTop == Integer.MAX_VALUE) {
            Arrays.fill(blocks, NoiseColumn.AIR);
        } else if (prevTop > topIdx) {
            int from = Math.max(0, topIdx + 1);
            int to = Math.min(blocks.length, prevTop + 1);
            if (from < to) {
                Arrays.fill(blocks, from, to, NoiseColumn.AIR);
            }
        }
        this.chunking$prevTopIndexY = topIdx;
        BitSet fluidUpdates = colAcc.chunking$fluidUpdates();
        if (!fluidUpdates.isEmpty()) {
            fluidUpdates.clear();
        }
        colAcc.chunking$setTopIndexY(topIdx);
        DensityVolume vol = this.volume;
        int maxX = vol.sizeX() - 1;
        int maxZ = vol.sizeZ() - 1;
        colAcc.chunking$setSurfaceGradientX(
                this.getColumnMaxY(Math.min(ix + 1, maxX), iz) - this.getColumnMaxY(Math.max(ix - 1, 0), iz));
        colAcc.chunking$setSurfaceGradientZ(
                this.getColumnMaxY(ix, Math.min(iz + 1, maxZ)) - this.getColumnMaxY(ix, Math.max(iz - 1, 0)));
        if (topIdx < 0) {
            return col;
        }
        float[] vals = this.chunking$densityValues;
        if (vals == null) {
            vals = ((DensityBufferAccessor) (Object) this.densityBuffer).chunking$values();
            this.chunking$densityValues = vals;
        }
        int bx = vol.blockX(ix);
        int bz = vol.blockZ(iz);
        int minY = vol.minBlockY();
        int stepY = vol.stepBlockY();
        int idx = vol.indexUnchecked(ix, 0, iz);
        Aquifer263Access fastAq = this.chunking$aquiferFast;
        BlockState[] secUni = this.chunking$secUniformFluid;
        int[] secMaxFluid = this.chunking$secMaxFluidY;
        int secMin = this.chunking$secMinY;
        int secLen = secUni != null ? secUni.length : 0;
        boolean[] skipFull = this.chunking$skipFullSec;
        boolean[] skipPrep = this.chunking$skipPrepareSec;
        int skipLen = skipFull != null ? skipFull.length : 0;
        int skipPrepLen = skipPrep != null ? skipPrep.length : 0;
        if (fastAq != null) {
            if (skipFull != null && stepY == 1) {
                for (int iy = 0; iy <= topIdx; iy++) {
                    int by = minY + iy;
                    int sIdx = (by >> 4) - secMin;
                    if (sIdx >= 0 && sIdx < skipLen) {
                        if (skipPrep != null && sIdx < skipPrepLen && skipPrep[sIdx]) {
                            int endIy = Math.min(topIdx, (((by >> 4) + 1) << 4) - 1 - minY);
                            idx += (endIy - iy + 1);
                            iy = endIy;
                            continue;
                        }
                        if (skipFull[sIdx]) {
                            blocks[iy] = (vals[idx++] > 0.0F) ? NoiseColumn.SOLID : NoiseColumn.AIR;
                            continue;
                        }
                    }
                    float d = vals[idx++];
                    if (d > 0.0F) {
                        blocks[iy] = NoiseColumn.SOLID;
                        continue;
                    }
                    if (secUni != null && sIdx >= 0 && sIdx < secLen) {
                        BlockState uf = secUni[sIdx];
                        if (uf != null) {
                            blocks[iy] = uf;
                            continue;
                        }
                        if (secMaxFluid != null && by >= secMaxFluid[sIdx]) {
                            blocks[iy] = NoiseColumn.AIR;
                            continue;
                        }
                    }
                    BlockState st = fastAq.chunking$computeSubstanceFast(bx, by, bz, d);
                    blocks[iy] = st;
                    if (st != NoiseColumn.AIR && st != NoiseColumn.SOLID && fastAq.chunking$shouldScheduleFluidUpdateFast()) {
                        fluidUpdates.set(iy);
                    }
                }
            } else {
                for (int iy = 0; iy <= topIdx; iy++) {
                    float d = vals[idx++];
                    if (d > 0.0F) {
                        blocks[iy] = NoiseColumn.SOLID;
                        continue;
                    }
                    int by = minY + iy * stepY;
                    if (secUni != null) {
                        int sIdx = (by >> 4) - secMin;
                        if (sIdx >= 0 && sIdx < secLen) {
                            BlockState uf = secUni[sIdx];
                            if (uf != null) {
                                blocks[iy] = uf;
                                continue;
                            }
                            if (secMaxFluid != null && by >= secMaxFluid[sIdx]) {
                                blocks[iy] = NoiseColumn.AIR;
                                continue;
                            }
                        }
                    }
                    BlockState st = fastAq.chunking$computeSubstanceFast(bx, by, bz, d);
                    blocks[iy] = st;
                    if (st != NoiseColumn.AIR && st != NoiseColumn.SOLID && fastAq.chunking$shouldScheduleFluidUpdateFast()) {
                        fluidUpdates.set(iy);
                    }
                }
            }
        } else {
            Aquifer aq = this.aquifer;
            for (int iy = 0; iy <= topIdx; iy++) {
                float d = vals[idx++];
                if (d > 0.0F) {
                    blocks[iy] = NoiseColumn.SOLID;
                    continue;
                }
                BlockState st = aq.computeSubstance(bx, minY + iy * stepY, bz, d);
                blocks[iy] = st;
                if (st != NoiseColumn.AIR && st != NoiseColumn.SOLID && aq.shouldScheduleFluidUpdate()) {
                    fluidUpdates.set(iy);
                }
            }
        }
        return col;
    }
}
