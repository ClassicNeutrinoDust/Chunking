package com.chunking.engine.tests;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.ChunkEngine;
import com.chunking.engine.base.core.StageTimer;
import com.chunking.engine.scheduler.AreaLock;
import com.chunking.engine.scheduler.FrameGuard;
import com.chunking.engine.scheduler.FrameGuardProbe;
import com.chunking.engine.scheduler.MoveTracker;
import com.chunking.engine.scheduler.TaskQueue;
import com.chunking.engine.scheduler.WorkerPool;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static com.chunking.engine.tests.TestAssertions.assertTrue;

/**
 * 16-thread stress and correctness verification for core concurrent scheduler and telemetry classes.
 * Asserts zero deadlocks, zero lost tasks, exact counts, and mutual exclusion without relying on CPU speed.
 */
public final class ScalingConcurrencyTests {
    private static final int THREADS = 16;
    private static final long TIMEOUT_SECONDS = 30L;

    private ScalingConcurrencyTests() {}

    public static void runAll() throws Exception {
        testAreaLock16ThreadsOverlappingAndDisjoint();
        testTaskQueue16ThreadsHeadlessAndLiveMotion();
        testWorkerPool16ThreadsAndDynamicResize();
        testStageTimer16ThreadsConcurrentRecord();
        testFrameGuard16ThreadsConcurrentLifecycle();
        System.out.println("[PASS] 21. Scaling Concurrency (16T): AreaLock(r=1,r=2) + TaskQueue + WorkerPool + StageTimer + FrameGuard=OK");
    }

    private static void testAreaLock16ThreadsOverlappingAndDisjoint() throws Exception {
        int savedWorkers = ModConfig.WORLDGEN_WORKERS;
        ModConfig.WORLDGEN_WORKERS = THREADS;
        ExecutorService exec = Executors.newFixedThreadPool(THREADS);
        try {
            runAreaLockStress(exec, 1, 16, 20);
            runAreaLockStress(exec, 2, 16, 16);
        } finally {
            exec.shutdownNow();
            exec.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            ModConfig.WORLDGEN_WORKERS = savedWorkers;
        }
    }

    private static void runAreaLockStress(
            ExecutorService exec,
            int writeRadius,
            int submitterThreads,
            int tasksPerThread
    ) throws Exception {
        AreaLock lock = new AreaLock();
        ConcurrentHashMap<Long, Boolean> activeCells = new ConcurrentHashMap<>();
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger overlaps = new AtomicInteger();
        AtomicReference<Throwable> firstError = new AtomicReference<>();

        int totalTasks = submitterThreads * tasksPerThread;
        List<CompletableFuture<Integer>> allFutures = new ArrayList<>(totalTasks);
        Object futuresLock = new Object();

        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch submitDone = new CountDownLatch(submitterThreads);

        ExecutorService submitters = Executors.newFixedThreadPool(submitterThreads);
        try {
            for (int t = 0; t < submitterThreads; t++) {
                final int tid = t;
                submitters.submit(() -> {
                    try {
                        startGate.await();
                        for (int i = 0; i < tasksPerThread; i++) {
                            // First half hammers a tight overlapping cluster; second half hits disjoint regions.
                            final int cx;
                            final int cz;
                            if ((i & 1) == 0) {
                                cx = (tid + i) % 4;
                                cz = (tid / 4 + i) % 4;
                            } else {
                                int stride = (writeRadius * 2) + 2;
                                cx = tid * stride + (i % 2) * stride * submitterThreads;
                                cz = i * stride;
                            }
                            final int r = writeRadius;
                            CompletableFuture<Integer> f = lock.executeAsync(cx, cz, r, () -> {
                                List<Long> acquired = new ArrayList<>((2 * r + 1) * (2 * r + 1));
                                try {
                                    for (int x = cx - r; x <= cx + r; x++) {
                                        for (int z = cz - r; z <= cz + r; z++) {
                                            long key = (((long) x) << 32) | (z & 0xFFFFFFFFL);
                                            if (activeCells.putIfAbsent(key, Boolean.TRUE) != null) {
                                                overlaps.incrementAndGet();
                                            }
                                            acquired.add(key);
                                        }
                                    }
                                    Thread.onSpinWait();
                                } finally {
                                    for (Long key : acquired) {
                                        activeCells.remove(key);
                                    }
                                }
                                return completed.incrementAndGet();
                            }, exec);
                            synchronized (futuresLock) {
                                allFutures.add(f);
                            }
                        }
                    } catch (Throwable err) {
                        firstError.compareAndSet(null, err);
                    } finally {
                        submitDone.countDown();
                    }
                });
            }

            startGate.countDown();
            assertTrue(submitDone.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "AreaLock r=" + writeRadius + " submitters timed out");
            assertTrue(firstError.get() == null,
                    "AreaLock r=" + writeRadius + " submit error: " + firstError.get());

            CompletableFuture<Void> joined;
            synchronized (futuresLock) {
                assertTrue(allFutures.size() == totalTasks,
                        "AreaLock r=" + writeRadius + " expected " + totalTasks + " futures, got " + allFutures.size());
                joined = CompletableFuture.allOf(allFutures.toArray(new CompletableFuture[0]));
            }
            joined.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

            assertTrue(completed.get() == totalTasks,
                    "AreaLock r=" + writeRadius + " lost tasks: " + completed.get() + " != " + totalTasks);
            assertTrue(overlaps.get() == 0,
                    "AreaLock r=" + writeRadius + " mutual exclusion violated: " + overlaps.get() + " overlaps");
            assertTrue(activeCells.isEmpty(),
                    "AreaLock r=" + writeRadius + " leaked active cells");
        } finally {
            submitters.shutdownNow();
            submitters.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
    }

    private static void testTaskQueue16ThreadsHeadlessAndLiveMotion() throws Exception {
        int savedWorkers = ModConfig.WORLDGEN_WORKERS;
        ModConfig.WORLDGEN_WORKERS = THREADS;
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        ExecutorService submitters = Executors.newFixedThreadPool(THREADS);
        MoveTracker tracker = ChunkEngine.get().velocityTracker();
        try {
            // Phase 1: Headless fast-path (no active player motions).
            tracker.updateDimension("chunking_test_dim", MoveTracker.EMPTY_MOTIONS);
            TaskQueue.resetSession();
            runTaskQueueStress(submitters, pool, 64, false);

            // Phase 2: Live-motion bucketed priority path + concurrent motion updates.
            MoveTracker.PlayerMotion motion = new MoveTracker.PlayerMotion(
                    0.0D, 64.0D, 0.0D, 2.5D, 0.0D, 0.5D, 1.0D, 0.0D, 1L
            );
            tracker.updateDimension("chunking_test_dim", new MoveTracker.PlayerMotion[]{motion});
            TaskQueue.resetSession();
            runTaskQueueStress(submitters, pool, 64, true);
        } finally {
            tracker.updateDimension("chunking_test_dim", MoveTracker.EMPTY_MOTIONS);
            TaskQueue.resetSession();
            submitters.shutdownNow();
            submitters.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            pool.shutdownNow();
            pool.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            ModConfig.WORLDGEN_WORKERS = savedWorkers;
        }
    }

    private static void runTaskQueueStress(
            ExecutorService submitters,
            ExecutorService pool,
            int tasksPerThread,
            boolean liveMotion
    ) throws Exception {
        int totalTasks = THREADS * tasksPerThread;
        AtomicInteger executed = new AtomicInteger();
        AtomicLong checksum = new AtomicLong();
        AtomicReference<Throwable> firstError = new AtomicReference<>();
        List<CompletableFuture<Integer>> futures = new ArrayList<>(totalTasks);
        Object futuresLock = new Object();

        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch submitDone = new CountDownLatch(THREADS);

        for (int t = 0; t < THREADS; t++) {
            final int tid = t;
            submitters.submit(() -> {
                try {
                    startGate.await();
                    for (int i = 0; i < tasksPerThread; i++) {
                        int cx = tid - 8 + (i % 9);
                        int cz = i - 32;
                        int statusRank = i & 7;
                        final int value = tid * 1000 + i + 1;
                        if (liveMotion && (i % 16 == 0)) {
                            MoveTracker.PlayerMotion m = new MoveTracker.PlayerMotion(
                                    cx * 16.0D, 64.0D, cz * 16.0D, 3.0D, 0.0D, 0.2D, 1.0D, 0.0D, i
                            );
                            TaskQueue.onPlayerMotionsUpdated(new MoveTracker.PlayerMotion[]{m});
                        }
                        CompletableFuture<Integer> f = TaskQueue.submit(cx, cz, statusRank, () -> {
                            executed.incrementAndGet();
                            checksum.addAndGet(value);
                            return value;
                        }, pool);
                        synchronized (futuresLock) {
                            futures.add(f);
                        }
                    }
                } catch (Throwable err) {
                    firstError.compareAndSet(null, err);
                } finally {
                    submitDone.countDown();
                }
            });
        }

        startGate.countDown();
        assertTrue(submitDone.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "TaskQueue submitters timed out (liveMotion=" + liveMotion + ")");
        assertTrue(firstError.get() == null,
                "TaskQueue submit error (liveMotion=" + liveMotion + "): " + firstError.get());

        long expectedSum = 0L;
        for (int t = 0; t < THREADS; t++) {
            for (int i = 0; i < tasksPerThread; i++) {
                expectedSum += t * 1000L + i + 1L;
            }
        }

        CompletableFuture<Void> joined;
        synchronized (futuresLock) {
            assertTrue(futures.size() == totalTasks,
                    "TaskQueue expected " + totalTasks + " futures, got " + futures.size());
            joined = CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
        }
        joined.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertTrue(executed.get() == totalTasks,
                "TaskQueue lost tasks (liveMotion=" + liveMotion + "): " + executed.get() + " != " + totalTasks);
        assertTrue(checksum.get() == expectedSum,
                "TaskQueue checksum mismatch (liveMotion=" + liveMotion + "): " + checksum.get() + " != " + expectedSum);
        assertTrue(TaskQueue.inFlightCount() == 0,
                "TaskQueue inFlightCount should return to 0, got " + TaskQueue.inFlightCount());
    }

    private static void testWorkerPool16ThreadsAndDynamicResize() throws Exception {
        int savedWorkers = ModConfig.WORLDGEN_WORKERS;
        boolean savedTrackStats = WorkerPool.TRACK_STATS;
        WorkerPool.TRACK_STATS = true;
        WorkerPool pool = new WorkerPool(8, 64);
        ExecutorService submitters = Executors.newFixedThreadPool(THREADS);
        try {
            int tasksPerThread = 50;
            int totalTasks = THREADS * tasksPerThread;
            CountDownLatch startGate = new CountDownLatch(1);
            CountDownLatch allDone = new CountDownLatch(totalTasks);
            AtomicInteger executed = new AtomicInteger();
            AtomicReference<Throwable> firstError = new AtomicReference<>();

            for (int t = 0; t < THREADS; t++) {
                final int tid = t;
                submitters.submit(() -> {
                    try {
                        startGate.await();
                        for (int i = 0; i < tasksPerThread; i++) {
                            if (tid == 0 && i == 10) pool.setParallelism(4);
                            if (tid == 1 && i == 20) pool.setParallelism(16);
                            if (tid == 2 && i == 30) pool.setParallelism(8);
                            if (tid == 3 && i == 40) pool.setParallelism(16);
                            pool.executor().execute(() -> {
                                executed.incrementAndGet();
                                allDone.countDown();
                            });
                        }
                    } catch (Throwable err) {
                        firstError.compareAndSet(null, err);
                    }
                });
            }

            startGate.countDown();
            assertTrue(allDone.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "WorkerPool tasks timed out: completed " + executed.get() + "/" + totalTasks);
            assertTrue(firstError.get() == null,
                    "WorkerPool submit error: " + firstError.get());
            assertTrue(executed.get() == totalTasks,
                    "WorkerPool executed mismatch: " + executed.get() + " != " + totalTasks);
            assertTrue(pool.submitted() == totalTasks && pool.completed() == totalTasks,
                    "WorkerPool submitted/completed mismatch: " + pool.submitted() + "/" + pool.completed() + " vs " + totalTasks);
            assertTrue(pool.parallelism() >= 4 && pool.parallelism() <= 16,
                    "WorkerPool parallelism out of expected range: " + pool.parallelism());
        } finally {
            submitters.shutdownNow();
            submitters.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            pool.close();
            WorkerPool.TRACK_STATS = savedTrackStats;
            ModConfig.WORLDGEN_WORKERS = savedWorkers;
        }
    }

    private static void testStageTimer16ThreadsConcurrentRecord() throws Exception {
        StageTimer timer = new StageTimer();
        StageTimer.Stage[] stages = StageTimer.Stage.values();
        int opsPerThread = 2_000;
        ExecutorService threads = Executors.newFixedThreadPool(THREADS);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        AtomicReference<Throwable> firstError = new AtomicReference<>();

        try {
            for (int t = 0; t < THREADS; t++) {
                threads.submit(() -> {
                    try {
                        startGate.await();
                        for (int i = 0; i < opsPerThread; i++) {
                            timer.enterRealWorldgenTask();
                            StageTimer.Stage stage = stages[i % stages.length];
                            timer.record(stage, 1_000L + (i & 0xFF));
                            timer.exitRealWorldgenTask();
                        }
                    } catch (Throwable err) {
                        firstError.compareAndSet(null, err);
                    } finally {
                        done.countDown();
                    }
                });
            }

            startGate.countDown();
            assertTrue(done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "StageTimer stress timed out");
            assertTrue(firstError.get() == null, "StageTimer error: " + firstError.get());

            long expectedTotal = (long) THREADS * opsPerThread;
            long actualTotal = 0L;
            for (StageTimer.Stage stage : stages) {
                long ops = timer.totalOps(stage);
                assertTrue(ops > 0L, "StageTimer missing ops for stage " + stage);
                assertTrue(timer.averageMillis(stage) > 0.0D, "StageTimer non-positive avg for stage " + stage);
                actualTotal += ops;
            }
            assertTrue(actualTotal == expectedTotal,
                    "StageTimer total ops mismatch: " + actualTotal + " != " + expectedTotal);
            assertTrue(timer.activeRealWorldgenCount() == 0L,
                    "StageTimer activeRealWorldgenCount should be 0, got " + timer.activeRealWorldgenCount());
        } finally {
            threads.shutdownNow();
            threads.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
    }

    private static void testFrameGuard16ThreadsConcurrentLifecycle() throws Exception {
        FrameGuard guard = FrameGuard.get();
        FrameGuardProbe.init(THREADS);
        ExecutorService threads = Executors.newFixedThreadPool(THREADS);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        AtomicReference<Throwable> firstError = new AtomicReference<>();

        try {
            int iterations = 1_000;
            for (int t = 0; t < THREADS; t++) {
                final int tid = t;
                threads.submit(() -> {
                    try {
                        startGate.await();
                        for (int i = 0; i < iterations; i++) {
                            int mode = (tid + i) % 3;
                            if (mode == 0) {
                                double ms = (i % 25 == 0) ? 55.0D : 16.0D;
                                FrameGuardProbe.feedFrame(ms);
                            } else if (mode == 1) {
                                double tickMs = (i % 20 == 0) ? 48.0D : 12.0D;
                                guard.onServerTick(tickMs);
                            } else if (i % 25 == 0) {
                                guard.resetSession();
                            } else {
                                guard.inFlightCap(THREADS);
                                guard.level();
                            }
                        }
                    } catch (Throwable err) {
                        firstError.compareAndSet(null, err);
                    } finally {
                        done.countDown();
                    }
                });
            }

            startGate.countDown();
            assertTrue(done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "FrameGuard 16T stress timed out");
            assertTrue(firstError.get() == null, "FrameGuard 16T error: " + firstError.get());
        } finally {
            threads.shutdownNow();
            threads.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            guard.resetSession();
            FrameGuardProbe.reset();
        }
    }
}
