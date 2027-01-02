package com.chunking.engine.chunk.mixin;

import com.chunking.engine.base.config.ModConfig;
import net.minecraft.world.level.chunk.CarvingMask;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.BitSet;

// lazy direct long[] bitset CarvingMask (lazy alloc, word-scan visit)
@Mixin(CarvingMask.class)
public abstract class CarvingMaskMixin {
    @Shadow
    @Final
    private int minY;

    @Shadow
    @Final
    private int height;

    @Shadow
    private void visitSegment(CarvingMask.Visitor visitor, int startIndex, int endIndex) {
        throw new AssertionError();
    }

    @Unique
    private int chunking$nbits;

    @Unique
    private long[] chunking$words;

    @Unique
    private boolean chunking$hasBits;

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
     * @reason Direct long[] bitset write with lazy allocation on first carve.
     */
    @Overwrite
    public void carve(int x, int y, int z) {
        long[] words = this.chunking$words;
        if (words == null) {
            int nbits = this.chunking$nbits > 0 ? this.chunking$nbits : (256 * this.height);
            words = new long[(nbits + 63) >>> 6];
            this.chunking$words = words;
        }
        int idx = (y - this.minY) + ((z + (x << 4)) * this.height);
        words[idx >>> 6] |= (1L << idx);
        this.chunking$hasBits = true;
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
     * @reason Direct long[] word-level run scanning avoids BitSet nextSetBit/nextClearBit overhead.
     */
    @Overwrite
    public void visit(CarvingMask.Visitor visitor) {
        if (!this.chunking$hasBits) {
            return;
        }
        long[] words = this.chunking$words;
        if (words == null) {
            return;
        }
        int len = words.length;
        int runStart = -1;
        for (int wi = 0; wi < len; wi++) {
            long w = words[wi];
            if (w == 0L) {
                if (runStart >= 0) {
                    this.visitSegment(visitor, runStart, (wi << 6) - 1);
                    runStart = -1;
                }
                continue;
            }
            if (w == -1L) {
                if (runStart < 0) {
                    runStart = wi << 6;
                }
                continue;
            }
            int base = wi << 6;
            int bit = 0;
            while (bit < 64) {
                if (runStart < 0) {
                    long rem = w >>> bit;
                    if (rem == 0L) {
                        break;
                    }
                    bit += Long.numberOfTrailingZeros(rem);
                    runStart = base + bit;
                }
                long invRem = (~w) >>> bit;
                if (invRem == 0L) {
                    break;
                }
                int tz0 = Long.numberOfTrailingZeros(invRem);
                this.visitSegment(visitor, runStart, base + bit + tz0 - 1);
                runStart = -1;
                bit += tz0;
            }
        }
        if (runStart >= 0) {
            this.visitSegment(visitor, runStart, (len << 6) - 1);
        }
    }
}
