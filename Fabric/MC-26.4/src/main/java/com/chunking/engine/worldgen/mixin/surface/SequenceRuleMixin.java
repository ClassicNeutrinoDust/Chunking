package com.chunking.engine.worldgen.mixin.surface;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.worldgen.surface.FastMaterialRules;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.rule.BlockRule;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import net.minecraft.world.level.levelgen.material.rule.SequenceRule;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.List;

// flatten SequenceRule, drop NOOPs, stop on BlockRule
@Mixin(SequenceRule.class)
public abstract class SequenceRuleMixin {
    @Shadow
    @Final
    private List<MaterialRule> sequence;

    @Inject(method = "compile", at = @At("HEAD"), cancellable = true)
    private void chunking$fastCompileSequence(MaterialRuleContext context, CallbackInfoReturnable<RuleEvaluator> cir) {
        if (!ModConfig.FAST_SURFACE_RULES) {
            return;
        }
        List<MaterialRule> seq = this.sequence;
        int n = seq.size();
        if (n == 0) {
            cir.setReturnValue(FastMaterialRules.NOOP);
            return;
        }
        if (n == 1) {
            RuleEvaluator single = seq.get(0).compile(context);
            cir.setReturnValue(single != null ? single : FastMaterialRules.NOOP);
            return;
        }
        ArrayList<RuleEvaluator> compiled = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            MaterialRule rule = seq.get(i);
            RuleEvaluator eval = rule.compile(context);
            if (eval != null && eval != FastMaterialRules.NOOP) {
                compiled.add(eval);
                if (rule instanceof BlockRule) {
                    break;
                }
            }
        }
        cir.setReturnValue(FastMaterialRules.flattenSequence(compiled));
    }
}
