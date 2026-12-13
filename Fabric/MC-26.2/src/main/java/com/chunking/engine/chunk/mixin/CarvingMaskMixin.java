package com.chunking.engine.chunk.mixin;

import com.chunking.engine.base.config.ModConfig;
import net.minecraft.world.level.chunk.CarvingMask;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.BitSet;

// Lazily sizes CarvingMask's BitSet backing array so uncarved chunks allocate 0 longs instead of 12 KB
// and underground-only caves only grow up to the highest carved Y.
@Mixin(CarvingMask.class)
public abstract class CarvingMaskMixin {
    @Redirect(
            method = "<init>(II)V",
            at = @At(value = "NEW", target = "(I)Ljava/util/BitSet;")
    )
    private BitSet chunking$lazyCarvingBitSet(int nbits) {
        return ModConfig.PARALLEL_STATUS_TASKS ? new BitSet(0) : new BitSet(nbits);
    }
}
