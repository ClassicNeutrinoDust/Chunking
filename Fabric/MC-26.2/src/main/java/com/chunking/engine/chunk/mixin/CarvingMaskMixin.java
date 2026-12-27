package com.chunking.engine.chunk.mixin;

import com.chunking.engine.base.config.ModConfig;
import net.minecraft.world.level.chunk.CarvingMask;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.BitSet;

// Lazily sizes CarvingMask's BitSet backing array so uncarved chunks allocate 0 longs, and on the
// first carved block allocates the full size once to avoid repeated BitSet.expandTo resizes.
@Mixin(CarvingMask.class)
public abstract class CarvingMaskMixin {
    @Shadow
    @Final
    @Mutable
    private BitSet mask;

    @Shadow
    private int getIndex(int x, int y, int z) {
        throw new AssertionError();
    }

    @Unique
    private int chunking$nbits;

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
     * @reason Pre-size lazy CarvingMask BitSet once on first carved block to eliminate Arrays.copyOf growth churn.
     */
    @Overwrite
    public void set(int x, int y, int z) {
        if (ModConfig.PARALLEL_STATUS_TASKS && this.mask.size() == 0 && this.chunking$nbits > 0) {
            this.mask = new BitSet(this.chunking$nbits);
        }
        this.mask.set(this.getIndex(x, y, z));
    }
}
