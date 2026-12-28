package com.chunking.engine.worldgen.mixin.surface;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.worldgen.surface.FastSurface;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(targets = "net.minecraft.world.level.levelgen.SurfaceRules$VerticalGradientConditionSource$1VerticalGradientCondition")
public abstract class VerticalGradientMixin {
    @Shadow
    @Final
    int val$trueAtAndBelow;

    @Shadow
    @Final
    int val$falseAtAndAbove;

    @Shadow
    @Final
    PositionalRandomFactory val$randomFactory;

    /**
     * @author Chunking
     * @reason Inline Xoroshiro128++ check without RNG/lambda allocs.
     */
    @Overwrite
    protected boolean compute() {
        return FastSurface.evalVerticalGradient(
                this,
                this.val$trueAtAndBelow,
                this.val$falseAtAndAbove,
                this.val$randomFactory,
                ModConfig.FAST_SURFACE_RULES && FastSurface.canFastEvalVerticalGradient()
        );
    }
}
