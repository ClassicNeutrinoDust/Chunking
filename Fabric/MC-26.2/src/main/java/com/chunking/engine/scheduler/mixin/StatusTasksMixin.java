package com.chunking.engine.scheduler.mixin;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.ChunkEngine;
import com.chunking.engine.base.core.StageTimer;
import com.chunking.engine.scheduler.LoadPacer;
import com.chunking.engine.scheduler.TaskQueue;
import com.chunking.engine.chunk.access.ChunkAccessCleanup;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatusTasks;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

@Mixin(ChunkStatusTasks.class)
public abstract class StatusTasksMixin {
    @Unique
    private static final Logger CHUNKING$LOGGER = LoggerFactory.getLogger("Chunking");

    @Unique
    private static final boolean CHUNKING$MEASURE_STAGE_TIME = ModConfig.isClientEnvironment();

    @Unique
    private static final ThreadLocal<Boolean> CHUNKING$IN_WORKER = ThreadLocal.withInitial(() -> Boolean.FALSE);

    @Unique
    private static CompletableFuture<ChunkAccess> chunking$dispatchWorkerStage(
            ChunkPos pos,
            int statusRank,
            StageTimer.Stage stage,
            Supplier<CompletableFuture<ChunkAccess>> taskCall
    ) {
        StageTimer profiler = ChunkEngine.get().stageProfiler();
        profiler.enterRealWorldgenTask();
        Executor pool = ChunkEngine.get().workerPool().executor();
        boolean measure = stage != null && (CHUNKING$MEASURE_STAGE_TIME || StageTimer.PROFILING_ENABLED);
        final CompletableFuture<ChunkAccess> stageFuture;
        try {
            stageFuture = TaskQueue.submitFuture(pos.x(), pos.z(), statusRank, () -> {
                long t0 = measure ? System.nanoTime() : 0L;
                CHUNKING$IN_WORKER.set(Boolean.TRUE);
                CompletableFuture<ChunkAccess> inner;
                try {
                    inner = taskCall.get();
                } catch (Throwable t) {
                    CHUNKING$IN_WORKER.set(Boolean.FALSE);
                    if (measure) {
                        profiler.record(stage, System.nanoTime() - t0);
                    }
                    profiler.exitRealWorldgenTask();
                    CHUNKING$LOGGER.error("[Chunking] Worldgen stage {} (rank {}) failed at {}: ", stage, statusRank, pos, t);
                    throw t;
                }
                CHUNKING$IN_WORKER.set(Boolean.FALSE);
                if (inner == null) {
                    if (measure) {
                        profiler.record(stage, System.nanoTime() - t0);
                    }
                    profiler.exitRealWorldgenTask();
                    return CompletableFuture.completedFuture(null);
                }
                if (inner.isDone()) {
                    try {
                        ChunkAccess res = inner.join();
                        if (stage == StageTimer.Stage.CARVERS
                                && res instanceof net.minecraft.world.level.chunk.ProtoChunk
                                && res instanceof com.chunking.engine.chunk.access.ChunkAccessCleanup cleanup) {
                            cleanup.chunking$releaseNoiseChunk();
                        }
                        return inner;
                    } catch (Throwable t) {
                        CHUNKING$LOGGER.error("[Chunking] Worldgen stage {} (rank {}) failed at {}: ", stage, statusRank, pos, t);
                        throw t;
                    } finally {
                        if (measure) {
                            profiler.record(stage, System.nanoTime() - t0);
                        }
                        profiler.exitRealWorldgenTask();
                    }
                }
                return inner.whenComplete((res, err) -> {
                    if (err != null) {
                        CHUNKING$LOGGER.error("[Chunking] Worldgen stage {} (rank {}) failed at {}: ", stage, statusRank, pos, err);
                    } else if (stage == StageTimer.Stage.CARVERS
                            && res instanceof net.minecraft.world.level.chunk.ProtoChunk
                            && res instanceof com.chunking.engine.chunk.access.ChunkAccessCleanup cleanup) {
                        cleanup.chunking$releaseNoiseChunk();
                    }
                    if (measure) {
                        profiler.record(stage, System.nanoTime() - t0);
                    }
                    profiler.exitRealWorldgenTask();
                });
            }, pool);
        } catch (Throwable t) {
            profiler.exitRealWorldgenTask();
            throw t;
        }
        TaskQueue.captureStageFuture(stageFuture);
        return stageFuture;
    }

    @Inject(method = "generateStructureStarts", at = @At("HEAD"), cancellable = true)
    private static void chunking$parallelStructureStarts(
            WorldGenContext context,
            ChunkStep step,
            StaticCache2D<GenerationChunkHolder> cache,
            ChunkAccess chunk,
            CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir
    ) {
        if (!ModConfig.PARALLEL_STATUS_TASKS || CHUNKING$IN_WORKER.get()) {
            return;
        }
        cir.setReturnValue(chunking$dispatchWorkerStage(chunk.getPos(), 1, StageTimer.Stage.STRUCTURE_STARTS,
                () -> ChunkStatusTasks.generateStructureStarts(context, step, cache, chunk)));
    }

    @Inject(method = "generateStructureReferences", at = @At("HEAD"), cancellable = true)
    private static void chunking$parallelStructureReferences(
            WorldGenContext context,
            ChunkStep step,
            StaticCache2D<GenerationChunkHolder> cache,
            ChunkAccess chunk,
            CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir
    ) {
        if (!ModConfig.PARALLEL_STATUS_TASKS || CHUNKING$IN_WORKER.get()) {
            return;
        }
        cir.setReturnValue(chunking$dispatchWorkerStage(chunk.getPos(), 2, null,
                () -> ChunkStatusTasks.generateStructureReferences(context, step, cache, chunk)));
    }

    @Inject(method = "generateBiomes", at = @At("HEAD"), cancellable = true)
    private static void chunking$parallelBiomes(
            WorldGenContext context,
            ChunkStep step,
            StaticCache2D<GenerationChunkHolder> cache,
            ChunkAccess chunk,
            CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir
    ) {
        if (!ModConfig.PARALLEL_STATUS_TASKS || CHUNKING$IN_WORKER.get()) {
            return;
        }
        cir.setReturnValue(chunking$dispatchWorkerStage(chunk.getPos(), 3, StageTimer.Stage.BIOMES,
                () -> ChunkStatusTasks.generateBiomes(context, step, cache, chunk)));
    }

    @Inject(method = "generateNoise", at = @At("HEAD"), cancellable = true)
    private static void chunking$parallelNoise(
            WorldGenContext context,
            ChunkStep step,
            StaticCache2D<GenerationChunkHolder> cache,
            ChunkAccess chunk,
            CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir
    ) {
        if (!ModConfig.PARALLEL_STATUS_TASKS || CHUNKING$IN_WORKER.get()) {
            return;
        }
        cir.setReturnValue(chunking$dispatchWorkerStage(chunk.getPos(), 4, StageTimer.Stage.NOISE,
                () -> ChunkStatusTasks.generateNoise(context, step, cache, chunk)));
    }

    @Inject(method = "generateSurface", at = @At("HEAD"), cancellable = true)
    private static void chunking$parallelSurface(
            WorldGenContext context,
            ChunkStep step,
            StaticCache2D<GenerationChunkHolder> cache,
            ChunkAccess chunk,
            CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir
    ) {
        if (!ModConfig.PARALLEL_STATUS_TASKS || CHUNKING$IN_WORKER.get()) {
            return;
        }
        cir.setReturnValue(chunking$dispatchWorkerStage(chunk.getPos(), 5, StageTimer.Stage.SURFACE,
                () -> ChunkStatusTasks.generateSurface(context, step, cache, chunk)));
    }

    @Inject(method = "generateCarvers", at = @At("HEAD"), cancellable = true)
    private static void chunking$parallelCarvers(
            WorldGenContext context,
            ChunkStep step,
            StaticCache2D<GenerationChunkHolder> cache,
            ChunkAccess chunk,
            CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir
    ) {
        if (!ModConfig.PARALLEL_STATUS_TASKS || CHUNKING$IN_WORKER.get()) {
            return;
        }
        cir.setReturnValue(chunking$dispatchWorkerStage(chunk.getPos(), 6, StageTimer.Stage.CARVERS,
                () -> ChunkStatusTasks.generateCarvers(context, step, cache, chunk)));
    }

    @Inject(method = "generateFeatures", at = @At("HEAD"), cancellable = true)
    private static void chunking$parallelFeatures(
            WorldGenContext context,
            ChunkStep step,
            StaticCache2D<GenerationChunkHolder> cache,
            ChunkAccess chunk,
            CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir
    ) {
        if (!ModConfig.PARALLEL_STATUS_TASKS || CHUNKING$IN_WORKER.get()) {
            return;
        }
        StageTimer profiler = ChunkEngine.get().stageProfiler();
        profiler.enterRealWorldgenTask();
        ChunkPos pos = chunk.getPos();
        Executor pool = ChunkEngine.get().workerPool().executor();
        boolean measure = CHUNKING$MEASURE_STAGE_TIME || StageTimer.PROFILING_ENABLED;
        final CompletableFuture<ChunkAccess> stageFuture;
        try {
            stageFuture = ChunkEngine.get().featureLock().executeAsyncFuture(
                    pos.x(), pos.z(), Math.max(1, step.blockStateWriteRadius()), () -> {
                long t0 = measure ? System.nanoTime() : 0L;
                CHUNKING$IN_WORKER.set(Boolean.TRUE);
                CompletableFuture<ChunkAccess> inner;
                try {
                    inner = ChunkStatusTasks.generateFeatures(context, step, cache, chunk);
                } catch (Throwable t) {
                    CHUNKING$IN_WORKER.set(Boolean.FALSE);
                    if (measure) {
                        profiler.record(StageTimer.Stage.FEATURES, System.nanoTime() - t0);
                    }
                    profiler.exitRealWorldgenTask();
                    CHUNKING$LOGGER.error("[Chunking] Worldgen stage FEATURES failed at {}: ", pos, t);
                    throw t;
                }
                CHUNKING$IN_WORKER.set(Boolean.FALSE);
                if (inner == null) {
                    if (measure) {
                        profiler.record(StageTimer.Stage.FEATURES, System.nanoTime() - t0);
                    }
                    profiler.exitRealWorldgenTask();
                    return CompletableFuture.completedFuture(null);
                }
                if (inner.isDone()) {
                    try {
                        inner.join();
                        return inner;
                    } catch (Throwable t) {
                        CHUNKING$LOGGER.error("[Chunking] Worldgen stage FEATURES failed at {}: ", pos, t);
                        throw t;
                    } finally {
                        if (measure) {
                            profiler.record(StageTimer.Stage.FEATURES, System.nanoTime() - t0);
                        }
                        profiler.exitRealWorldgenTask();
                    }
                }
                return inner.whenComplete((res, err) -> {
                    if (err != null) {
                        CHUNKING$LOGGER.error("[Chunking] Worldgen stage FEATURES failed at {}: ", pos, err);
                    }
                    if (measure) {
                        profiler.record(StageTimer.Stage.FEATURES, System.nanoTime() - t0);
                    }
                    profiler.exitRealWorldgenTask();
                });
            }, pool);
        } catch (Throwable t) {
            profiler.exitRealWorldgenTask();
            throw t;
        }
        TaskQueue.captureStageFuture(stageFuture);
        cir.setReturnValue(stageFuture);
    }

    @Inject(method = "generateSpawn", at = @At("HEAD"), cancellable = true)
    private static void chunking$parallelSpawn(
            WorldGenContext context,
            ChunkStep step,
            StaticCache2D<GenerationChunkHolder> cache,
            ChunkAccess chunk,
            CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir
    ) {
        if (!ModConfig.PARALLEL_STATUS_TASKS || CHUNKING$IN_WORKER.get()) {
            return;
        }
        // Radius-0 spawn pass runs on workerPool; fall back to inline main-thread execution if a modded hook fails off-thread.
        cir.setReturnValue(chunking$dispatchWorkerStage(chunk.getPos(), 8, null, () -> {
            try {
                return ChunkStatusTasks.generateSpawn(context, step, cache, chunk);
            } catch (Throwable t) {
                CHUNKING$LOGGER.warn("[Chunking] generateSpawn failed on worker at {}, retrying on server executor: {}", chunk.getPos(), t.toString());
                return CompletableFuture.supplyAsync(() -> {
                    CHUNKING$IN_WORKER.set(Boolean.TRUE);
                    try {
                        return ChunkStatusTasks.generateSpawn(context, step, cache, chunk);
                    } finally {
                        CHUNKING$IN_WORKER.set(Boolean.FALSE);
                    }
                }, context.mainThreadExecutor()).thenCompose(f -> f);
            }
        }));
    }

    @WrapMethod(method = "initializeLight")
    private static CompletableFuture<ChunkAccess> chunking$fenceInitializeLight(
            WorldGenContext context,
            ChunkStep step,
            StaticCache2D<GenerationChunkHolder> cache,
            ChunkAccess chunk,
            Operation<CompletableFuture<ChunkAccess>> original
    ) {
        if (!ModConfig.PARALLEL_STATUS_TASKS) {
            return original.call(context, step, cache, chunk);
        }
        ChunkPos pos = chunk.getPos();
        if (com.chunking.engine.base.MixinPlugin.isScalableLuxLoaded()) {
            CompletableFuture<Void> fence = ChunkEngine.get().featureLock().whenCellFree(pos.x(), pos.z());
            CompletableFuture<ChunkAccess> res = fence.isDone()
                    ? chunking$initializeLightScalableLux(context, step, cache, chunk, original)
                    : fence.thenCompose(ignored ->
                            chunking$initializeLightScalableLux(context, step, cache, chunk, original));
            TaskQueue.captureStageFuture(res);
            return res;
        }
        CompletableFuture<ChunkAccess> res = ChunkEngine.get().featureLock().executeSingleCellAsyncFuture(
                pos.x(),
                pos.z(),
                () -> chunking$initializeLightChecked(context, step, cache, chunk, original)
        );
        TaskQueue.captureStageFuture(res);
        return res;
    }

    @Unique
    private static CompletableFuture<ChunkAccess> chunking$initializeLightScalableLux(
            WorldGenContext context,
            ChunkStep step,
            StaticCache2D<GenerationChunkHolder> cache,
            ChunkAccess chunk,
            Operation<CompletableFuture<ChunkAccess>> original
    ) {
        if (CHUNKING$IN_WORKER.get()) {
            return original.call(context, step, cache, chunk);
        }
        Executor pool = ChunkEngine.get().workerPool().executor();
        ChunkPos pos = chunk.getPos();
        return TaskQueue.submitFuture(pos.x(), pos.z(), 7, () -> {
            CHUNKING$IN_WORKER.set(Boolean.TRUE);
            try {
                return original.call(context, step, cache, chunk);
            } finally {
                CHUNKING$IN_WORKER.set(Boolean.FALSE);
            }
        }, pool);
    }

    @Unique
    private static CompletableFuture<ChunkAccess> chunking$initializeLightChecked(
            WorldGenContext context,
            ChunkStep step,
            StaticCache2D<GenerationChunkHolder> cache,
            ChunkAccess chunk,
            Operation<CompletableFuture<ChunkAccess>> original
    ) {
        Executor pool = ChunkEngine.get().workerPool().executor();
        boolean offload = !CHUNKING$IN_WORKER.get();
        ChunkPos pos = chunk.getPos();
        if (!(chunk instanceof ChunkAccessCleanup epochAccess)) {
            if (!offload) {
                return original.call(context, step, cache, chunk);
            }
            return TaskQueue.submitFuture(pos.x(), pos.z(), 7, () -> {
                CHUNKING$IN_WORKER.set(Boolean.TRUE);
                try {
                    return original.call(context, step, cache, chunk);
                } finally {
                    CHUNKING$IN_WORKER.set(Boolean.FALSE);
                }
            }, pool);
        }
        if (offload) {
            return TaskQueue.submitFuture(pos.x(), pos.z(), 7, () -> {
                int epochBefore = epochAccess.chunking$lightWriteEpoch();
                CompletableFuture<ChunkAccess> future;
                CHUNKING$IN_WORKER.set(Boolean.TRUE);
                try {
                    future = original.call(context, step, cache, chunk);
                } finally {
                    CHUNKING$IN_WORKER.set(Boolean.FALSE);
                }
                return future.thenApplyAsync(res -> {
                    // Re-scan sky light sources once if a concurrent modded write mutated this chunk during fillFrom.
                    if (epochAccess.chunking$lightWriteEpoch() != epochBefore) {
                        res.initializeLightSources();
                    }
                    return res;
                }, pool);
            }, pool);
        }
        int epochBefore = epochAccess.chunking$lightWriteEpoch();
        CompletableFuture<ChunkAccess> future = original.call(context, step, cache, chunk);
        return future.thenApply(res -> {
            // Re-scan sky light sources once if a concurrent modded write mutated this chunk during fillFrom.
            if (epochAccess.chunking$lightWriteEpoch() != epochBefore) {
                res.initializeLightSources();
            }
            return res;
        });
    }

    @WrapOperation(
            method = "full",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"
            )
    )
    private static CompletableFuture<ChunkAccess> chunking$paceFullPromotion(
            Supplier<ChunkAccess> promotionTask,
            Executor mainThreadExecutor,
            Operation<CompletableFuture<ChunkAccess>> original,
            @Local(argsOnly = true) WorldGenContext context,
            @Local(argsOnly = true) ChunkAccess chunk
    ) {
        ChunkPos pos = chunk.getPos();
        if (!LoadPacer.shouldPace(context.level(), pos.x(), pos.z())) {
            return original.call(promotionTask, mainThreadExecutor);
        }
        return LoadPacer.enqueue(
                context.level(), pos.x(), pos.z(), promotionTask, mainThreadExecutor);
    }
}
