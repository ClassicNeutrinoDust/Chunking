package com.chunking.engine.worldgen.mixin.surface;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.worldgen.mixin.accessor.random.LegacyPositionalAccessor;
import com.chunking.engine.worldgen.mixin.accessor.random.XoroshiroPositionalAccessor;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

// inline vertical gradient check, zero alloc
// and skip LazyYCondition outside band
@Mixin(targets = "net.minecraft.world.level.levelgen.material.condition.VerticalGradientCondition$1")
public abstract class VerticalGradientConditionMixin extends MaterialRuleContext.LazyYCondition {
    @Shadow
    @Final
    int val$trueAtAndBelow;

    @Shadow
    @Final
    int val$falseAtAndAbove;

    @Shadow
    @Final
    PositionalRandomFactory val$randomFactory;

    protected VerticalGradientConditionMixin(MaterialRuleContext context) {
        super(context);
    }

    @Override
    public boolean test() {
        int y = this.context.blockY();
        if (y <= this.val$trueAtAndBelow) {
            return true;
        }
        if (y >= this.val$falseAtAndAbove) {
            return false;
        }
        return super.test();
    }

    /**
     * @author Chunking
     * @reason Inline positional RNG without allocating RandomSource or boxing Boolean.
     */
    @Overwrite
    protected boolean compute() {
        int y = this.context.blockY();
        int loY = this.val$trueAtAndBelow;
        if (y <= loY) {
            return true;
        }
        int hiY = this.val$falseAtAndAbove;
        if (y >= hiY) {
            return false;
        }
        double threshold = Mth.map((double) y, (double) loY, (double) hiY, 1.0D, 0.0D);
        if (ModConfig.FAST_SURFACE_RULES) {
            if (this.val$randomFactory instanceof XoroshiroPositionalAccessor acc) {
                long s0 = Mth.getSeed(this.context.blockX(), y, this.context.blockZ()) ^ acc.chunking$getSeedLo();
                long s1 = acc.chunking$getSeedHi();
                if ((s0 | s1) == 0L) {
                    s0 = -7046029254386353131L;
                    s1 = 7640891576956012809L;
                }
                long bits = (Long.rotateLeft(s0 + s1, 17) + s0) >>> 40;
                return (bits * 5.9604645E-8F) < threshold;
            }
            if (this.val$randomFactory instanceof LegacyPositionalAccessor lacc) {
                long seed = Mth.getSeed(this.context.blockX(), y, this.context.blockZ()) ^ lacc.chunking$getSeed();
                long s = (seed ^ 25214903917L) & 281474976710655L;
                s = (s * 25214903917L + 11L) & 281474976710655L;
                int bits = (int) (s >>> 24);
                return (bits * 5.9604645E-8F) < threshold;
            }
        }
        return this.val$randomFactory.at(this.context.blockX(), y, this.context.blockZ()).nextFloat() < threshold;
    }
}
