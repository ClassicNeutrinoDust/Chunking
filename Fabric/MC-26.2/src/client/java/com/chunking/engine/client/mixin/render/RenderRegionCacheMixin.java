package com.chunking.engine.client.mixin.render;

import com.chunking.engine.client.access.RenderRegionCacheAccess;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.client.renderer.chunk.RenderRegionCache;
import net.minecraft.client.renderer.chunk.SectionCopy;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(RenderRegionCache.class)
public abstract class RenderRegionCacheMixin implements RenderRegionCacheAccess {
    @Shadow
    @Final
    private Long2ObjectMap<SectionCopy> sectionCopyCache;

    @Override
    public void chunking$clearCache() {
        if (!this.sectionCopyCache.isEmpty()) {
            this.sectionCopyCache.clear();
        }
    }
}
