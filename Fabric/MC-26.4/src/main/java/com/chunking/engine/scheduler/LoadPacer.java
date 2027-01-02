package com.chunking.engine.scheduler;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.ChunkEngine;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

// paces full chunk promotions on main thread
public final class LoadPacer {
    public static final int PLAYER_BYPASS_RADIUS = 2;
    private static final int MAX_BYPASS_PER_TICK = 6;
    public static final long CALM_BUDGET_NS = 10_000_000L;
    public static final long MILD_BUDGET_NS = 7_500_000L;
    public static final long SEVERE_BUDGET_NS = 6_000_000L;
    public static final long CLIENT_CALM_BUDGET_NS = 7_000_000L;
    public static final long CLIENT_MILD_BUDGET_NS = 5_000_000L;
    public static final long CLIENT_SEVERE_BUDGET_NS = 3_000_000L;
    private static final long STARVATION_SLICE_NS = 2_000_000L;
    private static final long FALLBACK_TICK_WINDOW_NS = 50_000_000L;

    private static final class PendingPromotion<T> {
        final int chunkX;
        final int chunkZ;
        final String dimensionKey;
        final Supplier<T> work;
        final CompletableFuture<T> future;

        PendingPromotion(
                int chunkX,
                int chunkZ,
                String dimensionKey,
                Supplier<T> work,
                CompletableFuture<T> future
        ) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.dimensionKey = dimensionKey;
            this.work = work;
            this.future = future;
        }

        void run() {
            try {
                this.future.complete(this.work.get());
            } catch (Throwable t) {
                this.future.completeExceptionally(t);
            }
        }
    }

    private static final class PacerQueue {
        final ConcurrentLinkedQueue<PendingPromotion<?>> ingress = new ConcurrentLinkedQueue<>();
        // main thread only
        final ArrayList<PendingPromotion<?>> ready = new ArrayList<>(32);
        long tickStamp = Long.MIN_VALUE;
        long spentNsThisTick = 0L;
        int drainedThisTick = 0;
        int bypassDrainedThisTick = 0;
        int drainedLastTick = 1;
        volatile ServerLevel level;
        int[] scratchPcx = new int[4];
        int[] scratchPcz = new int[4];
        double[] scratchHx = new double[4];
        double[] scratchHz = new double[4];
        double[] scratchBias = new double[4];
    }

    private static final ConcurrentHashMap<Executor, PacerQueue> QUEUES = new ConcurrentHashMap<>(4);
    private static final ConcurrentHashMap<ResourceKey<?>, String> DIMENSION_KEY_CACHE = new ConcurrentHashMap<>(8);
    private static final AtomicInteger GLOBAL_PENDING = new AtomicInteger();
    private static final AtomicBoolean HOOKS_REGISTERED = new AtomicBoolean();
    private static final ThreadLocal<double[]> HEADING_PARAMS = ThreadLocal.withInitial(() -> new double[3]);
    private static volatile boolean stopping;

    private LoadPacer() {}

    private static String dimensionKey(ServerLevel level) {
        if (level == null) {
            return null;
        }
        ResourceKey<?> key = level.dimension();
        String cached = DIMENSION_KEY_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        String computed = key.identifier().toString();
        DIMENSION_KEY_CACHE.putIfAbsent(key, computed);
        return computed;
    }

    public static boolean isLiveGameplay() {
        return TickBudget.hasOnlinePlayers() || FrameGuard.get().hasActiveClientFrames();
    }

    public static boolean hasPending() {
        return GLOBAL_PENDING.get() > 0;
    }

    public static int pendingCount() {
        return Math.max(0, GLOBAL_PENDING.get());
    }

    public static long computeTickBudgetNs(
            boolean liveGameplay,
            double effectiveTickMs,
            boolean serverPressured,
            FrameGuard.Level level
    ) {
        if (!liveGameplay) {
            return Long.MAX_VALUE;
        }
        boolean clientPaced = ModConfig.CLIENT_FPS_OPTIMIZATIONS && FrameGuard.get().hasActiveClientFrames();
        if (level == FrameGuard.Level.SEVERE || effectiveTickMs >= 38.0D) {
            return clientPaced ? CLIENT_SEVERE_BUDGET_NS : SEVERE_BUDGET_NS;
        }
        if (level == FrameGuard.Level.MILD || serverPressured || effectiveTickMs >= 28.0D) {
            return clientPaced ? CLIENT_MILD_BUDGET_NS : MILD_BUDGET_NS;
        }
        return clientPaced ? CLIENT_CALM_BUDGET_NS : CALM_BUDGET_NS;
    }

    public static boolean shouldPace(ServerLevel level, int chunkX, int chunkZ) {
        if (!isLiveGameplay() || TickBudget.isInManagedBlock()) {
            return false;
        }
        if (level != null) {
            MinecraftServer server = level.getServer();
            if (server != null && !server.isRunning()) {
                return false;
            }
        }
        return !isNearAnyPlayer(dimensionKey(level), chunkX, chunkZ);
    }

    public static boolean shouldPace(String dimensionKey, int chunkX, int chunkZ) {
        if (!isLiveGameplay() || TickBudget.isInManagedBlock()) {
            return false;
        }
        return !isNearAnyPlayer(dimensionKey, chunkX, chunkZ);
    }

    public static <T> CompletableFuture<T> enqueue(
            ServerLevel level,
            int chunkX,
            int chunkZ,
            Supplier<T> work,
            Executor mainThreadExecutor
    ) {
        if (work == null || mainThreadExecutor == null) {
            throw new IllegalArgumentException("work and mainThreadExecutor must be non-null");
        }
        ensureHooksRegistered();
        return enqueueInternal(level, dimensionKey(level), chunkX, chunkZ, work, mainThreadExecutor);
    }

    public static <T> CompletableFuture<T> enqueue(
            String dimensionKey,
            int chunkX,
            int chunkZ,
            Supplier<T> work,
            Executor mainThreadExecutor
    ) {
        if (work == null || mainThreadExecutor == null) {
            throw new IllegalArgumentException("work and mainThreadExecutor must be non-null");
        }
        return enqueueInternal(null, dimensionKey, chunkX, chunkZ, work, mainThreadExecutor);
    }

    private static <T> CompletableFuture<T> enqueueInternal(
            ServerLevel level,
            String dimKey,
            int chunkX,
            int chunkZ,
            Supplier<T> work,
            Executor mainThreadExecutor
    ) {
        if (stopping) {
            return CompletableFuture.supplyAsync(work, mainThreadExecutor);
        }
        CompletableFuture<T> future = new CompletableFuture<>();
        PacerQueue queue = QUEUES.computeIfAbsent(mainThreadExecutor, k -> new PacerQueue());
        if (level != null) {
            queue.level = level;
        }
        GLOBAL_PENDING.incrementAndGet();
        queue.ingress.offer(new PendingPromotion<>(chunkX, chunkZ, dimKey, work, future));
        if (stopping) {
            mainThreadExecutor.execute(() -> drainBudgeted(mainThreadExecutor, Long.MAX_VALUE, true));
        }
        return future;
    }

    // main thread only: run top queued promotion
    public static boolean pollOne(Executor mainThreadExecutor) {
        if (mainThreadExecutor == null || GLOBAL_PENDING.get() <= 0) {
            return false;
        }
        PacerQueue queue = QUEUES.get(mainThreadExecutor);
        if (queue == null) {
            return false;
        }
        pullIngress(queue);
        if (queue.ready.isEmpty()) {
            return false;
        }

        ServerLevel level = queue.level;
        MinecraftServer server = level != null ? level.getServer() : null;
        long stamp = server != null ? server.getTickCount() : (System.nanoTime() / FALLBACK_TICK_WINDOW_NS);
        advanceTickWindow(queue, stamp);

        boolean live = isLiveGameplay();
        boolean serverStopping = server != null && !server.isRunning();
        FrameGuard gov = FrameGuard.get();
        long budgetNs = computeTickBudgetNs(
                live, TickBudget.lastRecordedTickMs(), gov.isServerTickPressured(), gov.level());
        boolean hardBypass = !live || serverStopping;
        boolean inManagedBlock = !hardBypass && TickBudget.isInManagedBlock();
        if (inManagedBlock) {
            long up = TaskQueue.urgentChunkPacked();
            if (up != TaskQueue.NO_URGENT_CHUNK) {
                int ux = net.minecraft.world.level.ChunkPos.getX(up);
                int uz = net.minecraft.world.level.ChunkPos.getZ(up);
                int matchIdx = -1;
                int n = queue.ready.size();
                for (int i = 0; i < n; i++) {
                    PendingPromotion<?> item = queue.ready.get(i);
                    int dx = item.chunkX - ux;
                    int dz = item.chunkZ - uz;
                    if (dx == 0 && dz == 0) {
                        matchIdx = i;
                        break;
                    }
                    if (matchIdx < 0 && dx >= -1 && dx <= 1 && dz >= -1 && dz <= 1) {
                        matchIdx = i;
                    }
                }
                if (matchIdx < 0) {
                    return false;
                }
                PendingPromotion<?> best = removeSwapLast(queue.ready, matchIdx);
                long t0 = System.nanoTime();
                decrementPending();
                best.run();
                queue.spentNsThisTick += Math.max(0L, System.nanoTime() - t0);
                queue.drainedThisTick++;
                return true;
            }
            return runBestIfAllowed(queue, budgetNs, true);
        }

        return runBestIfAllowed(queue, budgetNs, hardBypass);
    }

    public static int drainBudgeted(Executor mainThreadExecutor, long budgetNs, boolean forceBypass) {
        if (mainThreadExecutor == null) {
            return 0;
        }
        PacerQueue queue = QUEUES.get(mainThreadExecutor);
        if (queue == null) {
            return 0;
        }
        pullIngress(queue);
        if (queue.ready.isEmpty()) {
            return 0;
        }
        long startNs = System.nanoTime();
        int ran = 0;
        while (!queue.ready.isEmpty()) {
            if (!forceBypass && ran > 0 && (System.nanoTime() - startNs) >= budgetNs) {
                break;
            }
            MoveTracker.PlayerMotion[] motions = activeMotionsFor(queue);
            int bestIdx = selectBestIndex(queue, motions);
            if (bestIdx < 0) {
                break;
            }
            PendingPromotion<?> best = removeSwapLast(queue.ready, bestIdx);
            long t0 = System.nanoTime();
            decrementPending();
            best.run();
            queue.spentNsThisTick += Math.max(0L, System.nanoTime() - t0);
            queue.drainedThisTick++;
            ran++;
        }
        return ran;
    }

    public static void flushAll() {
        stopping = true;
        boolean drained;
        do {
            drained = false;
            for (PacerQueue queue : QUEUES.values()) {
                pullIngress(queue);
                while (!queue.ready.isEmpty()) {
                    PendingPromotion<?> item = queue.ready.remove(queue.ready.size() - 1);
                    decrementPending();
                    item.run();
                    drained = true;
                }
            }
        } while (drained);
        // keep queues until reset so shutdown still drains
    }

    public static void resetSession() {
        flushAll();
        stopping = false;
        QUEUES.clear();
        GLOBAL_PENDING.set(0);
    }

    public static void resetForTest() {
        resetSession();
    }

    private static void onServerTickStart(MinecraftServer server) {
        if (GLOBAL_PENDING.get() <= 0) {
            return;
        }
        boolean live = isLiveGameplay();
        boolean stopping = server != null && !server.isRunning();
        long tickStamp = server != null ? server.getTickCount() : (System.nanoTime() / FALLBACK_TICK_WINDOW_NS);

        for (PacerQueue queue : QUEUES.values()) {
            pullIngress(queue);
            if (queue.ready.isEmpty()) {
                continue;
            }
            advanceTickWindow(queue, tickStamp);
            if (!live || stopping) {
                while (!queue.ready.isEmpty()) {
                    PendingPromotion<?> item = queue.ready.remove(queue.ready.size() - 1);
                    decrementPending();
                    item.run();
                }
                continue;
            }
            // avoid starving during slow >50ms ticks
            if (queue.drainedLastTick == 0) {
                long sliceStart = System.nanoTime();
                while (!queue.ready.isEmpty()) {
                    if (!runBestIfAllowed(queue, STARVATION_SLICE_NS, false)) {
                        break;
                    }
                    if (System.nanoTime() - sliceStart >= STARVATION_SLICE_NS) {
                        break;
                    }
                }
            } else {
                // promote nearby chunks right away for fast players
                drainAdjacentOnly(queue);
            }
        }
    }

    private static void drainAdjacentOnly(PacerQueue queue) {
        MoveTracker.PlayerMotion[] motions = activeMotionsFor(queue);
        if (motions.length == 0) {
            return;
        }
        boolean fastTravel = false;
        for (int m = 0; m < motions.length; m++) {
            MoveTracker.PlayerMotion pm = motions[m];
            if (pm != null && pm.speedXZ >= 0.15D) {
                fastTravel = true;
                break;
            }
        }
        if (!fastTravel) {
            return;
        }
        long deadlineNs = System.nanoTime() + 250_000L;
        int adjacentDrained = 0;
        for (int i = queue.ready.size() - 1; i >= 0; i--) {
            PendingPromotion<?> item = queue.ready.get(i);
            if (isNearMotions(item.chunkX, item.chunkZ, motions)) {
                boolean exactPlayerChunk = false;
                for (int m = 0; m < motions.length; m++) {
                    MoveTracker.PlayerMotion pm = motions[m];
                    if (pm != null && ((int) Math.floor(pm.x) >> 4) == item.chunkX && ((int) Math.floor(pm.z) >> 4) == item.chunkZ) {
                        exactPlayerChunk = true;
                        break;
                    }
                }
                if (!exactPlayerChunk && (adjacentDrained >= 1 || System.nanoTime() >= deadlineNs)) {
                    continue;
                }
                removeSwapLast(queue.ready, i);
                long t0 = System.nanoTime();
                decrementPending();
                item.run();
                queue.spentNsThisTick += Math.max(0L, System.nanoTime() - t0);
                queue.drainedThisTick++;
                adjacentDrained++;
                i = Math.min(i, queue.ready.size());
            }
        }
    }

    private static boolean runBestIfAllowed(PacerQueue queue, long budgetNs, boolean forceBypass) {
        MoveTracker.PlayerMotion[] motions = activeMotionsFor(queue);
        int bestIdx = selectBestIndex(queue, motions);
        if (bestIdx < 0) {
            return false;
        }
        PendingPromotion<?> best = queue.ready.get(bestIdx);
        boolean nearPlayer = !forceBypass && isNearMotions(best.chunkX, best.chunkZ, motions);
        boolean bypassAllowed = nearPlayer && queue.bypassDrainedThisTick < MAX_BYPASS_PER_TICK;
        if (!forceBypass && !bypassAllowed && queue.drainedThisTick > 0) {
            if (queue.spentNsThisTick >= budgetNs) {
                return false;
            }
            if (ModConfig.CLIENT_FPS_OPTIMIZATIONS && FrameGuard.get().hasActiveClientFrames()) {
                FrameGuard gov = FrameGuard.get();
                boolean fastMoving = false;
                boolean veryFastMoving = false;
                for (int i = 0; i < motions.length; i++) {
                    MoveTracker.PlayerMotion m = motions[i];
                    if (m != null) {
                        if (m.speedXZ >= 2.5D) {
                            veryFastMoving = true;
                            fastMoving = true;
                            break;
                        }
                        if (m.speedXZ >= 0.8D) {
                            fastMoving = true;
                        }
                    }
                }
                int maxPerTick;
                if (gov.isInitialWorldLoadWindow() && !fastMoving) {
                    maxPerTick = 20;
                } else if (gov.level() == FrameGuard.Level.SEVERE || TickBudget.lastRecordedTickMs() >= 38.0D) {
                    maxPerTick = veryFastMoving ? 14 : 10;
                } else if (gov.level() == FrameGuard.Level.MILD
                        || gov.isServerTickPressured()
                        || gov.isInFrameHitch()) {
                    maxPerTick = veryFastMoving ? 20 : 14;
                } else if (veryFastMoving) {
                    maxPerTick = (gov.isClientRenderPipelineBusy() || gov.clientRenderLoad() >= 0.60F) ? 22 : 32;
                } else if (fastMoving) {
                    maxPerTick = (gov.isClientRenderPipelineBusy() || gov.clientRenderLoad() >= 0.60F) ? 16 : 24;
                } else {
                    maxPerTick = 18;
                }
                if (queue.ready.size() > 64
                        && TickBudget.lastRecordedTickMs() < 15.0D
                        && gov.level() == FrameGuard.Level.CALM) {
                    maxPerTick = Math.max(maxPerTick, 28);
                }
                if (queue.drainedThisTick >= maxPerTick) {
                    return false;
                }
            }
        }
        removeSwapLast(queue.ready, bestIdx);
        long t0 = System.nanoTime();
        decrementPending();
        best.run();
        queue.spentNsThisTick += Math.max(0L, System.nanoTime() - t0);
        queue.drainedThisTick++;
        if (bypassAllowed) {
            queue.bypassDrainedThisTick++;
        }
        return true;
    }

    private static int selectBestIndex(
            PacerQueue queue,
            MoveTracker.PlayerMotion[] motions
    ) {
        ArrayList<PendingPromotion<?>> list = queue.ready;
        int n = list.size();
        if (n == 0) {
            return -1;
        }
        long up = TaskQueue.urgentChunkPacked();
        if (up != TaskQueue.NO_URGENT_CHUNK) {
            int ux = net.minecraft.world.level.ChunkPos.getX(up);
            int uz = net.minecraft.world.level.ChunkPos.getZ(up);
            int nearIdx = -1;
            for (int i = 0; i < n; i++) {
                PendingPromotion<?> item = list.get(i);
                int dx = item.chunkX - ux;
                int dz = item.chunkZ - uz;
                if (dx == 0 && dz == 0) {
                    return i;
                }
                if (nearIdx < 0 && dx >= -1 && dx <= 1 && dz >= -1 && dz <= 1) {
                    nearIdx = i;
                }
            }
            if (nearIdx >= 0) {
                return nearIdx;
            }
        }
        if (n == 1 || motions.length == 0) {
            return 0;
        }
        int mLen = motions.length;
        if (queue.scratchPcx.length < mLen) {
            queue.scratchPcx = new int[mLen];
            queue.scratchPcz = new int[mLen];
            queue.scratchHx = new double[mLen];
            queue.scratchHz = new double[mLen];
            queue.scratchBias = new double[mLen];
        }
        int[] pcx = queue.scratchPcx;
        int[] pcz = queue.scratchPcz;
        double[] hx = queue.scratchHx;
        double[] hz = queue.scratchHz;
        double[] bias = queue.scratchBias;
        double[] params = HEADING_PARAMS.get();
        int valid = 0;
        for (int j = 0; j < mLen; j++) {
            MoveTracker.PlayerMotion m = motions[j];
            if (m == null) {
                continue;
            }
            pcx[valid] = ((int) Math.floor(m.x)) >> 4;
            pcz[valid] = ((int) Math.floor(m.z)) >> 4;
            LookAhead.computeHeadingParams(m.vx, m.vz, m.lookX, m.lookZ, params);
            hx[valid] = params[0];
            hz[valid] = params[1];
            bias[valid] = params[2];
            valid++;
        }
        if (valid == 0) {
            return 0;
        }
        int bestIdx = 0;
        double bestScore = Double.POSITIVE_INFINITY;
        for (int i = 0; i < n; i++) {
            PendingPromotion<?> item = list.get(i);
            double score = Double.POSITIVE_INFINITY;
            for (int j = 0; j < valid; j++) {
                double eff = LookAhead.computeEffectiveDistanceWithHeading(
                        pcx[j], pcz[j], hx[j], hz[j], bias[j], item.chunkX, item.chunkZ);
                if (eff < score) {
                    score = eff;
                }
            }
            if (score < bestScore) {
                bestScore = score;
                bestIdx = i;
                if (bestScore <= 0.0D) {
                    break;
                }
            }
        }
        return bestIdx;
    }

    private static MoveTracker.PlayerMotion[] activeMotionsFor(PacerQueue queue) {
        MoveTracker tracker = ChunkEngine.get().velocityTracker();
        ServerLevel level = queue.level;
        if (level != null) {
            MoveTracker.PlayerMotion[] dimMotions = tracker.getMotions(dimensionKey(level));
            if (dimMotions.length > 0) {
                return dimMotions;
            }
        } else if (!queue.ready.isEmpty()) {
            String dimKey = queue.ready.get(0).dimensionKey;
            if (dimKey != null) {
                MoveTracker.PlayerMotion[] dimMotions = tracker.getMotions(dimKey);
                if (dimMotions.length > 0) {
                    return dimMotions;
                }
            }
        }
        return tracker.getAnyActiveMotions();
    }

    private static boolean isNearAnyPlayer(String dimKey, int chunkX, int chunkZ) {
        MoveTracker tracker = ChunkEngine.get().velocityTracker();
        MoveTracker.PlayerMotion[] motions = dimKey != null
                ? tracker.getMotions(dimKey)
                : tracker.getAnyActiveMotions();
        if (motions.length == 0 && dimKey != null) {
            motions = tracker.getAnyActiveMotions();
        }
        return isNearMotions(chunkX, chunkZ, motions);
    }

    private static boolean isNearMotions(
            int chunkX,
            int chunkZ,
            MoveTracker.PlayerMotion[] motions
    ) {
        for (int i = 0; i < motions.length; i++) {
            MoveTracker.PlayerMotion m = motions[i];
            if (m == null) {
                continue;
            }
            int pcx = ((int) Math.floor(m.x)) >> 4;
            int pcz = ((int) Math.floor(m.z)) >> 4;
            if (Math.abs(chunkX - pcx) <= PLAYER_BYPASS_RADIUS
                    && Math.abs(chunkZ - pcz) <= PLAYER_BYPASS_RADIUS) {
                return true;
            }
        }
        return false;
    }

    private static void pullIngress(PacerQueue queue) {
        PendingPromotion<?> item;
        while ((item = queue.ingress.poll()) != null) {
            queue.ready.add(item);
        }
    }

    private static void advanceTickWindow(PacerQueue queue, long stamp) {
        if (stamp != queue.tickStamp) {
            queue.drainedLastTick = queue.tickStamp == Long.MIN_VALUE ? 1 : queue.drainedThisTick;
            queue.tickStamp = stamp;
            queue.spentNsThisTick = 0L;
            queue.drainedThisTick = 0;
            queue.bypassDrainedThisTick = 0;
        }
    }

    private static PendingPromotion<?> removeSwapLast(ArrayList<PendingPromotion<?>> list, int idx) {
        int last = list.size() - 1;
        PendingPromotion<?> removed = list.get(idx);
        if (idx != last) {
            list.set(idx, list.get(last));
        }
        list.remove(last);
        return removed;
    }

    private static void decrementPending() {
        while (true) {
            int cur = GLOBAL_PENDING.get();
            if (cur <= 0 || GLOBAL_PENDING.compareAndSet(cur, cur - 1)) {
                return;
            }
        }
    }

    private static void ensureHooksRegistered() {
        if (!HOOKS_REGISTERED.compareAndSet(false, true)) {
            return;
        }
        try {
            ServerTickEvents.START_SERVER_TICK.register(LoadPacer::onServerTickStart);
            ServerLifecycleEvents.SERVER_STOPPING.register(server -> flushAll());
        } catch (Throwable ignored) {
            // no Fabric API in headless unit tests
        }
    }
}
