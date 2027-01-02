package com.chunking.engine.client.mixin.render;

import com.chunking.engine.base.config.ModConfig;
import com.google.common.collect.ImmutableMap;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.chunk.SectionCopy;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Map;

// skip ImmutableMap.copyOf(blockEntities) when section has no block entities
@Mixin(SectionCopy.class)
public abstract class SectionCopyMixin {
    @SuppressWarnings({"unchecked", "rawtypes"})
    @WrapOperation(
            method = "<init>(Lnet/minecraft/world/level/chunk/LevelChunk;I)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/google/common/collect/ImmutableMap;copyOf(Ljava/util/Map;)Lcom/google/common/collect/ImmutableMap;"
            ),
            require = 0
    )
    private ImmutableMap chunking$skipEmptySectionBlockEntities(
            Map<?, ?> map,
            Operation<ImmutableMap> original,
            @Local(argsOnly = true) LevelChunk chunk,
            @Local(argsOnly = true) int sectionIndex
    ) {
        if (!ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            return original.call(map);
        }
        if (map == null || map.isEmpty()) {
            return ImmutableMap.of();
        }
        int targetSecY = chunk.getSectionYFromSectionIndex(sectionIndex);
        for (Object key : map.keySet()) {
            if (key instanceof BlockPos pos && (pos.getY() >> 4) == targetSecY) {
                return original.call(map);
            }
        }
        return ImmutableMap.of();
    }
}
