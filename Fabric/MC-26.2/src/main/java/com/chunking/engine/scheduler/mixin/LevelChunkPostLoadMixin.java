package com.chunking.engine.scheduler.mixin;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.scheduler.FrameGuard;
import com.chunking.engine.scheduler.PostLoadGuard;
import com.chunking.engine.scheduler.TickBudget;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// Tracks active server-side LevelChunk.runPostLoad() executions so re-entrant Level.getChunk(cx, cz)
// callbacks never self-deadlock on the incomplete FULL future, and defers synchronous fluid
// post-processing ticks during live gameplay onto LevelTicks so ServerLevelMixin caps them cleanly.
@Mixin(LevelChunk.class)
public abstract class LevelChunkPostLoadMixin {
    @WrapMethod(method = "runPostLoad")
    private void chunking$guardReEntrantPostLoad(Operation<Void> original) {
        LevelChunk self = (LevelChunk) (Object) this;
        PostLoadGuard.enter(self);
        try {
            original.call();
        } finally {
            PostLoadGuard.exit(self);
        }
    }

    @WrapOperation(
            method = "postProcessGeneration",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/material/FluidState;tick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)V"
            ),
            require = 0
    )
    private void chunking$deferFluidPostProcessTick(
            FluidState fluidState,
            ServerLevel serverLevel,
            BlockPos pos,
            BlockState blockState,
            Operation<Void> original
    ) {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS
                && (TickBudget.hasOnlinePlayers() || FrameGuard.get().isClientJoiningOrActive())) {
            serverLevel.scheduleTick(pos, fluidState.getType(), 1);
            return;
        }
        original.call(fluidState, serverLevel, pos, blockState);
    }
}
