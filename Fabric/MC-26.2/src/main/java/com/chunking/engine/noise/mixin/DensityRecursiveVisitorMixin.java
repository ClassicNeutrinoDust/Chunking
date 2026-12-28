package com.chunking.engine.noise.mixin;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.noise.RouterCache;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

// memoize RecursiveVisitor in NoiseChunk.<init>
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunction$1RecursiveVisitor")
public abstract class DensityRecursiveVisitorMixin {
    @Shadow
    @Final
    DensityFunction.Visitor val$visitor;

    /**
     * @author Chunking
     * @reason Avoid lambda/CIR allocs in RecursiveVisitor.apply.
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
