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
                        ChunkAccess res = inner.join();
                        chunking$filterTrappedFluidPostProcessing(res);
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
                    } else {
                        chunking$filterTrappedFluidPostProcessing(res);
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

    @Unique
    private static void chunking$filterTrappedFluidPostProcessing(ChunkAccess chunk) {
        if (chunk == null) {
            return;
        }
        it.unimi.dsi.fastutil.shorts.ShortList[] post = chunk.getPostProcessing();
        net.minecraft.world.level.chunk.LevelChunkSection[] sections = chunk.getSections();
        if (post == null || sections == null) {
            return;
        }
        int secCount = sections.length;
        int minY = chunk.getMinY();
        int maxY = chunk.getMaxY();
        for (int s = 0; s < post.length && s < secCount; s++) {
            it.unimi.dsi.fastutil.shorts.ShortList list = post[s];
            if (list == null || list.isEmpty()) {
                continue;
            }
            net.minecraft.world.level.chunk.LevelChunkSection sec = sections[s];
            if (sec == null) {
                continue;
            }
            int writeIdx = 0;
            int n = list.size();
            for (int i = 0; i < n; i++) {
                short packed = list.getShort(i);
                int lx = packed & 15;
                int ly = (packed >>> 4) & 15;
                int lz = (packed >>> 8) & 15;
                int by = ((chunk.getMinSectionY() + s) << 4) + ly;
                boolean drop = false;
                if (lx >= 1 && lx <= 14 && lz >= 1 && lz <= 14 && by > minY && by < maxY) {
                    net.minecraft.world.level.block.state.BlockState st = sec.getBlockState(lx, ly, lz);
                    if (st.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock) {
                        net.minecraft.world.level.material.FluidState fs = st.getFluidState();
                        if (fs.isSource()) {
                            net.minecraft.world.level.material.Fluid fluidType = fs.getType();
                            int belowSecIdx = ly > 0 ? s : s - 1;
                            int belowLy = ly > 0 ? ly - 1 : 15;
                            net.minecraft.world.level.block.state.BlockState below =
                                    sections[belowSecIdx].getBlockState(lx, belowLy, lz);
                            if (chunking$isSealedBelow(below, fluidType)
                                    && chunking$isSealedSide(sec.getBlockState(lx - 1, ly, lz), fluidType)
                                    && chunking$isSealedSide(sec.getBlockState(lx + 1, ly, lz), fluidType)
                                    && chunking$isSealedSide(sec.getBlockState(lx, ly, lz - 1), fluidType)
                                    && chunking$isSealedSide(sec.getBlockState(lx, ly, lz + 1), fluidType)) {
                                drop = true;
                            }
                        }
                    }
                }
                if (!drop) {
                    if (writeIdx != i) {
                        list.set(writeIdx, packed);
                    }
                    writeIdx++;
                }
            }
            if (writeIdx < n) {
                list.size(writeIdx);
            }
        }
    }

    @Unique
    private static boolean chunking$isSealedBelow(
            net.minecraft.world.level.block.state.BlockState below,
            net.minecraft.world.level.material.Fluid fluidType
    ) {
        if (below.isAir()
                || below.is(net.minecraft.world.level.block.Blocks.MAGMA_BLOCK)
                || below.is(net.minecraft.world.level.block.Blocks.SOUL_SAND)) {
            return false;
        }
        net.minecraft.world.level.material.FluidState nfs = below.getFluidState();
        if (!nfs.isEmpty()) {
            return nfs.getType() == fluidType;
        }
        return !below.canBeReplaced();
    }

    @Unique
    private static boolean chunking$isSealedSide(
            net.minecraft.world.level.block.state.BlockState side,
            net.minecraft.world.level.material.Fluid fluidType
    ) {
        if (side.isAir()) {
            return false;
        }
        net.minecraft.world.level.material.FluidState nfs = side.getFluidState();
        if (!nfs.isEmpty()) {
            return nfs.getType() == fluidType;
        }
        return !side.canBeReplaced();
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
        // retry on server thread if modded hook fails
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
                    // re-scan sky light if dirtied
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
            // re-scan sky light if dirtied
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
