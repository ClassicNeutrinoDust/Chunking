package com.chunking.engine.worldgen.mixin.surface;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.worldgen.surface.FastMaterialRules;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.condition.BiomeCondition;
import net.minecraft.world.level.levelgen.material.condition.ConditionEvaluator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Set;

// fold possibleBiomes or cache by Holder identity
@Mixin(BiomeCondition.class)
public abstract class BiomeConditionMixin {
    @Shadow
    private boolean canNeverMatch(Set<Holder<Biome>> possibleBiomes) {
        throw new AssertionError();
    }

    @Shadow
    private boolean willAlwaysMatch(Set<Holder<Biome>> possibleBiomes) {
        throw new AssertionError();
    }

    @Inject(method = "compile", at = @At("HEAD"), cancellable = true)
    private void chunking$fastCompileBiomeCondition(
            MaterialRuleContext context,
            CallbackInfoReturnable<ConditionEvaluator> cir
    ) {
        if (!ModConfig.FAST_SURFACE_RULES) {
            return;
        }
        Set<Holder<Biome>> possible = context.possibleBiomes();
        if (possible != null) {
            if (this.canNeverMatch(possible)) {
                cir.setReturnValue(FastMaterialRules.ALWAYS_FALSE);
            } else if (this.willAlwaysMatch(possible)) {
                cir.setReturnValue(FastMaterialRules.ALWAYS_TRUE);
            }
        }
    }

    @Inject(method = "compile", at = @At("RETURN"), cancellable = true)
    private void chunking$wrapBiomeConditionCache(
            MaterialRuleContext context,
            CallbackInfoReturnable<ConditionEvaluator> cir
    ) {
        if (!ModConfig.FAST_SURFACE_RULES) {
            return;
        }
        ConditionEvaluator original = cir.getReturnValue();
        if (original == null || original == FastMaterialRules.ALWAYS_TRUE || original == FastMaterialRules.ALWAYS_FALSE) {
            return;
        }
        cir.setReturnValue(new CachedBiomeEvaluator(context, original));
    }

    private static final class CachedBiomeEvaluator implements ConditionEvaluator {
        private final MaterialRuleContext context;
        private final ConditionEvaluator delegate;
        private Holder<Biome> lastBiome;
        private boolean lastMatch;

        CachedBiomeEvaluator(MaterialRuleContext context, ConditionEvaluator delegate) {
            this.context = context;
            this.delegate = delegate;
        }

        @Override
        public boolean test() {
            Holder<Biome> cur = this.context.getBiome();
            if (cur != null && cur == this.lastBiome) {
                return this.lastMatch;
            }
            boolean match = this.delegate.test();
            if (cur != null) {
                this.lastBiome = cur;
                this.lastMatch = match;
            }
            return match;
        }
    }
}
