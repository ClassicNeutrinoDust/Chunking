package com.chunking.engine.client.mixin.render;

import com.chunking.engine.base.config.ModConfig;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

// Replaces vanilla's Vec3.atCenterOf(pos) allocation inside default BlockEntityRenderer.shouldRender
// checks with primitive squared-distance math.
@Mixin(BlockEntityRenderDispatcher.class)
public abstract class BlockEntityRenderDispatcherMixin {
    @Unique
    private static final ClassValue<Boolean> CHUNKING$USES_DEFAULT_SHOULD_RENDER = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("shouldRender", BlockEntity.class, Vec3.class)
                        .getDeclaringClass() == BlockEntityRenderer.class;
            } catch (Throwable ignored) {
                return Boolean.FALSE;
            }
        }
    };

    @WrapOperation(
            method = "tryExtractRenderState",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderer;shouldRender(Lnet/minecraft/world/level/block/entity/BlockEntity;Lnet/minecraft/world/phys/Vec3;)Z"
            ),
            require = 0
    )
    private boolean chunking$fastDefaultShouldRender(
            BlockEntityRenderer<BlockEntity, ?> renderer,
            BlockEntity blockEntity,
            Vec3 cameraPos,
            Operation<Boolean> original
    ) {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS
                && CHUNKING$USES_DEFAULT_SHOULD_RENDER.get(renderer.getClass())) {
            BlockPos pos = blockEntity.getBlockPos();
            double dx = (pos.getX() + 0.5D) - cameraPos.x;
            double dy = (pos.getY() + 0.5D) - cameraPos.y;
            double dz = (pos.getZ() + 0.5D) - cameraPos.z;
            double dist = renderer.getViewDistance();
            if (com.chunking.engine.scheduler.FrameGuard.get().isIntegratedGpu() && dist > 40.0D) {
                dist = 40.0D;
            }
            return (dx * dx + dy * dy + dz * dz) < (dist * dist);
        }
        return original.call(renderer, blockEntity, cameraPos);
    }
}
