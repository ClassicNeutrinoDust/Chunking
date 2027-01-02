package com.chunking.engine.chunk.mixin;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.chunk.access.CarvingMaskAccess;
import com.chunking.engine.chunk.access.LevelChunkSectionAccess;
import com.chunking.engine.worldgen.noise.Aquifer263Access;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseColumn;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.BitSet;

// Lazy direct long[] bitset CarvingMask with per-section carved bitmask.
@Mixin(CarvingMask.class)
public abstract class CarvingMaskMixin implements CarvingMaskAccess {
    @Shadow
    @Final
    private int minY;

    @Shadow
    @Final
    private int height;

    @Unique
    private int chunking$nbits;

    @Unique
    private long[] chunking$words;

    @Unique
    private boolean chunking$hasBits;

    @Unique
    private long chunking$carvedSecMask;

    @Unique
    private boolean chunking$carvedSecOverflow;

    @Redirect(
            method = "<init>(II)V",
            at = @At(value = "NEW", target = "(I)Ljava/util/BitSet;")
    )
    private BitSet chunking$lazyCarvingBitSet(int nbits) {
        this.chunking$nbits = nbits;
        return ModConfig.PARALLEL_STATUS_TASKS ? new BitSet(0) : new BitSet(nbits);
    }

    /**
     * @author Chunking
     * @reason Direct long[] bitset write with lazy allocation and per-section carved mask.
     */
    @Overwrite
    public void carve(int x, int y, int z) {
        long[] words = this.chunking$words;
        if (words == null) {
            int nbits = this.chunking$nbits > 0 ? this.chunking$nbits : (256 * this.height);
            words = new long[(nbits + 63) >>> 6];
            this.chunking$words = words;
        }
        int ly = y - this.minY;
        int idx = ly + ((z + (x << 4)) * this.height);
        words[idx >>> 6] |= (1L << idx);
        this.chunking$hasBits = true;
        int secOff = (y >> 4) - (this.minY >> 4);
        if ((secOff & ~63) == 0) {
            this.chunking$carvedSecMask |= (1L << secOff);
        } else {
            this.chunking$carvedSecOverflow = true;
        }
    }

    /**
     * @author Chunking
     * @reason O(1) boolean check avoids scanning BitSet words.
     */
    @Overwrite
    public boolean isEmpty() {
        return !this.chunking$hasBits;
    }

    /**
     * @author Chunking
     * @reason Word-by-word scan skipping zero words and rebuilding per-section carved mask.
     */
    @Overwrite
    public void applyFilter(CarvingMask.Filter filter) {
        if (!this.chunking$hasBits) {
            return;
        }
        long[] words = this.chunking$words;
        if (words == null) {
            return;
        }
        int h = this.height;
        int min = this.minY;
        boolean newHasBits = false;
        long newSecMask = 0L;
        boolean newOverflow = false;
        for (int wi = 0, len = words.length; wi < len; wi++) {
            long w = words[wi];
            if (w == 0L) {
                continue;
            }
            long kept = 0L;
            long rem = w;
            int base = wi << 6;
            while (rem != 0L) {
                int bit = Long.numberOfTrailingZeros(rem);
                int idx = base + bit;
                int col = idx / h;
                int ly = idx - col * h;
                int x = col >>> 4;
                int z = col & 15;
                int y = min + ly;
                if (filter.test(x, y, z)) {
                    kept |= (1L << bit);
                    int secOff = (y >> 4) - (min >> 4);
                    if ((secOff & ~63) == 0) {
                        newSecMask |= (1L << secOff);
                    } else {
                        newOverflow = true;
                    }
                }
                rem &= (rem - 1L);
            }
            words[wi] = kept;
            if (kept != 0L) {
                newHasBits = true;
            }
        }
        this.chunking$hasBits = newHasBits;
        this.chunking$carvedSecMask = newSecMask;
        this.chunking$carvedSecOverflow = newOverflow;
    }

    @Override
    public boolean chunking$isSectionCarved(int secOffsetFromMinY) {
        if (!this.chunking$hasBits) {
            return false;
        }
        if (this.chunking$carvedSecOverflow || (secOffsetFromMinY & ~63) != 0) {
            return true;
        }
        return (this.chunking$carvedSecMask & (1L << secOffsetFromMinY)) != 0L;
    }

    @Override
    public int chunking$height() {
        return this.height;
    }

    @Override
    public boolean chunking$isCarvedAt(int baseIndex, int y) {
        if (!this.chunking$hasBits) {
            return false;
        }
        int ly = y - this.minY;
        if (ly < 0 || ly >= this.height) {
            return false;
        }
        long[] words = this.chunking$words;
        if (words == null) {
            return false;
        }
        int idx = baseIndex + ly;
        return (words[idx >>> 6] & (1L << idx)) != 0L;
    }

    @Override
    public void chunking$applyCarvingToSection(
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
    ) {
        if (!this.chunking$hasBits) {
            return;
        }
        long[] words = this.chunking$words;
        if (words == null) {
            return;
        }
        int lyLo = Math.max(0, secMinY - this.minY);
        int lyHi = Math.min(this.height - 1, secMinY + 15 - this.minY);
        if (lyLo > lyHi) {
            return;
        }
        Aquifer263Access aqFast = (aquifer instanceof Aquifer263Access a) ? a : null;
        LevelChunkSectionAccess secAcc = (LevelChunkSectionAccess) sec;
        BlockState airState = Blocks.AIR.defaultBlockState();
        int h = this.height;
        int strideX = 16 * volSizeY;
        int min = this.minY;
        for (int x = 0; x < 16; x++) {
            int bx = volMinX + x;
            int xColOff = (x << 4);
            int xDensOff = x * strideX + yOff;
            for (int z = 0; z < 16; z++) {
                int colBase = (z + xColOff) * h;
                int bitStart = colBase + lyLo;
                int bitEnd = colBase + lyHi;
                int wStart = bitStart >>> 6;
                int wEnd = bitEnd >>> 6;
                int bz = volMinZ + z;
                int xzDensOff = xDensOff + z * volSizeY;
                for (int wi = wStart; wi <= wEnd; wi++) {
                    long w = words[wi];
                    if (w == 0L) {
                        continue;
                    }
                    int lo = (wi == wStart) ? (bitStart & 63) : 0;
                    int hi = (wi == wEnd) ? (bitEnd & 63) : 63;
                    long mask = (-1L << lo) & (-1L >>> (63 - hi));
                    long rem = w & mask;
                    int wordBase = wi << 6;
                    while (rem != 0L) {
                        int bit = Long.numberOfTrailingZeros(rem);
                        int idx = wordBase + bit;
                        int ly = idx - colBase;
                        int by = min + ly;
                        int secY = by & 15;
                        rem &= (rem - 1L);
                        if (densityVals[xzDensOff + secY] <= 0.0F) {
                            continue;
                        }
                        BlockState carverState = (aqFast != null)
                                ? aqFast.chunking$computeSubstanceFast(bx, by, bz, 0.0D)
                                : aquifer.computeSubstance(bx, by, bz, 0.0D);
                        if (carverState == NoiseColumn.AIR) {
                            secAcc.chunking$setBlockStateUnchecked(x, secY, z, airState);
                        } else if (carverState != null && carverState != NoiseColumn.SOLID) {
                            secAcc.chunking$setBlockStateUnchecked(x, secY, z, carverState);
                            boolean sched = (aqFast != null)
                                    ? aqFast.chunking$shouldScheduleFluidUpdateFast()
                                    : aquifer.shouldScheduleFluidUpdate();
                            if (sched) {
                                mutPos.set(bx, by, bz);
                                chunk.markPosForPostProcessing(mutPos);
                            }
                        }
                    }
                }
            }
        }
    }
}
