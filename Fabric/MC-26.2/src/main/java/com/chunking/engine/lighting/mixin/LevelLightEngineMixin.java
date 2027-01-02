package com.chunking.engine.lighting.mixin;

import com.chunking.engine.base.config.ModConfig;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.lighting.LightEngine;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

// runs block and sky light side by side on servers
@Mixin(LevelLightEngine.class)
public abstract class LevelLightEngineMixin {
    @Shadow
    @Final
    private LightEngine<?, ?> blockEngine;

    @Shadow
    @Final
    private LightEngine<?, ?> skyEngine;

    @Unique
    private static final AtomicInteger CHUNKING$BLOCK_LIGHT_THREAD_IDS = new AtomicInteger(1);

    @Unique
    private static volatile ExecutorService CHUNKING$BLOCK_LIGHT_EXEC;

    @Unique
    private static ExecutorService chunking$blockLightExec() {
        ExecutorService exec = CHUNKING$BLOCK_LIGHT_EXEC;
        if (exec != null) {
            return exec;
        }
        synchronized (LevelLightEngineMixin.class) {
            exec = CHUNKING$BLOCK_LIGHT_EXEC;
            if (exec == null) {
                int cpus = Runtime.getRuntime().availableProcessors();
                int threads = Math.max(2, Math.min(16, cpus >= 8 ? cpus / 4 : (cpus >= 6 ? 3 : 2)));
                int prio = ModConfig.isClientEnvironment()
                        ? Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1)
                        : Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 1);
                exec = Executors.newFixedThreadPool(
                        threads,
                        r -> {
                            Thread t = new Thread(r, "Chunking-BlockLight-" + CHUNKING$BLOCK_LIGHT_THREAD_IDS.getAndIncrement());
                            t.setDaemon(true);
                            t.setPriority(prio);
                            return t;
                        }
                );
                CHUNKING$BLOCK_LIGHT_EXEC = exec;
            }
            return exec;
        }
    }

    @Inject(method = "runLightUpdates", at = @At("HEAD"), cancellable = true)
    private void chunking$runBlockAndSkyInParallel(CallbackInfoReturnable<Integer> cir) {
        if (!ModConfig.PARALLEL_STATUS_TASKS
                || ModConfig.isClientEnvironment()
                || com.chunking.engine.scheduler.FrameGuard.get().hasActiveClientFrames()
                || !((Object) this instanceof ThreadedLevelLightEngine)
                || this.blockEngine == null
                || this.skyEngine == null) {
            return;
        }
        if (this.blockEngine.hasLightWork() && this.skyEngine.hasLightWork()) {
            if (this.blockEngine instanceof com.chunking.engine.lighting.access.LightEngineAccess ba
                    && this.skyEngine instanceof com.chunking.engine.lighting.access.LightEngineAccess sa
                    && (ba.chunking$pendingQueueSize() + sa.chunking$pendingQueueSize()) < 32) {
                return;
            }
            CompletableFuture<Integer> blockFuture =
                    CompletableFuture.supplyAsync(this.blockEngine::runLightUpdates, chunking$blockLightExec());
            int skyUpdates;
            Throwable skyFailure = null;
            try {
                skyUpdates = this.skyEngine.runLightUpdates();
            } catch (Throwable t) {
                skyFailure = t;
                throw t;
            } finally {
                if (skyFailure != null) {
                    try {
                        blockFuture.join();
                    } catch (Throwable suppressed) {
                        skyFailure.addSuppressed(suppressed);
                    }
                }
            }
            cir.setReturnValue(skyUpdates + blockFuture.join());
        }
    }
}
