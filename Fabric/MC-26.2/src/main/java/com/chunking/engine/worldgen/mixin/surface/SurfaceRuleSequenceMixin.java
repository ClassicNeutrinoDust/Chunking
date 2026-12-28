package com.chunking.engine.worldgen.mixin.surface;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.worldgen.surface.access.SequenceRuleAccess;
import com.chunking.engine.worldgen.surface.FastSurface;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.List;

@Mixin(targets = "net.minecraft.world.level.levelgen.SurfaceRules$SequenceRule")
public abstract class SurfaceRuleSequenceMixin implements SequenceRuleAccess {
    @Shadow
    @Final
    private List<?> rules;

    @Unique
    private Object[] chunking$ruleArray;

    @Override
    public Object[] chunking$flatRules() {
        Object[] arr = this.chunking$ruleArray;
        if (arr == null) {
            arr = FastSurface.toRuleArray(this.rules);
            this.chunking$ruleArray = arr;
        }
        return arr;
    }

    /**
     * @author Chunking
     * @reason Flatten SequenceRule list into array to skip iterator.
     */
    @Overwrite
    public BlockState tryApply(int x, int y, int z) {
        if (!ModConfig.FAST_SURFACE_RULES) {
            return FastSurface.evalListFallback(this.rules, x, y, z);
        }
        return FastSurface.evalSequence(chunking$flatRules(), x, y, z);
    }
}
