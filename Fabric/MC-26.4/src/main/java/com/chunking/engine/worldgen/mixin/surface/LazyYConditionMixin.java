package com.chunking.engine.worldgen.mixin.surface;

import com.chunking.engine.worldgen.mixin.accessor.surface.MaterialRuleContextAccessor;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

// skip boxed Boolean allocation and null-check overhead in
@Mixin(MaterialRuleContext.LazyYCondition.class)
public abstract class LazyYConditionMixin {
    @Shadow
    @Final
    protected MaterialRuleContext context;

    @Shadow
    private long lastUpdate;

    @Shadow
    protected abstract boolean compute();

    @Unique
    private boolean chunking$cachedResult;

    /**
     * @author Chunking
     * @reason Primitive boolean cache avoids Boolean boxing on every Y step during buildSurface.
     */
    @Overwrite
    public boolean test() {
        long now = ((MaterialRuleContextAccessor) (Object) this.context).chunking$lastUpdateY();
        if (now != this.lastUpdate) {
            this.lastUpdate = now;
            this.chunking$cachedResult = this.compute();
        }
        return this.chunking$cachedResult;
    }
}
