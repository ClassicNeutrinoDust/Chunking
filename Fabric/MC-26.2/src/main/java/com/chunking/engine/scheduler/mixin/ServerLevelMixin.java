package com.chunking.engine.scheduler.mixin;

import com.chunking.engine.base.core.ChunkEngine;
import com.chunking.engine.scheduler.mixin.accessor.LevelThreadAccessor;
import com.chunking.engine.scheduler.FrameGuard;
import com.chunking.engine.scheduler.LoadPacer;
import com.chunking.engine.scheduler.TaskQueue;
import com.chunking.engine.scheduler.TickBudget;
import com.chunking.engine.scheduler.MoveTracker;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

// caps LevelTicks per tick (vanilla is 65536)
@Mixin(ServerLevel.class)
public abstract class ServerLevelMixin {
    @Unique
    private int chunking$lastLevelTickCap = 256;

    @ModifyArg(
            method = "tick",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/ticks/LevelTicks;tick(JILjava/util/function/BiConsumer;)V",
                    ordinal = 0
            ),
            index = 1,
            require = 0
    )
    private int chunking$budgetBlockTicksPerServerTick(int vanillaMaxTicks) {
        FrameGuard gov = FrameGuard.get();
        double lastTickMs = TickBudget.lastRecordedTickMs();
        if (lastTickMs > 35.0D) {
            return Math.min(vanillaMaxTicks, 256);
        }
        if (lastTickMs > 22.0D || gov.isServerTickPressured()) {
            return Math.min(vanillaMaxTicks, 512);
        }
        boolean fastMotion = false;
        MoveTracker.PlayerMotion[] motions =
                ChunkEngine.get().velocityTracker().getAnyActiveMotions();
        if (motions != null) {
            for (int i = 0; i < motions.length; i++) {
                MoveTracker.PlayerMotion m = motions[i];
                if (m != null && m.speedXZ >= 0.65D) {
                    fastMotion = true;
                    break;
                }
            }
        }
        int activeWorldgen = TaskQueue.inFlightCount()
                + ChunkEngine.get().featureLock().activeDispatchedCount()
                + (LoadPacer.hasPending() ? 1 : 0);
        if (gov.isInitialWorldLoadWindow() || activeWorldgen > 0 || fastMotion) {
            return Math.min(vanillaMaxTicks, 1024);
        }
        return vanillaMaxTicks;
    }

    @ModifyArg(
            method = "tick",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/ticks/LevelTicks;tick(JILjava/util/function/BiConsumer;)V",
                    ordinal = 1
            ),
            index = 1,
            require = 0
    )
    private int chunking$budgetScheduledTicksPerServerTick(int vanillaMaxTicks) {
        FrameGuard gov = FrameGuard.get();
        double lastTickMs = TickBudget.lastRecordedTickMs();
        if (lastTickMs > 35.0D) {
            this.chunking$lastLevelTickCap = 96;
            return Math.min(vanillaMaxTicks, 96);
        }
        if (lastTickMs > 25.0D || gov.isServerTickPressured()) {
            this.chunking$lastLevelTickCap = 160;
            return Math.min(vanillaMaxTicks, 160);
        }
        MoveTracker.PlayerMotion[] motions =
                ChunkEngine.get().velocityTracker().getAnyActiveMotions();
        if (motions != null) {
            for (int i = 0; i < motions.length; i++) {
                MoveTracker.PlayerMotion m = motions[i];
                if (m != null && m.speedXZ >= 0.65D) {
                    this.chunking$lastLevelTickCap = 256;
                    return Math.min(vanillaMaxTicks, 256);
                }
            }
        }
        int activeWorldgen = TaskQueue.inFlightCount()
                + ChunkEngine.get().featureLock().activeDispatchedCount()
                + (LoadPacer.hasPending() ? 1 : 0);
        if (gov.isInitialWorldLoadWindow()
                || activeWorldgen > 0
                || lastTickMs > 16.0D) {
            this.chunking$lastLevelTickCap = 256;
            return Math.min(vanillaMaxTicks, 256);
        }
        int ramped = Math.min(768, Math.max(256, this.chunking$lastLevelTickCap + 32));
        this.chunking$lastLevelTickCap = ramped;
        return Math.min(vanillaMaxTicks, ramped);
    }

    @WrapOperation(
            method = "getNextEntityId",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerChunkCache;hasEntityWithId(I)Z"
            ),
            require = 0
    )
    private boolean chunking$safeHasEntityWithId(
            ServerChunkCache instance,
            int entityId,
            Operation<Boolean> original
    ) {
        if (Thread.currentThread() != ((LevelThreadAccessor) (Object) this).chunking$getThread()) {
            return false;
        }
        return original.call(instance, entityId);
    }

    // needs FULL chunk here or ENTITY_LOAD deadlocks
    @WrapOperation(
            method = "getCurrentDifficultyAt",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;hasChunkAt(Lnet/minecraft/core/BlockPos;)Z"
            ),
            require = 0
    )
    private boolean chunking$requireFullChunkForDifficulty(
            ServerLevel instance,
            BlockPos pos,
            Operation<Boolean> original
    ) {
        if (!original.call(instance, pos)) {
            return false;
        }
        return instance.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null;
    }
}
