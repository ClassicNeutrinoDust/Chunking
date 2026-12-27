package com.chunking.engine.worldgen.mixin.surface;

import com.chunking.engine.worldgen.surface.access.SequenceSourceAccess;
import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.worldgen.surface.FastSurface;
import net.minecraft.world.level.levelgen.SurfaceRules;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

// Flattens nested SurfaceRules.SequenceRuleSource trees per chunk, drops constant non-matching rules,
// and truncates unreachable rules after any unconditional StateRule.
@Mixin(targets = "net.minecraft.world.level.levelgen.SurfaceRules$SequenceRuleSource")
public abstract class SurfaceSequenceRuleSourceMixin implements SequenceSourceAccess {
    @Shadow
    @Final
    private List<SurfaceRules.RuleSource> sequence;

    @Unique
    private volatile FastSurface.SequenceBlueprint chunking$blueprint;

    @Override
    public List<SurfaceRules.RuleSource> chunking$sequence() {
        return this.sequence;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Inject(
            method = "apply(Lnet/minecraft/world/level/levelgen/SurfaceRules$Context;)Lnet/minecraft/world/level/levelgen/SurfaceRules$SurfaceRule;",
            at = @At("HEAD"),
            cancellable = true
    )
    private void chunking$buildPrunedFlatSequence(@Coerce Object context, CallbackInfoReturnable cir) {
        if (!ModConfig.FAST_SURFACE_RULES) {
            return;
        }
        FastSurface.SequenceBlueprint bp = this.chunking$blueprint;
        if (bp == null) {
            bp = FastSurface.compileSequenceBlueprint(this.sequence);
            this.chunking$blueprint = bp;
        }
        cir.setReturnValue(FastSurface.applySequenceBlueprint(bp, context));
    }
}
