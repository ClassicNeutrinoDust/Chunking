package com.chunking.engine.scheduler.mixin;

import com.chunking.engine.scheduler.TaskQueue;
import com.chunking.engine.scheduler.TickBudget;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.util.thread.BlockableEventLoop;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.function.BooleanSupplier;

// tracks managedBlock depth and skips waitUntilNextTick
@Mixin(BlockableEventLoop.class)
public abstract class BlockableEventLoopMixin {
    @Unique
    private static final ClassValue<Boolean> CHUNKING$IS_CHUNK_CACHE_EXECUTOR = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return type.getEnclosingClass() == ServerChunkCache.class;
        }
    };

    @WrapMethod(method = "managedBlock")
    private void chunking$trackManagedBlockDepth(BooleanSupplier stopCondition, Operation<Void> original) {
        if ((Object) this instanceof MinecraftServer) {
            original.call(stopCondition);
            return;
        }
        TickBudget.enterManagedBlock();
        boolean isChunkExecutor = CHUNKING$IS_CHUNK_CACHE_EXECUTOR.get(this.getClass());
        boolean enteredWait = false;
        boolean enteredUrgent = false;
        try {
            if (isChunkExecutor) {
                TaskQueue.enterManagedBlockWait();
                enteredWait = true;
                enteredUrgent = TaskQueue.enterUrgentManagedBlock();
                if (!enteredUrgent) {
                    try {
                        TaskQueue.wakeIfQueued();
                        com.chunking.engine.base.core.ChunkEngine.get().workerPool().executor()
                                .execute(() -> com.chunking.engine.base.core.ChunkEngine.get().featureLock().pumpPending());
                        com.chunking.engine.scheduler.FrameGuard.get().wakeDispatchers();
                    } catch (Throwable ignored) {
                    }
                }
                final long blockStartNs = System.nanoTime();
                final BooleanSupplier baseStop = stopCondition;
                BooleanSupplier valveStop = () -> {
                    if (baseStop.getAsBoolean()) {
                        return true;
                    }
                    TaskQueue.maybeTriggerEmergencyRelieve(blockStartNs);
                    return false;
                };
                original.call(valveStop);
                return;
            }
            original.call(stopCondition);
        } finally {
            if (enteredUrgent) {
                TaskQueue.exitUrgentManagedBlock();
            }
            if (enteredWait) {
                TaskQueue.exitManagedBlockWait();
                TaskQueue.clearPendingSyncChunkCandidate();
            }
            TickBudget.exitManagedBlock();
        }
    }
}
