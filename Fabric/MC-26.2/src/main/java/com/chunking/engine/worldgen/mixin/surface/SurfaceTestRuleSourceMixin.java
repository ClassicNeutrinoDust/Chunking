package com.chunking.engine.worldgen.mixin.surface;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.worldgen.surface.FastSurface;
import net.minecraft.world.level.levelgen.SurfaceRules;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// Algebraically eliminates dead TestRule branches when ifTrue is constant-false or thenRun is
// never-matching, and unwraps TestRule when ifTrue is constant-true.
@Mixin(targets = "net.minecraft.world.level.levelgen.SurfaceRules$TestRuleSource")
public abstract class SurfaceTestRuleSourceMixin {
    @Shadow
    @Final
    private SurfaceRules.ConditionSource ifTrue;

    @Shadow
    @Final
    private SurfaceRules.RuleSource thenRun;

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Inject(
            method = "apply(Lnet/minecraft/world/level/levelgen/SurfaceRules$Context;)Lnet/minecraft/world/level/levelgen/SurfaceRules$SurfaceRule;",
            at = @At("HEAD"),
            cancellable = true
    )
    private void chunking$pruneDeadTestRule(@Coerce Object context, CallbackInfoReturnable cir) {
        if (!ModConfig.FAST_SURFACE_RULES
                || (!FastSurface.canBuildTestRule() && !FastSurface.canCompileCondition())) {
            return;
        }
        Object cond = FastSurface.evalConditionSource(this.ifTrue, context);
        if (FastSurface.isAlwaysFalse(cond)) {
            cir.setReturnValue(FastSurface.NEVER_MATCH_RULE);
            return;
        }
        Object followup = FastSurface.evalRuleSource(this.thenRun, context);
        if (followup == null || FastSurface.isNeverMatch(followup)) {
            cir.setReturnValue(FastSurface.NEVER_MATCH_RULE);
            return;
        }
        if (FastSurface.isAlwaysTrue(cond)) {
            cir.setReturnValue(followup);
            return;
        }
        cir.setReturnValue(FastSurface.newTestRule(cond, followup));
    }
}
