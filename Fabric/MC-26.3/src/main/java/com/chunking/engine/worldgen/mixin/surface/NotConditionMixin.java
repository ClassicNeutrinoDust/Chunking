package com.chunking.engine.worldgen.mixin.surface;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.worldgen.surface.FastMaterialRules;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.condition.ConditionEvaluator;
import net.minecraft.world.level.levelgen.material.condition.MaterialCondition;
import net.minecraft.world.level.levelgen.material.condition.NotCondition;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// fold constant NotConditions at compile time
@Mixin(NotCondition.class)
public abstract class NotConditionMixin {
    @Shadow
    @Final
    private MaterialCondition target;

    @Inject(method = "compile", at = @At("HEAD"), cancellable = true)
    private void chunking$foldNot(MaterialRuleContext ctx, CallbackInfoReturnable<ConditionEvaluator> cir) {
        if (!ModConfig.FAST_SURFACE_RULES) {
            return;
        }
        cir.setReturnValue(FastMaterialRules.not(this.target.compile(ctx)));
    }
}
