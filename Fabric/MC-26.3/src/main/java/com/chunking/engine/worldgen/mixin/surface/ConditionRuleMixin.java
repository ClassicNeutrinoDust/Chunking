package com.chunking.engine.worldgen.mixin.surface;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.worldgen.surface.FastMaterialRules;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.condition.ConditionEvaluator;
import net.minecraft.world.level.levelgen.material.condition.MaterialCondition;
import net.minecraft.world.level.levelgen.material.rule.ConditionRule;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// prune dead biome branches before compiling thenRun and fuse nested ConditionRules
@Mixin(ConditionRule.class)
public abstract class ConditionRuleMixin {
    @Shadow
    @Final
    private MaterialCondition ifTrue;

    @Shadow
    @Final
    private MaterialRule thenRun;

    @Inject(method = "compile", at = @At("HEAD"), cancellable = true)
    private void chunking$fastCompileCondition(MaterialRuleContext context, CallbackInfoReturnable<RuleEvaluator> cir) {
        if (!ModConfig.FAST_SURFACE_RULES) {
            return;
        }
        ConditionEvaluator cond = this.ifTrue.compile(context);
        if (cond == FastMaterialRules.ALWAYS_FALSE) {
            cir.setReturnValue(FastMaterialRules.NOOP);
            return;
        }
        RuleEvaluator then = this.thenRun.compile(context);
        if (then == null || then == FastMaterialRules.NOOP) {
            cir.setReturnValue(FastMaterialRules.NOOP);
            return;
        }
        if (cond == FastMaterialRules.ALWAYS_TRUE) {
            cir.setReturnValue(then);
            return;
        }
        cir.setReturnValue(FastMaterialRules.conditional(cond, then));
    }
}
