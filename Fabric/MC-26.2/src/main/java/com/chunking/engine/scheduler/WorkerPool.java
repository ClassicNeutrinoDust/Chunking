package com.chunking.engine.scheduler;

import com.chunking.engine.base.config.ModConfig;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

// ForkJoinPool for parallel worldgen workers, prioritized below the server and render threads.
public final class WorkerPool implements AutoCloseable {
    private static final long[] EMPTY_THREAD_IDS = new long[0];

    public static int workerThreadPriority(boolean clientEnvironment) {
        if (clientEnvironment) {
            return com.chunking.engine.base.core.ThreadHints.clientWorkerJavaPriority();
        }
        return Thread.NORM_PRIORITY;
    }

    private static final class ChunkingForkJoinWorkerThread extends ForkJoinWorkerThread {
        final WorkerPool owner;
        final int slotIndex;
        final int poolParallelism;
        long lastAllocBytes = -1L;
        Object quartCache;

        ChunkingForkJoinWorkerThread(
                ForkJoinPool pool,
                WorkerPool owner,
                int index,
                int slotIndex,
                int poolParallelism
        ) {
            super(pool);
            this.owner = owner;
            this.slotIndex = slotIndex;
            this.poolParallelism = poolParallelism;
            setName("Chunking-Worker-" + index);
            setPriority(workerThreadPriority(ModConfig.isClientEnvironment()));
            setDaemon(true);
        }

        @Override
        protected void onStart() {
            super.onStart();
            owner.registerWorkerThread(threadId());
            this.lastAllocBytes = FrameGuard.currentThreadAllocatedBytes();
            com.chunking.engine.base.core.ThreadHints.applyWorkerCoreAffinity(this.slotIndex, this.poolParallelism);
        }

        @Override
        protected void onTermination(Throwable exception) {
            owner.unregisterWorkerThread(threadId());
            super.onTermination(exception);
        }
    }

    // Lock-free per-worker TLAB allocation delta sampler (zero Threads_lock contention).
    public static void recordCurrentWorkerAllocation() {
        if (!(Thread.currentThread() instanceof ChunkingForkJoinWorkerThread cwt)) {
            return;
        }
        long nowBytes = FrameGuard.currentThreadAllocatedBytes();
        if (nowBytes < 0L) {
            return;
        }
        long prev = cwt.lastAllocBytes;
        cwt.lastAllocBytes = nowBytes;
        if (prev >= 0L && nowBytes > prev) {
            FrameGuard.get().addWorkerAllocatedBytes(nowBytes - prev);
        }
    }

    public static Object getWorkerQuartCache() {
        return Thread.currentThread() instanceof ChunkingForkJoinWorkerThread cwt ? cwt.quartCache : null;
    }

    public static void setWorkerQuartCache(Object cache) {
        if (Thread.currentThread() instanceof ChunkingForkJoinWorkerThread cwt) {
            cwt.quartCache = cache;
        }
    }

    // Gates submittedTasks/completedTasks LongAdder accounting and task wrapping. Defaults to false so hot
    // dispatches submit raw Runnables with zero wrapper allocation.
    public static volatile boolean TRACK_STATS = false;

    private static final class TrackedTask implements Runnable {
        private final Runnable command;
        private final LongAdder completed;

        TrackedTask(Runnable command, LongAdder completed) {
            this.command = command;
            this.completed = completed;
        }

        @Override
        public void run() {
            try {
                this.command.run();
            } finally {
                this.completed.increment();
            }
        }
    }

    private volatile ForkJoinPool pool;
    private volatile int workers;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile int maxConcurrentDispatches;
    private final LongAdder submittedTasks = new LongAdder();
    private final LongAdder completedTasks = new LongAdder();
    private final AtomicInteger threadIds = new AtomicInteger(1);
    private final Set<Long> liveWorkerThreadIds = ConcurrentHashMap.newKeySet();
    private volatile long[] activeWorkerThreadIdsSnapshot = EMPTY_THREAD_IDS;

    private final Executor cachedExecutor = command -> {
        boolean track = TRACK_STATS;
        Runnable task = command;
        if (track) {
            this.submittedTasks.increment();
            task = new TrackedTask(command, this.completedTasks);
        }
        ForkJoinPool targetPool = this.pool;
        if (!this.closed.get() && (targetPool == null || targetPool.isShutdown())) {
            targetPool = this.pool;
        }
        if (this.closed.get() || targetPool == null || targetPool.isShutdown()) {
            task.run();
            return;
        }
        try {
            targetPool.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            ForkJoinPool retryPool = this.pool;
            if (!this.closed.get() && retryPool != null && retryPool != targetPool && !retryPool.isShutdown()) {
                try {
                    retryPool.execute(task);
                    return;
                } catch (java.util.concurrent.RejectedExecutionException ignored) {
                }
            }
            task.run();
        }
    };

    private final Executor cachedInlineExecutor = command -> {
        if (this.closed.get()
                || (Thread.currentThread() instanceof ChunkingForkJoinWorkerThread cwt && cwt.owner == this)) {
            command.run();
            return;
        }
        this.cachedExecutor.execute(command);
    };

    public WorkerPool() {
        this(ModConfig.WORLDGEN_WORKERS, ModConfig.MAX_CONCURRENT_DISPATCHES);
    }

    public WorkerPool(int parallelism, int maxConcurrentDispatches) {
        this.workers = Math.max(1, Math.min(256, parallelism));
        this.maxConcurrentDispatches = Math.max(this.workers * 3, maxConcurrentDispatches);
        this.pool = createPool(this.workers);
    }

    private ForkJoinPool createPool(int targetWorkers) {
        int threads = Math.max(1, Math.min(256, targetWorkers));
        AtomicInteger poolSlotCounter = new AtomicInteger(0);
        ForkJoinPool.ForkJoinWorkerThreadFactory factory = fjp -> {
            int slotIndex = Math.floorMod(poolSlotCounter.getAndIncrement(), threads);
            return new ChunkingForkJoinWorkerThread(
                    fjp, this, this.threadIds.getAndIncrement(), slotIndex, threads);
        };
        // Allow bounded compensation threads (up to +2..+8) so blocking modded worldgen/jigsaw
        // tasks can never starve and deadlock the pool, while still preventing runaway thread explosions.
        int maxPoolSize = Math.min(256, threads + Math.max(2, Math.min(8, threads / 2)));
        return new ForkJoinPool(
                threads,
                factory,
                null,
                true,
                threads,
                maxPoolSize,
                1,
                pool -> pool.getPoolSize() >= maxPoolSize,
                60L,
                TimeUnit.SECONDS
        );
    }

    public synchronized void setParallelism(int newParallelism) {
        int clamped = Math.max(1, Math.min(256, newParallelism));
        ModConfig.WORLDGEN_WORKERS = clamped;
        if (closed.get() || clamped == this.workers) {
            return;
        }
        ForkJoinPool previous = this.pool;
        this.workers = clamped;
        this.maxConcurrentDispatches = Math.max(clamped * 3, ModConfig.effectiveMaxConcurrentDispatches());
        this.pool = createPool(clamped);
        FrameGuard.get().updateMaxWorkers(clamped);
        if (previous != null) {
            previous.shutdown();
        }
    }

    public Executor executor() {
        return this.cachedExecutor;
    }

    // When already inside a stage task dispatched onto a ChunkingForkJoinWorkerThread, executes
    // createBiomes / fillFromNoise directly on that worker thread without allocating a second async task
    // or holding extra NoiseChunks in flight.
    public Executor inlineIfWorkerExecutor() {
        return this.cachedInlineExecutor;
    }

    public int parallelism() { return this.workers; }
    public int maxConcurrentDispatches() { return maxConcurrentDispatches; }
    public long submitted() { return submittedTasks.sum(); }
    public long completed() { return completedTasks.sum(); }
    public long queueDepth() { return pool.getQueuedSubmissionCount() + pool.getQueuedTaskCount(); }

    // Cached snapshot of currently live worker thread IDs (rebuilt only on thread start/exit).
    public long[] activeWorkerThreadIds() {
        return this.activeWorkerThreadIdsSnapshot;
    }

    private void registerWorkerThread(long id) {
        this.liveWorkerThreadIds.add(id);
        rebuildActiveWorkerIds();
    }

    private void unregisterWorkerThread(long id) {
        this.liveWorkerThreadIds.remove(id);
        rebuildActiveWorkerIds();
    }

    private synchronized void rebuildActiveWorkerIds() {
        int size = this.liveWorkerThreadIds.size();
        if (size == 0) {
            this.activeWorkerThreadIdsSnapshot = EMPTY_THREAD_IDS;
            return;
        }
        long[] ids = new long[size];
        int i = 0;
        for (Long id : this.liveWorkerThreadIds) {
            if (i == ids.length) {
                ids = java.util.Arrays.copyOf(ids, ids.length + 4);
            }
            ids[i++] = id;
        }
        this.activeWorkerThreadIdsSnapshot = (i == ids.length) ? ids : java.util.Arrays.copyOf(ids, i);
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            pool.shutdown();
        }
    }
}
