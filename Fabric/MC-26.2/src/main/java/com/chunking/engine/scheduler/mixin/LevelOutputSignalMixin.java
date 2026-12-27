package com.chunking.engine.scheduler.mixin;

import com.chunking.engine.base.config.ModConfig;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// Vanilla checks hasChunkAt for the first neighbor in updateNeighbourForOutputSignal, then steps
// a second block past redstone conductors without checking whether that chunk is loaded, blocking
// the server thread in getChunkBlocking. Skip unloaded chunks cleanly.
@Mixin(Level.class)
public abstract class LevelOutputSignalMixin {
    @WrapOperation(
            method = "updateNeighbourForOutputSignal(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Block;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"
            )
    )
    private BlockState chunking$skipUnloadedComparatorCheck(
            Level instance,
            BlockPos pos,
            Operation<BlockState> original
    ) {
        if (ModConfig.PARALLEL_STATUS_TASKS && instance instanceof ServerLevel serverLevel) {
            if (serverLevel.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) {
                return Blocks.AIR.defaultBlockState();
            }
        }
        return original.call(instance, pos);
    }
}
