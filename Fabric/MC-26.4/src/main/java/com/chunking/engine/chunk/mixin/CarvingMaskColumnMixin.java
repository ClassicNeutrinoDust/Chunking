package com.chunking.engine.chunk.mixin;

import com.chunking.engine.chunk.access.CarvingMaskAccess;
import net.minecraft.world.level.chunk.CarvingMask;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

// Routes CarvingMask.Column.isCarved to the lazy long[] word array.
@Mixin(CarvingMask.Column.class)
public abstract class CarvingMaskColumnMixin {
    @Shadow
    @Final
    private int baseIndex;

    @Shadow
    @Final
    CarvingMask this$0;

    /**
     * @author Chunking
     * @reason Read directly from CarvingMask's lazy long[] words instead of empty BitSet.
     */
    @Overwrite
    public boolean isCarved(int y) {
        return ((CarvingMaskAccess) (Object) this.this$0).chunking$isCarvedAt(this.baseIndex, y);
    }
}
