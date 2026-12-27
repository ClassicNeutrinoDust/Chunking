package com.chunking.engine.scheduler;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.ChunkEngine;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

// 64-Bucket lock-free priority scheduler for parallel worldgen stages with full-bucket dynamic
// position/velocity/camera-frustum re-bucketing, stage-completion bias, and coordinated worker-slot
// sharing with AreaLock for 2-8+ workers.
public final class TaskQueue {
    private static final int BUCKET_COUNT = 64;
    private static final ThreadLocal<CompletableFuture<?>[]> CAPTURED_STAGE_FUTURE = ThreadLocal.withInitial(() -> new CompletableFuture<?>[1]);

    private static final class PaddedAtomicLong extends AtomicLong {
        @SuppressWarnings("unused")
        private long p1, p2, p3, p4, p5, p6, p7;

        PaddedAtomicLong(long initial) {
            super(initial);
        }
    }

    private static final class PaddedAtomicInteger extends AtomicInteger {
        @SuppressWarnings("unused")
        private long p1, p2, p3, p4, p5, p6, p7;
    }

    private static final class PaddedAtomicBoolean extends AtomicBoolean {
        @SuppressWarnings("unused")
        private long p1, p2, p3, p4, p5, p6, p7;

        PaddedAtomicBoolean(boolean initial) {
            super(initial);
        }
    }

    private static final class HeadlessTask<T> implements Runnable {
        final Supplier<T> work;
        final Supplier<CompletableFuture<T>> asyncWork;
        final CompletableFuture<T> future;
        final Executor pool;

        HeadlessTask(Supplier<T> work, CompletableFuture<T> future, Executor pool) {
            this.work = work;
            this.asyncWork = null;
            this.future = future;
            this.pool = pool;
        }

        HeadlessTask(Supplier<CompletableFuture<T>> asyncWork, CompletableFuture<T> future, Executor pool, boolean async) {
            this.work = null;
            this.asyncWork = asyncWork;
            this.future = future;
            this.pool = pool;
        }

        @Override
        public void run() {
            if (this.asyncWork != null) {
                CompletableFuture<T> inner = null;
                Throwable error = null;
                try {
                    inner = this.asyncWork.get();
                } catch (Throwable t) {
                    error = t;
                } finally {
                    IN_FLIGHT.decrementAndGet();
                    if (FrameGuard.get().hasActiveClientFrames()) {
                        WorkerPool.recordCurrentWorkerAllocation();
                    }
                }
                if (error != null) {
                    this.future.completeExceptionally(error);
                } else if (inner == null) {
                    this.future.complete(null);
                } else if (inner.isDone()) {
                    completeFromDone(inner, this.future);
                } else {
                    inner.whenComplete((res, err) -> {
                        if (err != null) {
                            this.future.completeExceptionally(err);
                        } else {
                            this.future.complete(res);
                        }
                    });
                }
                if (this.pool != null) {
                    if (NON_EMPTY_MASK.get() != 0L) {
                        pump(this.pool);
                    } else if (ChunkEngine.get().featureLock().activeDispatchedCount() < ModConfig.WORLDGEN_WORKERS) {
                        ChunkEngine.get().featureLock().pumpPending();
                    }
                }
                return;
            }
            T result = null;
            Throwable error = null;
            try {
                result = this.work.get();
            } catch (Throwable t) {
                error = t;
            } finally {
                IN_FLIGHT.decrementAndGet();
                if (FrameGuard.get().hasActiveClientFrames()) {
                    WorkerPool.recordCurrentWorkerAllocation();
                }
            }
            if (error != null) {
                this.future.completeExceptionally(error);
            } else {
                this.future.complete(result);
            }
            if (NON_EMPTY_MASK.get() != 0L && this.pool != null) {
                pump(this.pool);
            } else if (ChunkEngine.get().featureLock().activeDispatchedCount() < ModConfig.WORLDGEN_WORKERS) {
                ChunkEngine.get().featureLock().pumpPending();
            }
        }
    }

    private static final class PrioritizedTask<T> implements Runnable {
        final int chunkX;
        final int chunkZ;
        final int statusRank;
        final Supplier<T> work;
        final Supplier<CompletableFuture<T>> asyncWork;
        final CompletableFuture<T> future;
        Executor pool;

        PrioritizedTask(int chunkX, int chunkZ, int statusRank, Supplier<T> work, CompletableFuture<T> future) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.statusRank = statusRank;
            this.work = work;
            this.asyncWork = null;
            this.future = future;
        }

        PrioritizedTask(int chunkX, int chunkZ, int statusRank, Supplier<CompletableFuture<T>> asyncWork, CompletableFuture<T> future, boolean async) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.statusRank = statusRank;
            this.work = null;
            this.asyncWork = asyncWork;
            this.future = future;
        }

        @Override
        public void run() {
            Executor exec = this.pool;
            this.pool = null;
            if (this.asyncWork != null) {
                CompletableFuture<T> inner = null;
                Throwable error = null;
                try {
                    inner = this.asyncWork.get();
                } catch (Throwable t) {
                    error = t;
                } finally {
                    IN_FLIGHT.decrementAndGet();
                    if (FrameGuard.get().hasActiveClientFrames()) {
                        WorkerPool.recordCurrentWorkerAllocation();
                    }
                }
                if (error != null) {
                    this.future.completeExceptionally(error);
                } else if (inner == null) {
                    this.future.complete(null);
                } else if (inner.isDone()) {
                    completeFromDone(inner, this.future);
                } else {
                    inner.whenComplete((res, err) -> {
                        if (err != null) {
                            this.future.completeExceptionally(err);
                        } else {
                            this.future.complete(res);
                        }
                    });
                }
                if (exec != null) {
                    if (NON_EMPTY_MASK.get() != 0L) {
                        pump(exec);
                    } else if (ChunkEngine.get().featureLock().activeDispatchedCount() < ModConfig.WORLDGEN_WORKERS) {
                        ChunkEngine.get().featureLock().pumpPending();
                    }
                }
                return;
            }
            T result = null;
            Throwable error = null;
            try {
                result = this.work.get();
            } catch (Throwable t) {
                error = t;
            } finally {
                IN_FLIGHT.decrementAndGet();
                if (FrameGuard.get().hasActiveClientFrames()) {
                    WorkerPool.recordCurrentWorkerAllocation();
                }
            }
            if (error != null) {
                this.future.completeExceptionally(error);
            } else {
                this.future.complete(result);
            }
            if (exec != null) {
                if (NON_EMPTY_MASK.get() != 0L) {
                    pump(exec);
                } else if (ChunkEngine.get().featureLock().activeDispatchedCount() < ModConfig.WORLDGEN_WORKERS) {
                    ChunkEngine.get().featureLock().pumpPending();
                }
            }
        }
    }

    private static <T> void completeFromDone(CompletableFuture<T> inner, CompletableFuture<T> outer) {
        try {
            outer.complete(inner.join());
        } catch (java.util.concurrent.CompletionException ce) {
            outer.completeExceptionally(ce.getCause() != null ? ce.getCause() : ce);
        } catch (Throwable t) {
            outer.completeExceptionally(t);
        }
    }

    @SuppressWarnings("unchecked")
    private static final ConcurrentLinkedQueue<PrioritizedTask<?>>[] BUCKETS =
            new ConcurrentLinkedQueue[BUCKET_COUNT];
    private static final AtomicLong NON_EMPTY_MASK = new PaddedAtomicLong(0L);
    private static final AtomicInteger IN_FLIGHT = new PaddedAtomicInteger();
    private static final AtomicInteger QUEUED_COUNT = new PaddedAtomicInteger();
    private static final AtomicInteger PUMP_WIP = new PaddedAtomicInteger();
    private static final AtomicBoolean REBALANCING = new PaddedAtomicBoolean(false);
    private static volatile boolean urgentRebalancePending = false;

    // Single-owner scratch buffers guarded exclusively by REBALANCING CAS
    private static final ArrayList<PrioritizedTask<?>> REBALANCE_STAY = new ArrayList<>(64);
    private static final ArrayList<PrioritizedTask<?>> REBALANCE_MOVED = new ArrayList<>(128);
    private static int[] rebalanceMovedBuckets = new int[128];

    private static volatile int spawnAnchorX = Integer.MIN_VALUE;
    private static volatile int spawnAnchorZ = Integer.MIN_VALUE;
    private static volatile int lastRebalanceCx = Integer.MIN_VALUE;
    private static volatile int lastRebalanceCz = Integer.MIN_VALUE;
    private static volatile int lastRebalanceDirCode = Integer.MIN_VALUE;
    private static volatile long lastRebalanceNs = 0L;
    public static final long NO_URGENT_CHUNK = Long.MIN_VALUE;

    private static final Object URGENT_LOCK = new Object();
    private static final long[] URGENT_STACK = new long[16];
    private static int urgentStackTop = 0;
    private static final AtomicInteger URGENT_DEPTH = new PaddedAtomicInteger();
    private static final AtomicInteger MANAGED_BLOCK_WAITERS = new PaddedAtomicInteger();
    private static final AtomicLong PENDING_URGENT_PACKED = new PaddedAtomicLong(NO_URGENT_CHUNK);
    private static volatile long urgentChunkPacked = NO_URGENT_CHUNK;

    private static final ThreadLocal<int[]> RELEASE_REMOVED_COUNT = ThreadLocal.withInitial(() -> new int[2]);

    public static void beginReleaseCount() {
        int[] s = RELEASE_REMOVED_COUNT.get();
        s[0] = 0;
        s[1] = 1;
    }

    public static void addReleaseRemoved(int n) {
        int[] s = RELEASE_REMOVED_COUNT.get();
        if (s[1] != 0) {
            s[0] += n;
        }
    }

    public static int endReleaseCount() {
        int[] s = RELEASE_REMOVED_COUNT.get();
        int r = s[0];
        s[0] = 0;
        s[1] = 0;
        return r;
    }

    public static boolean hasUrgentChunk() {
        return URGENT_DEPTH.get() > 0 && urgentChunkPacked != NO_URGENT_CHUNK;
    }

    public static void enterManagedBlockWait() {
        MANAGED_BLOCK_WAITERS.incrementAndGet();
    }

    public static void exitManagedBlockWait() {
        MANAGED_BLOCK_WAITERS.updateAndGet(v -> v > 0 ? v - 1 : 0);
    }

    public static boolean isServerBlockedOnChunks() {
        return MANAGED_BLOCK_WAITERS.get() > 0;
    }

    public static long urgentChunkPacked() {
        return URGENT_DEPTH.get() > 0 ? urgentChunkPacked : NO_URGENT_CHUNK;
    }

    public static int urgentChunkX() {
        long p = urgentChunkPacked();
        return p == NO_URGENT_CHUNK ? Integer.MIN_VALUE : ChunkPos.getX(p);
    }

    public static int urgentChunkZ() {
        long p = urgentChunkPacked();
        return p == NO_URGENT_CHUNK ? Integer.MIN_VALUE : ChunkPos.getZ(p);
    }

    public static void recordSyncChunkCandidate(int cx, int cz) {
        PENDING_URGENT_PACKED.set(ChunkPos.pack(cx, cz));
    }

    public static void clearPendingSyncChunkCandidate() {
        PENDING_URGENT_PACKED.set(NO_URGENT_CHUNK);
    }

    public static boolean enterUrgentManagedBlock() {
        long packed = PENDING_URGENT_PACKED.getAndSet(NO_URGENT_CHUNK);
        if (packed == NO_URGENT_CHUNK) {
            return false;
        }
        synchronized (URGENT_LOCK) {
            if (urgentStackTop < URGENT_STACK.length) {
                URGENT_STACK[urgentStackTop] = packed;
            }
            urgentStackTop++;
            urgentChunkPacked = packed;
            URGENT_DEPTH.set(urgentStackTop);
        }
        try {
            if (QUEUED_COUNT.get() > 4) {
                triggerRebalance(true);
            }
            wakeIfQueued();
            ChunkEngine.get().workerPool().executor().execute(() -> ChunkEngine.get().featureLock().pumpPending());
            FrameGuard.get().wakeDispatchers();
        } catch (Throwable ignored) {
        }
        return true;
    }

    private static void triggerRebalance(boolean urgent) {
        if (!REBALANCING.compareAndSet(false, true)) {
            if (urgent) {
                urgentRebalancePending = true;
            }
            return;
        }
        try {
            ChunkEngine.get().workerPool().executor().execute(() -> {
                try {
                    rebalanceBuckets();
                } finally {
                    REBALANCING.set(false);
                    while (urgentRebalancePending && REBALANCING.compareAndSet(false, true)) {
                        urgentRebalancePending = false;
                        try {
                            rebalanceBuckets();
                        } finally {
                            REBALANCING.set(false);
                        }
                    }
                }
            });
        } catch (Throwable ignored) {
            REBALANCING.set(false);
        }
    }

    public static void exitUrgentManagedBlock() {
        synchronized (URGENT_LOCK) {
            if (urgentStackTop > 0) {
                urgentStackTop--;
            }
            if (urgentStackTop <= 0) {
                urgentStackTop = 0;
                URGENT_DEPTH.set(0);
                PENDING_URGENT_PACKED.set(NO_URGENT_CHUNK);
                urgentChunkPacked = NO_URGENT_CHUNK;
            } else {
                int idx = Math.min(urgentStackTop - 1, URGENT_STACK.length - 1);
                urgentChunkPacked = URGENT_STACK[idx];
                URGENT_DEPTH.set(urgentStackTop);
            }
        }
    }

    static {
        for (int i = 0; i < BUCKET_COUNT; i++) {
            BUCKETS[i] = new ConcurrentLinkedQueue<>();
        }
    }

    private TaskQueue() {}

    public static void resetSession() {
        spawnAnchorX = Integer.MIN_VALUE;
        spawnAnchorZ = Integer.MIN_VALUE;
        lastRebalanceCx = Integer.MIN_VALUE;
        lastRebalanceCz = Integer.MIN_VALUE;
        lastRebalanceDirCode = Integer.MIN_VALUE;
        lastRebalanceNs = 0L;
        synchronized (URGENT_LOCK) {
            urgentStackTop = 0;
            URGENT_DEPTH.set(0);
            MANAGED_BLOCK_WAITERS.set(0);
            PENDING_URGENT_PACKED.set(NO_URGENT_CHUNK);
            urgentChunkPacked = NO_URGENT_CHUNK;
            urgentRebalancePending = false;
        }
    }

    public static void captureStageFuture(CompletableFuture<?> future) {
        CAPTURED_STAGE_FUTURE.get()[0] = future;
    }

    public static CompletableFuture<?> pollCapturedStageFuture() {
        CompletableFuture<?>[] box = CAPTURED_STAGE_FUTURE.get();
        CompletableFuture<?> f = box[0];
        if (f != null) {
            box[0] = null;
        }
        return f;
    }

    public static boolean hasQueuedWork() {
        return NON_EMPTY_MASK.get() != 0L && QUEUED_COUNT.get() > 0;
    }

    public static int inFlightCount() {
        return IN_FLIGHT.get();
    }

    public static int reservedUpstreamWorkers(int workers) {
        if (workers <= 1) {
            return 0;
        }
        if (workers <= 7) {
            return 1;
        }
        if (workers <= 16) {
            return 2;
        }
        return Math.max(2, workers / 8);
    }

    private static void setBucketBit(int idx) {
        long bit = 1L << idx;
        while (true) {
            long cur = NON_EMPTY_MASK.get();
            long next = cur | bit;
            if (cur == next || NON_EMPTY_MASK.compareAndSet(cur, next)) {
                return;
            }
        }
    }

    private static void clearBucketBit(int idx) {
        long bit = 1L << idx;
        while (true) {
            long cur = NON_EMPTY_MASK.get();
            long next = cur & ~bit;
            if (cur == next || NON_EMPTY_MASK.compareAndSet(cur, next)) {
                return;
            }
        }
    }

    private static void decrementQueuedCount() {
        QUEUED_COUNT.getAndDecrement();
    }

    public static int computeBucket(int chunkX, int chunkZ, int statusRank) {
        return computeBucket(chunkX, chunkZ, statusRank, ChunkEngine.get().velocityTracker().getAnyActiveMotions());
    }

    private static int computeBucket(
            int chunkX,
            int chunkZ,
            int statusRank,
            MoveTracker.PlayerMotion[] motions
    ) {
        long up = urgentChunkPacked();
        boolean urgent = up != NO_URGENT_CHUNK;
        if (urgent) {
            int ux = ChunkPos.getX(up);
            int uz = ChunkPos.getZ(up);
            long cheb = Math.max(Math.abs((long) chunkX - (long) ux), Math.abs((long) chunkZ - (long) uz));
            if (cheb == 0L) {
                return 0;
            }
            if (cheb == 1L) {
                return 1;
            }
            if (cheb <= 3L) {
                return Math.min(5, 2 + Math.max(0, (7 - statusRank) / 2));
            }
            if (cheb <= 8L) {
                return Math.min(11, 6 + Math.max(0, (7 - statusRank) / 2));
            }
        }
        double bestEff = 63.0D;
        if (motions == null || motions.length == 0) {
            int ax = spawnAnchorX;
            int az = spawnAnchorZ;
            if (ax == Integer.MIN_VALUE || Math.abs((long) chunkX - ax) > 128L || Math.abs((long) chunkZ - az) > 128L) {
                spawnAnchorX = ax = chunkX;
                spawnAnchorZ = az = chunkZ;
            }
            long dx = (long) chunkX - (long) ax;
            long dz = (long) chunkZ - (long) az;
            bestEff = (int) Math.min(63L, Math.max(Math.abs(dx), Math.abs(dz)));
        } else {
            for (int i = 0; i < motions.length; i++) {
                MoveTracker.PlayerMotion m = motions[i];
                if (m == null) continue;
                int pcx = ((int) Math.floor(m.x)) >> 4;
                int pcz = ((int) Math.floor(m.z)) >> 4;
                long dx = (long) chunkX - (long) pcx;
                long dz = (long) chunkZ - (long) pcz;
                if (dx * dx + dz * dz > 16384L) continue;
                double eff = LookAhead.computeEffectiveDistance(
                        pcx, pcz, m.vx, m.vz, m.lookX, m.lookZ, chunkX, chunkZ);
                if (eff < bestEff) {
                    bestEff = eff;
                }
            }
        }
        int ringBucket = bestEff <= 24.0D
                ? Math.max(0, (int) Math.round(bestEff * 2.0D))
                : Math.min(55, 48 + (int) Math.round((bestEff - 24.0D) * 0.175D));
        int bucket = ringBucket + Math.max(0, 7 - statusRank);
        if (urgent) {
            return Math.min(BUCKET_COUNT - 1, Math.max(12, bucket + 12));
        }
        return Math.max(0, Math.min(BUCKET_COUNT - 1, bucket));
    }

    // Re-evaluates queued tasks off the server thread with a 400 ms / 2-chunk debounce.
    public static void onPlayerMotionsUpdated(MoveTracker.PlayerMotion[] motions) {
        if (motions == null || motions.length == 0 || NON_EMPTY_MASK.get() == 0L || QUEUED_COUNT.get() < 8) {
            return;
        }
        MoveTracker.PlayerMotion primary = motions[0];
        if (primary == null) {
            return;
        }
        long now = System.nanoTime();
        long debounceNs = primary.speedXZ >= 2.5D ? 200_000_000L : 400_000_000L;
        if (lastRebalanceCx != Integer.MIN_VALUE && (now - lastRebalanceNs) < debounceNs) {
            return;
        }
        int pcx = ((int) Math.floor(primary.x)) >> 4;
        int pcz = ((int) Math.floor(primary.z)) >> 4;
        int lookCode = (((int) Math.round(primary.lookX * 3.0D)) << 8) ^ ((int) Math.round(primary.lookZ * 3.0D) & 0xFF);
        int velCode = primary.speedXZ >= LookAhead.HIGH_SPEED_THRESHOLD
                ? ((((int) Math.round(primary.dirX * 4.0D)) << 4) ^ ((int) Math.round(primary.dirZ * 4.0D) & 0xF))
                : 0;
        int dirCode = (lookCode << 12) ^ velCode;
        if (pcx == lastRebalanceCx && pcz == lastRebalanceCz && dirCode == lastRebalanceDirCode) {
            return;
        }
        if (lastRebalanceCx != Integer.MIN_VALUE
                && dirCode == lastRebalanceDirCode
                && Math.abs(pcx - lastRebalanceCx) < 2
                && Math.abs(pcz - lastRebalanceCz) < 2) {
            return;
        }
        lastRebalanceCx = pcx;
        lastRebalanceCz = pcz;
        lastRebalanceDirCode = dirCode;
        lastRebalanceNs = now;

        triggerRebalance(false);
    }

    private static void rebalanceBuckets() {
        ArrayList<PrioritizedTask<?>> stayTasks = REBALANCE_STAY;
        ArrayList<PrioritizedTask<?>> movedTasks = REBALANCE_MOVED;
        int[] movedBuckets = rebalanceMovedBuckets;
        int movedCount = 0;
        long touchedMask = 0L;
        stayTasks.clear();
        movedTasks.clear();
        try {
            int perBucketBudget = Math.max(32, Math.min(512, QUEUED_COUNT.get() + 32));
            long maskSnap = NON_EMPTY_MASK.get();
            while (maskSnap != 0L) {
                int b = Long.numberOfTrailingZeros(maskSnap);
                maskSnap &= (maskSnap - 1L);
                ConcurrentLinkedQueue<PrioritizedTask<?>> q = BUCKETS[b];
                stayTasks.clear();
                for (int i = 0; i < perBucketBudget; i++) {
                    PrioritizedTask<?> task = q.poll();
                    if (task == null) {
                        break;
                    }
                    int target = computeBucket(task.chunkX, task.chunkZ, task.statusRank);
                    if (target == b) {
                        stayTasks.add(task);
                    } else {
                        if (movedCount == movedBuckets.length) {
                            movedBuckets = Arrays.copyOf(movedBuckets, movedBuckets.length << 1);
                            rebalanceMovedBuckets = movedBuckets;
                        }
                        movedTasks.add(task);
                        movedBuckets[movedCount++] = target;
                    }
                }
                if (!stayTasks.isEmpty()) {
                    for (int i = 0, n = stayTasks.size(); i < n; i++) {
                        q.offer(stayTasks.get(i));
                    }
                    stayTasks.clear();
                    setBucketBit(b);
                } else {
                    touchedMask |= (1L << b);
                }
            }
            for (int i = 0; i < movedCount; i++) {
                int target = movedBuckets[i];
                BUCKETS[target].offer(movedTasks.get(i));
                setBucketBit(target);
            }
            movedCount = 0;
            movedTasks.clear();
            while (touchedMask != 0L) {
                int b = Long.numberOfTrailingZeros(touchedMask);
                touchedMask &= (touchedMask - 1L);
                ConcurrentLinkedQueue<PrioritizedTask<?>> q = BUCKETS[b];
                if (q.isEmpty()) {
                    clearBucketBitIfEmpty(b, q);
                }
            }
        } finally {
            for (int i = 0, n = stayTasks.size(); i < n; i++) {
                PrioritizedTask<?> t = stayTasks.get(i);
                int target = Math.max(0, Math.min(BUCKET_COUNT - 1, computeBucket(t.chunkX, t.chunkZ, t.statusRank)));
                BUCKETS[target].offer(t);
                setBucketBit(target);
            }
            for (int i = 0; i < movedCount; i++) {
                int target = movedBuckets[i];
                BUCKETS[target].offer(movedTasks.get(i));
                setBucketBit(target);
            }
            stayTasks.clear();
            movedTasks.clear();
            if (rebalanceMovedBuckets.length > 4096) {
                rebalanceMovedBuckets = new int[256];
            }
            if (NON_EMPTY_MASK.get() != 0L) {
                pump(ChunkEngine.get().workerPool().executor());
            }
        }
    }

    private static void clearBucketBitIfEmpty(int idx, ConcurrentLinkedQueue<PrioritizedTask<?>> q) {
        clearBucketBit(idx);
        if (!q.isEmpty()) {
            setBucketBit(idx);
        }
    }

    public static <T> CompletableFuture<T> submit(
            int chunkX,
            int chunkZ,
            int statusRank,
            Supplier<T> work,
            Executor pool
    ) {
        MoveTracker.PlayerMotion[] motions =
                ChunkEngine.get().velocityTracker().getAnyActiveMotions();
        boolean headless = (motions == null || motions.length == 0);

        if (NON_EMPTY_MASK.get() == 0L) {
            int cap = effectiveUpstreamCap();
            int cur = IN_FLIGHT.get();
            if (cur < cap && IN_FLIGHT.compareAndSet(cur, cur + 1)) {
                return dispatchHeadless(work, pool);
            }
        }

        // Headless fallback bypasses computeBucket and spawnAnchorX/Z churn while keeping stage-completion bias.
        int bucket = (headless && !hasUrgentChunk())
                ? Math.max(0, Math.min(BUCKET_COUNT - 1, 7 - statusRank))
                : computeBucket(chunkX, chunkZ, statusRank, motions);
        CompletableFuture<T> future = new CompletableFuture<>();
        QUEUED_COUNT.incrementAndGet();
        BUCKETS[bucket].offer(new PrioritizedTask<>(chunkX, chunkZ, statusRank, work, future));
        setBucketBit(bucket);
        pump(pool);
        return future;
    }

    public static <T> CompletableFuture<T> submitFuture(
            int chunkX,
            int chunkZ,
            int statusRank,
            Supplier<CompletableFuture<T>> asyncWork,
            Executor pool
    ) {
        MoveTracker.PlayerMotion[] motions =
                ChunkEngine.get().velocityTracker().getAnyActiveMotions();
        boolean headless = (motions == null || motions.length == 0);

        if (NON_EMPTY_MASK.get() == 0L) {
            int cap = effectiveUpstreamCap();
            int cur = IN_FLIGHT.get();
            if (cur < cap && IN_FLIGHT.compareAndSet(cur, cur + 1)) {
                return dispatchHeadlessFuture(asyncWork, pool);
            }
        }

        int bucket = (headless && !hasUrgentChunk())
                ? Math.max(0, Math.min(BUCKET_COUNT - 1, 7 - statusRank))
                : computeBucket(chunkX, chunkZ, statusRank, motions);
        CompletableFuture<T> future = new CompletableFuture<>();
        QUEUED_COUNT.incrementAndGet();
        BUCKETS[bucket].offer(new PrioritizedTask<>(chunkX, chunkZ, statusRank, asyncWork, future, true));
        setBucketBit(bucket);
        pump(pool);
        return future;
    }

    private static <T> CompletableFuture<T> dispatchHeadless(Supplier<T> work, Executor pool) {
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            pool.execute(new HeadlessTask<>(work, future, pool));
        } catch (Throwable submitError) {
            IN_FLIGHT.decrementAndGet();
            future.completeExceptionally(submitError);
        }
        return future;
    }

    private static <T> CompletableFuture<T> dispatchHeadlessFuture(
            Supplier<CompletableFuture<T>> asyncWork,
            Executor pool
    ) {
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            pool.execute(new HeadlessTask<>(asyncWork, future, pool, true));
        } catch (Throwable submitError) {
            IN_FLIGHT.decrementAndGet();
            future.completeExceptionally(submitError);
        }
        return future;
    }

    public static void wakeIfQueued() {
        if (hasQueuedWork()) {
            pump(ChunkEngine.get().workerPool().executor());
        }
    }

    private static PrioritizedTask<?> pollHighestPriority() {
        while (true) {
            long mask = NON_EMPTY_MASK.get();
            if (mask == 0L) {
                return null;
            }
            int idx = Long.numberOfTrailingZeros(mask);
            ConcurrentLinkedQueue<PrioritizedTask<?>> q = BUCKETS[idx];
            PrioritizedTask<?> task = q.poll();
            if (task != null) {
                decrementQueuedCount();
                if (q.isEmpty()) {
                    clearBucketBitIfEmpty(idx, q);
                }
                return task;
            }
            clearBucketBitIfEmpty(idx, q);
        }
    }

    private static int effectiveUpstreamCap() {
        int workers = Math.max(1, ModConfig.WORLDGEN_WORKERS);
        if (hasUrgentChunk() || isServerBlockedOnChunks()) {
            return workers;
        }
        int activeFeatures = ChunkEngine.get().featureLock().activeDispatchedCount();
        FrameGuard gov = FrameGuard.get();
        int govCap = gov.inFlightCap(workers);
        if (activeFeatures == 0) {
            return govCap;
        }
        if (govCap < workers) {
            // Enforce a true combined concurrency ceiling during active client throttling.
            return Math.max(1, govCap - activeFeatures);
        }
        int reserved = Math.max(1, reservedUpstreamWorkers(workers));
        if (!gov.hasActiveClientFrames() && !TickBudget.hasOnlinePlayers()) {
            int headroom = Math.max(4, workers / 2);
            return Math.max(reserved, workers - activeFeatures + headroom);
        }
        int headroom = Math.max(2, reserved + 1);
        int cap = Math.max(reserved + 1, workers - activeFeatures + headroom);
        return gov.level() == FrameGuard.Level.SEVERE ? Math.min(govCap, cap) : Math.max(cap, govCap - activeFeatures);
    }

    public static void onFeatureReleased(Executor pool) {
        if (pool != null && hasQueuedWork()) {
            pump(pool);
        }
    }

    private static void pump(Executor pool) {
        // Race-free fast exit: enqueue sets NON_EMPTY_MASK before calling pump, and task
        // completion decrements IN_FLIGHT before reading NON_EMPTY_MASK.
        if (NON_EMPTY_MASK.get() == 0L || IN_FLIGHT.get() >= effectiveUpstreamCap()) {
            return;
        }
        if (PUMP_WIP.getAndIncrement() != 0) {
            return;
        }
        try {
            do {
                while (true) {
                    int cap = effectiveUpstreamCap();
                    int cur = IN_FLIGHT.get();
                    if (cur >= cap) {
                        break;
                    }
                    if (!IN_FLIGHT.compareAndSet(cur, cur + 1)) {
                        continue;
                    }
                    PrioritizedTask<?> next = pollHighestPriority();
                    if (next == null) {
                        IN_FLIGHT.decrementAndGet();
                        ChunkEngine.get().featureLock().pumpPending();
                        break;
                    }
                    dispatch(next, pool);
                }
            } while (PUMP_WIP.decrementAndGet() > 0);
        } catch (Throwable t) {
            PUMP_WIP.set(0);
            throw t;
        }
    }

    private static <T> void dispatch(PrioritizedTask<T> task, Executor pool) {
        task.pool = pool;
        try {
            pool.execute(task);
        } catch (Throwable submitError) {
            task.pool = null;
            IN_FLIGHT.decrementAndGet();
            task.future.completeExceptionally(submitError);
        }
    }
}
