package com.chunking.engine.noise.mixin;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.noise.RouterCache;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

// Memoizes DensityFunction$1RecursiveVisitor#apply by input reference identity during NoiseChunk
// initialization without MixinExtras Operation lambda or CallbackInfoReturnable allocations.
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunction$1RecursiveVisitor")
public abstract class DensityRecursiveVisitorMixin {
    @Shadow
    @Final
    DensityFunction.Visitor val$visitor;

    /**
     * @author Chunking
     * @reason Eliminate MixinExtras Operation lambda and CallbackInfoReturnable allocations in RecursiveVisitor.apply.
     */
    @Overwrite
    public DensityFunction apply(DensityFunction df) {
        if (!ModConfig.SIMD_NOISE) {
            return this.val$visitor.apply(df.mapChildren((DensityFunction.Visitor) (Object) this));
        }
        RouterCache.WrapState s = RouterCache.getIfActive();
        if (s == null) {
            return this.val$visitor.apply(df.mapChildren((DensityFunction.Visitor) (Object) this));
        }
        if (s.invariantSet != null && s.invariantSet.containsKey(df)) {
            return df;
        }
        DensityFunction cached = s.memo.get(df);
        if (cached != null) {
            return cached;
        }
        DensityFunction res = this.val$visitor.apply(df.mapChildren((DensityFunction.Visitor) (Object) this));
        s.memo.put(df, res);
        return res;
    }
}
