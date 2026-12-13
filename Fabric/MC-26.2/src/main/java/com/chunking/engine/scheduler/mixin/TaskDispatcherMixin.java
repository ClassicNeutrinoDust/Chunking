package com.chunking.engine.scheduler.mixin;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.scheduler.mixin.accessor.ChunkTaskDispatcherAccessor;
import com.chunking.engine.scheduler.FrameGuard;
import com.chunking.engine.scheduler.TaskQueue;
import com.chunking.engine.scheduler.TickBudget;
import com.chunking.engine.scheduler.access.TaskDispatcherAccess;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.server.level.ChunkTaskPriorityQueue;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.server.level.ThrottlingChunkTaskDispatcher;
import net.minecraft.util.thread.PriorityConsecutiveExecutor;
import net.minecraft.util.thread.StrictQueue;
import net.minecraft.util.thread.TaskScheduler;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

@Mixin(ChunkTaskDispatcher.class)
public abstract class TaskDispatcherMixin implements TaskDispatcherAccess {
    @Shadow
    @Final
    private PriorityConsecutiveExecutor dispatcher;

    @Shadow
    @Final
    private TaskScheduler<Runnable> executor;

    @Shadow
    protected boolean sleeping;

    @Unique
    private static final Logger CHUNKING$LOGGER = LoggerFactory.getLogger("Chunking");

    @Unique
    private static final int CHUNKING$ACTIVE_STRIPES = 16;

    @Unique
    private static final int CHUNKING$ACTIVE_STRIPE_MASK = CHUNKING$ACTIVE_STRIPES - 1;

    @Unique
    private AtomicInteger chunking$inFlightBatches;

    @Unique
    private AtomicBoolean chunking$pumpScheduled;

    @Unique
    private StrictQueue.RunnableWithPriority chunking$pumpTask;

    @Unique
    private it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap[] chunking$activeMaps;

    @Unique
    private Object[] chunking$activeLocks;

    @Unique
    private volatile boolean chunking$closed;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void chunking$initState(CallbackInfo ci) {
        this.chunking$inFlightBatches = new AtomicInteger();
        this.chunking$pumpScheduled = new AtomicBoolean();
        this.chunking$pumpTask = new StrictQueue.RunnableWithPriority(2, () -> {
            this.chunking$pumpScheduled.set(false);
            chunking$pumpQueueBatches();
        });
        it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap[] maps =
                new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap[CHUNKING$ACTIVE_STRIPES];
        Object[] locks = new Object[CHUNKING$ACTIVE_STRIPES];
        for (int i = 0; i < CHUNKING$ACTIVE_STRIPES; i++) {
            maps[i] = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap(16);
            locks[i] = new Object();
        }
        this.chunking$activeMaps = maps;
        this.chunking$activeLocks = locks;
    }

    @Unique
    private static int chunking$stripeIndex(long chunkPos) {
        long h = chunkPos ^ (chunkPos >>> 32);
        h ^= (h >>> 16);
        return ((int) h) & CHUNKING$ACTIVE_STRIPE_MASK;
    }

    // Only ChunkMap's worldgenDispatcher should pump parallel batches; light and ticket throttler stay serial.
    @Unique
    private boolean chunking$isExcludedDispatcher() {
        return (Object) this instanceof ThrottlingChunkTaskDispatcher
                || this.executor instanceof ThreadedLevelLightEngine
                || "light".equals(this.executor.name());
    }

    @Unique
    private static int chunking$effectiveMaxInFlight() {
        int workers = Math.max(1, ModConfig.WORLDGEN_WORKERS);
        FrameGuard gov = FrameGuard.get();
        if (gov.hasActiveClientFrames() || ModConfig.isClientEnvironment()) {
            if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
                if (gov.isServerTickPressured()) {
                    return Math.max(4, Math.min(12, workers * 2));
                }
                return Math.max(6, Math.min(16, workers * 2 + 2));
            }
            if (gov.isServerTickPressured()) {
                return Math.max(8, Math.min(64, workers * 4));
            }
            return Math.max(16, Math.min(128, workers * 8));
        }
        if (TickBudget.hasOnlinePlayers()) {
            if (gov.level() == FrameGuard.Level.SEVERE || TickBudget.lastRecordedTickMs() > 35.0D) {
                return Math.max(4, workers * 2);
            }
            if (gov.isServerTickPressured()) {
                return Math.max(6, workers * 4);
            }
        }
        if (workers <= 2) {
            return workers * 8 + 4;
        }
        return Math.min(2048, workers * 20);
    }

    @Override
    public boolean chunking$isPosActive(long chunkPos) {
        Object[] locks = this.chunking$activeLocks;
        it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap[] maps = this.chunking$activeMaps;
        if (locks == null || maps == null) {
            return false;
        }
        int stripe = chunking$stripeIndex(chunkPos);
        synchronized (locks[stripe]) {
            return maps[stripe].containsKey(chunkPos);
        }
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void chunking$onClose(CallbackInfo ci) {
        this.chunking$closed = true;
    }

    // Skip onLevelChange if this chunk has no queued work here (most chunks during a border crossing).
    @Inject(method = "onLevelChange", at = @At("HEAD"), cancellable = true)
    private void chunking$shortCircuitInactiveLevelChange(
            ChunkPos pos,
            IntSupplier oldLevel,
            int newLevel,
            IntConsumer setQueueLevel,
            CallbackInfo ci
    ) {
        int prev = oldLevel.getAsInt();
        if (prev == newLevel) {
            ci.cancel();
            return;
        }
        long packed = pos.pack();
        int stripe = chunking$stripeIndex(packed);
        boolean active;
        synchronized (this.chunking$activeLocks[stripe]) {
            active = this.chunking$activeMaps[stripe].containsKey(packed);
        }
        if (!active) {
            setQueueLevel.accept(newLevel);
            ci.cancel();
        }
    }

    @Inject(method = "popTasks", at = @At("RETURN"))
    private void chunking$untrackPoppedChunkPos(CallbackInfoReturnable<ChunkTaskPriorityQueue.TasksForChunk> cir) {
        ChunkTaskPriorityQueue.TasksForChunk popped = cir.getReturnValue();
        if (popped != null) {
            long packed = popped.chunkPos();
            int removed = popped.tasks().size();
            int stripe = chunking$stripeIndex(packed);
            synchronized (this.chunking$activeLocks[stripe]) {
                it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap map = this.chunking$activeMaps[stripe];
                int cur = map.get(packed);
                if (cur <= removed) {
                    map.remove(packed);
                } else {
                    map.put(packed, cur - removed);
                }
            }
        }
    }

    @Inject(method = "pollTask", at = @At("HEAD"), cancellable = true)
    private void chunking$parallelPollTask(CallbackInfo ci) {
        if (this.chunking$closed || chunking$isExcludedDispatcher()) {
            return;
        }
        ci.cancel();
        chunking$pumpQueueBatches();
    }

    @Inject(method = "submit", at = @At("HEAD"))
    private void chunking$trackSubmittedChunkPos(Runnable runnable, long pos, IntSupplier level, CallbackInfo ci) {
        int stripe = chunking$stripeIndex(pos);
        synchronized (this.chunking$activeLocks[stripe]) {
            this.chunking$activeMaps[stripe].addTo(pos, 1);
        }
    }

    @Inject(method = "submit", at = @At("TAIL"))
    private void chunking$onSubmitWakeParallelPump(Runnable runnable, long pos, IntSupplier level, CallbackInfo ci) {
        if (this.chunking$closed || chunking$isExcludedDispatcher()) {
            return;
        }
        if (this.chunking$inFlightBatches.get() < chunking$effectiveMaxInFlight()) {
            chunking$schedulePump();
        }
    }

    @Inject(method = "release", at = @At("TAIL"))
    private void chunking$onReleaseWakeParallelPump(long pos, Runnable postRelease, boolean clearQueue, CallbackInfo ci) {
        if (clearQueue) {
            if (this.chunking$closed) {
                int stripe = chunking$stripeIndex(pos);
                synchronized (this.chunking$activeLocks[stripe]) {
                    this.chunking$activeMaps[stripe].remove(pos);
                }
            } else {
                // Schedule removal at priority 0 so any earlier async onLevelChange for pos finishes first.
                this.dispatcher.schedule(new StrictQueue.RunnableWithPriority(0, () -> {
                    int stripe = chunking$stripeIndex(pos);
                    synchronized (this.chunking$activeLocks[stripe]) {
                        this.chunking$activeMaps[stripe].remove(pos);
                    }
                }));
            }
        }
        if (this.chunking$closed || chunking$isExcludedDispatcher()) {
            return;
        }
        if (this.chunking$inFlightBatches.get() < chunking$effectiveMaxInFlight()) {
            chunking$schedulePump();
        }
    }

    @Unique
    private void chunking$schedulePump() {
        if (this.chunking$closed || !this.chunking$pumpScheduled.compareAndSet(false, true)) {
            return;
        }
        this.dispatcher.schedule(this.chunking$pumpTask);
    }

    @Unique
    private void chunking$pumpQueueBatches() {
        if (this.chunking$closed) {
            return;
        }
        ChunkTaskDispatcherAccessor access = (ChunkTaskDispatcherAccessor) this;
        int limit = chunking$effectiveMaxInFlight();
        AtomicInteger inFlight = this.chunking$inFlightBatches;

        try {
            while (inFlight.get() < limit) {
                ChunkTaskPriorityQueue.TasksForChunk batch = access.chunking$invokePopTasks();
                if (batch == null) {
                    return;
                }
                inFlight.incrementAndGet();
                chunking$dispatchBatch(batch);
            }
            if (inFlight.get() < limit && access.chunking$getQueue().hasWork()) {
                chunking$schedulePump();
            }
        } finally {
            this.sleeping = true;
        }
    }

    @Unique
    private void chunking$finishBatch(AtomicInteger inFlight) {
        inFlight.decrementAndGet();
        chunking$schedulePump();
    }

    @Unique
    private void chunking$dispatchBatch(ChunkTaskPriorityQueue.TasksForChunk batch) {
        List<Runnable> tasks = batch.tasks();
        AtomicInteger inFlight = this.chunking$inFlightBatches;
        int n = tasks.size();
        if (n == 0) {
            chunking$finishBatch(inFlight);
            return;
        }
        if (n == 1) {
            Runnable runnable = tasks.get(0);
            try {
                this.executor.schedule(() -> chunking$runSingleBatchTask(runnable, inFlight));
            } catch (Throwable t) {
                inFlight.decrementAndGet();
                throw t;
            }
            return;
        }
        chunking$scheduleBatchStep(tasks, 0, inFlight);
    }

    @Unique
    private void chunking$scheduleBatchStep(List<Runnable> tasks, int index, AtomicInteger inFlight) {
        if (index >= tasks.size()) {
            chunking$finishBatch(inFlight);
            return;
        }
        Runnable runnable = tasks.get(index);
        try {
            this.executor.schedule(() -> chunking$runMultiBatchTask(runnable, tasks, index + 1, inFlight));
        } catch (Throwable t) {
            inFlight.decrementAndGet();
            throw t;
        }
    }

    @Unique
    private void chunking$runSingleBatchTask(Runnable runnable, AtomicInteger inFlight) {
        CompletableFuture<?> capturedStage = null;
        try {
            TaskQueue.pollCapturedStageFuture();
            runnable.run();
        } catch (Throwable t) {
            chunking$logBatchFailure(t);
            throw t;
        } finally {
            capturedStage = TaskQueue.pollCapturedStageFuture();
            if (capturedStage != null && !capturedStage.isDone()) {
                capturedStage.whenComplete((res, err) -> chunking$finishBatch(inFlight));
            } else {
                chunking$finishBatch(inFlight);
            }
        }
    }

    @Unique
    private void chunking$runMultiBatchTask(
            Runnable runnable,
            List<Runnable> tasks,
            int nextIndex,
            AtomicInteger inFlight
    ) {
        CompletableFuture<?> capturedStage = null;
        try {
            TaskQueue.pollCapturedStageFuture();
            runnable.run();
        } catch (Throwable t) {
            chunking$logBatchFailure(t);
            throw t;
        } finally {
            capturedStage = TaskQueue.pollCapturedStageFuture();
            if (capturedStage != null && !capturedStage.isDone()) {
                capturedStage.whenComplete((res, err) -> chunking$scheduleBatchStep(tasks, nextIndex, inFlight));
            } else {
                chunking$scheduleBatchStep(tasks, nextIndex, inFlight);
            }
        }
    }

    @Unique
    private void chunking$logBatchFailure(Throwable t) {
        CHUNKING$LOGGER.error("[Chunking] Task batch execution failed on {}", this.executor.name(), t);
        if (t instanceof net.minecraft.ReportedException re) {
            CHUNKING$LOGGER.error("[Chunking] Detailed CrashReport:\n{}",
                    re.getReport().getFriendlyReport(net.minecraft.ReportType.CRASH));
        }
    }
}
