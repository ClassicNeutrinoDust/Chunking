package com.chunking.engine.scheduler;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.ChunkEngine;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

// Striped primitive-keyed async area coordinator for blockStateWriteRadius >= 1 chunk stages with
// dynamic mod (2*r + 1) chromatic wave draining. Cell ownership is tracked in 256 cache-line-padded
// stripes backed by open-addressed primitive long tables with backward-shift deletion. Each
// acquire/release step holds at most one stripe monitor at a time (eliminating multi-lock convoying at
// high thread counts) with zero Long boxing, zero per-call compute() lambdas, and zero key-array
// allocations on the hot radius-1 path. Radius-1 tasks use a dedicated 9-color ring tracked by a 9-bit
// non-empty bitmask; modded stages with writeRadius >= 2 lazily allocate their own (2*r + 1)^2-color
// band so tasks drained from the same wave never collide on shared cells.
public final class AreaLock {
    private static final int R1_COLOR_COUNT = 9;
    private static final int R1_ALL_BITS_MASK = (1 << R1_COLOR_COUNT) - 1;
    private static final int MAX_CHROMATIC_RADIUS = 16;
    private static final int MAX_ACQUIRE_ATTEMPTS = 8;

    private static final int STRIPE_SHIFT = computeStripeShift();
    private static final int STRIPE_COUNT = 1 << STRIPE_SHIFT;
    private static final int STRIPE_RIGHT_SHIFT = 64 - STRIPE_SHIFT;

    private static int computeStripeShift() {
        int cpus = Runtime.getRuntime().availableProcessors();
        if (cpus > 32) {
            return 10; // 1024 stripes for 33-96T+ servers
        }
        if (cpus > 16) {
            return 9; // 512 stripes for 17-32T systems
        }
        return 8; // 256 stripes for <=16T systems
    }

    private static final CompletableFuture<Void> COMPLETED = CompletableFuture.completedFuture(null);

    private static final ThreadLocal<AcquireScratch> ACQUIRE_SCRATCH =
            ThreadLocal.withInitial(AcquireScratch::new);
    private static final ThreadLocal<double[]> HEADING_PARAMS =
            ThreadLocal.withInitial(() -> new double[3]);

    private static final class PaddedAtomicInteger extends AtomicInteger {
        @SuppressWarnings("unused")
        private long p1, p2, p3, p4, p5, p6, p7;
    }

    private static final class AcquireScratch {
        long[] keys = new long[16];
        int[] stripes = new int[16];

        void ensureCapacity(int needed) {
            if (this.keys.length < needed) {
                int next = Math.max(needed, this.keys.length << 1);
                this.keys = new long[next];
                this.stripes = new int[next];
            }
        }
    }

    private static final class CellStripe {
        private static final int INITIAL_CAPACITY = 16;

        @SuppressWarnings("unused")
        private long p0, p1, p2, p3, p4, p5, p6, p7;

        private long[] keys = new long[INITIAL_CAPACITY];
        private AreaRequest<?>[] owners = new AreaRequest<?>[INITIAL_CAPACITY];
        @SuppressWarnings("unchecked")
        private ArrayDeque<AreaRequest<?>>[] waiters = new ArrayDeque[INITIAL_CAPACITY];
        @SuppressWarnings("unchecked")
        private ArrayDeque<CompletableFuture<Void>>[] fences = new ArrayDeque[INITIAL_CAPACITY];
        private int mask = INITIAL_CAPACITY - 1;
        private int resizeThreshold = (INITIAL_CAPACITY * 2) / 3;
        private volatile int size;

        private static int slotIndex(long key, int mask) {
            long h = key ^ (key >>> 30);
            h *= 0xbf58476d1ce4e5b9L;
            return ((int) (h ^ (h >>> 27))) & mask;
        }

        int findSlot(long key) {
            final long[] ks = this.keys;
            final AreaRequest<?>[] os = this.owners;
            final int m = this.mask;
            int idx = slotIndex(key, m);
            while (true) {
                if (os[idx] == null) {
                    return -1;
                }
                if (ks[idx] == key) {
                    return idx;
                }
                idx = (idx + 1) & m;
            }
        }

        void addWaiter(int slot, AreaRequest<?> req) {
            ArrayDeque<AreaRequest<?>> q = this.waiters[slot];
            if (q == null) {
                q = new ArrayDeque<>(4);
                this.waiters[slot] = q;
            }
            q.addLast(req);
        }

        void addFence(int slot, CompletableFuture<Void> fence) {
            ArrayDeque<CompletableFuture<Void>> q = this.fences[slot];
            if (q == null) {
                q = new ArrayDeque<>(2);
                this.fences[slot] = q;
            }
            q.addLast(fence);
        }

        boolean isOwner(int slot, AreaRequest<?> req) {
            return this.owners[slot] == req;
        }

        ArrayDeque<AreaRequest<?>> takeWaiters(int slot) {
            return this.waiters[slot];
        }

        ArrayDeque<CompletableFuture<Void>> takeFences(int slot) {
            return this.fences[slot];
        }

        void insertOwned(long key, AreaRequest<?> req) {
            if (this.size >= this.resizeThreshold) {
                rehash(this.keys.length << 1);
            }
            final long[] ks = this.keys;
            final AreaRequest<?>[] os = this.owners;
            final int m = this.mask;
            int idx = slotIndex(key, m);
            while (os[idx] != null) {
                idx = (idx + 1) & m;
            }
            ks[idx] = key;
            os[idx] = req;
            this.size++;
        }

        void removeAt(int idx) {
            final long[] ks = this.keys;
            final AreaRequest<?>[] os = this.owners;
            final ArrayDeque<AreaRequest<?>>[] ws = this.waiters;
            final ArrayDeque<CompletableFuture<Void>>[] fs = this.fences;
            final int m = this.mask;

            int empty = idx;
            int scan = (idx + 1) & m;
            while (true) {
                AreaRequest<?> owner = os[scan];
                if (owner == null) {
                    break;
                }
                int ideal = slotIndex(ks[scan], m);
                boolean shouldMove = (empty < scan)
                        ? (ideal <= empty || ideal > scan)
                        : (ideal <= empty && ideal > scan);
                if (shouldMove) {
                    ks[empty] = ks[scan];
                    os[empty] = owner;
                    ws[empty] = ws[scan];
                    fs[empty] = fs[scan];
                    empty = scan;
                }
                scan = (scan + 1) & m;
            }
            ks[empty] = 0L;
            os[empty] = null;
            ws[empty] = null;
            fs[empty] = null;
            this.size--;
        }

        @SuppressWarnings("unchecked")
        private void rehash(int newCap) {
            final long[] oldKs = this.keys;
            final AreaRequest<?>[] oldOs = this.owners;
            final ArrayDeque<AreaRequest<?>>[] oldWs = this.waiters;
            final ArrayDeque<CompletableFuture<Void>>[] oldFs = this.fences;

            final long[] newKs = new long[newCap];
            final AreaRequest<?>[] newOs = new AreaRequest<?>[newCap];
            final ArrayDeque<AreaRequest<?>>[] newWs = new ArrayDeque[newCap];
            final ArrayDeque<CompletableFuture<Void>>[] newFs = new ArrayDeque[newCap];
            final int newMask = newCap - 1;

            for (int i = 0; i < oldOs.length; i++) {
                AreaRequest<?> owner = oldOs[i];
                if (owner == null) {
                    continue;
                }
                long key = oldKs[i];
                int idx = slotIndex(key, newMask);
                while (newOs[idx] != null) {
                    idx = (idx + 1) & newMask;
                }
                newKs[idx] = key;
                newOs[idx] = owner;
                newWs[idx] = oldWs[i];
                newFs[idx] = oldFs[i];
            }
            this.keys = newKs;
            this.owners = newOs;
            this.waiters = newWs;
            this.fences = newFs;
            this.mask = newMask;
            this.resizeThreshold = (newCap * 2) / 3;
        }

        int ownedCount() {
            return this.size;
        }
    }

    private static final class RadiusBand {
        final int radius;
        final int colorCount;
        final ConcurrentLinkedQueue<AreaRequest<?>>[] queues;
        volatile int activeColor;
        final AtomicInteger queued = new AtomicInteger();

        @SuppressWarnings("unchecked")
        RadiusBand(int radius) {
            this.radius = radius;
            int period = (radius << 1) + 1;
            int count = period * period;
            this.colorCount = count;
            ConcurrentLinkedQueue<AreaRequest<?>>[] q = new ConcurrentLinkedQueue[count];
            for (int i = 0; i < count; i++) {
                q[i] = new ConcurrentLinkedQueue<>();
            }
            this.queues = q;
        }
    }

    private static final class AreaRequest<T> implements Runnable {
        final AreaLock owner;
        final int chunkX;
        final int chunkZ;
        final int writeRadius;
        final int color;
        final RadiusBand band;
        final Supplier<T> work;
        final Supplier<CompletableFuture<T>> asyncWork;
        final Executor executor;
        final CompletableFuture<T> future;
        final AtomicBoolean wasPending = new AtomicBoolean(false);

        AreaRequest(
                AreaLock owner,
                int chunkX,
                int chunkZ,
                int writeRadius,
                int color,
                RadiusBand band,
                Supplier<T> work,
                Executor executor,
                CompletableFuture<T> future
        ) {
            this.owner = owner;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.writeRadius = writeRadius;
            this.color = color;
            this.band = band;
            this.work = work;
            this.asyncWork = null;
            this.executor = executor;
            this.future = future;
        }

        AreaRequest(
                AreaLock owner,
                int chunkX,
                int chunkZ,
                int writeRadius,
                int color,
                RadiusBand band,
                Supplier<CompletableFuture<T>> asyncWork,
                Executor executor,
                CompletableFuture<T> future,
                boolean async
        ) {
            this.owner = owner;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.writeRadius = writeRadius;
            this.color = color;
            this.band = band;
            this.work = null;
            this.asyncWork = asyncWork;
            this.executor = executor;
            this.future = future;
        }

        @Override
        public void run() {
            AreaLock lock = this.owner;
            if (this.asyncWork != null) {
                CompletableFuture<T> inner;
                try {
                    inner = this.asyncWork.get();
                } catch (Throwable t) {
                    lock.completedTasks.increment();
                    lock.releaseCellsAndPump(this);
                    this.future.completeExceptionally(t);
                    return;
                } finally {
                    if (FrameGuard.get().hasActiveClientFrames()) {
                        WorkerPool.recordCurrentWorkerAllocation();
                    }
                }
                if (inner == null) {
                    lock.completedTasks.increment();
                    lock.releaseCellsAndPump(this);
                    this.future.complete(null);
                    return;
                }
                if (inner.isDone()) {
                    T result = null;
                    Throwable err = null;
                    try {
                        result = inner.join();
                    } catch (java.util.concurrent.CompletionException ce) {
                        err = ce.getCause() != null ? ce.getCause() : ce;
                    } catch (Throwable t) {
                        err = t;
                    }
                    lock.completedTasks.increment();
                    lock.releaseCellsAndPump(this);
                    if (err != null) {
                        this.future.completeExceptionally(err);
                    } else {
                        this.future.complete(result);
                    }
                    return;
                }
                // Release worker thread immediately while keeping AreaLock cell ownership until inner completes.
                inner.whenComplete((res, err) -> {
                    lock.completedTasks.increment();
                    lock.releaseCellsAndPump(this);
                    if (err != null) {
                        this.future.completeExceptionally(err);
                    } else {
                        this.future.complete(res);
                    }
                });
                return;
            }
            try {
                T result = this.work.get();
                if (FrameGuard.get().hasActiveClientFrames()) {
                    WorkerPool.recordCurrentWorkerAllocation();
                }
                lock.completedTasks.increment();
                lock.releaseCellsAndPump(this);
                this.future.complete(result);
            } catch (Throwable t) {
                if (FrameGuard.get().hasActiveClientFrames()) {
                    WorkerPool.recordCurrentWorkerAllocation();
                }
                lock.completedTasks.increment();
                lock.releaseCellsAndPump(this);
                this.future.completeExceptionally(t);
            }
        }
    }

    private final CellStripe[] stripes;
    private final ConcurrentLinkedQueue<AreaRequest<?>>[] r1Queues;
    private final ConcurrentLinkedQueue<AreaRequest<?>> r1UrgentQueue = new ConcurrentLinkedQueue<>();
    private final PaddedAtomicInteger r1NonEmptyMask = new PaddedAtomicInteger();
    private volatile int activeR1Color;
    private volatile RadiusBand[] extraBands;
    private volatile int activeBandIdx;
    private final Object bandLock = new Object();

    private final PaddedAtomicInteger activeDispatched = new PaddedAtomicInteger();
    private final PaddedAtomicInteger pendingTasks = new PaddedAtomicInteger();
    private final PaddedAtomicInteger pumpWip = new PaddedAtomicInteger();
    private final LongAdder immediateAdmits = new LongAdder();
    private final LongAdder deferredAdmits = new LongAdder();
    private final LongAdder completedTasks = new LongAdder();

    @SuppressWarnings("unchecked")
    public AreaLock() {
        CellStripe[] table = new CellStripe[STRIPE_COUNT];
        for (int i = 0; i < STRIPE_COUNT; i++) {
            table[i] = new CellStripe();
        }
        this.stripes = table;

        ConcurrentLinkedQueue<AreaRequest<?>>[] queues = new ConcurrentLinkedQueue[R1_COLOR_COUNT];
        for (int i = 0; i < R1_COLOR_COUNT; i++) {
            queues[i] = new ConcurrentLinkedQueue<>();
        }
        this.r1Queues = queues;
    }

    private static int stripeIndex(long key) {
        long z = key + 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        z ^= (z >>> 31);
        return (int) (z >>> STRIPE_RIGHT_SHIFT);
    }

    public static int chromaticColor(int cx, int cz) {
        return Math.floorMod(cx, 3) + 3 * Math.floorMod(cz, 3);
    }

    public static int chromaticColor(int cx, int cz, int writeRadius) {
        int r = Math.max(1, Math.min(writeRadius, MAX_CHROMATIC_RADIUS));
        if (r == 1) {
            return Math.floorMod(cx, 3) + 3 * Math.floorMod(cz, 3);
        }
        int period = (r << 1) + 1;
        return Math.floorMod(cx, period) + period * Math.floorMod(cz, period);
    }

    public int activeDispatchedCount() {
        return this.activeDispatched.get();
    }

    private RadiusBand getOrCreateBand(int radius) {
        int r = Math.min(radius, MAX_CHROMATIC_RADIUS);
        RadiusBand[] bands = this.extraBands;
        if (bands != null) {
            for (int i = 0; i < bands.length; i++) {
                if (bands[i].radius == r) {
                    return bands[i];
                }
            }
        }
        synchronized (this.bandLock) {
            bands = this.extraBands;
            if (bands != null) {
                for (int i = 0; i < bands.length; i++) {
                    if (bands[i].radius == r) {
                        return bands[i];
                    }
                }
                RadiusBand created = new RadiusBand(r);
                RadiusBand[] next = Arrays.copyOf(bands, bands.length + 1);
                next[bands.length] = created;
                this.extraBands = next;
                return created;
            }
            RadiusBand created = new RadiusBand(r);
            this.extraBands = new RadiusBand[]{created};
            return created;
        }
    }

    private static int maxConcurrentFeatures() {
        int workers = Math.max(1, ModConfig.WORLDGEN_WORKERS);
        if (TaskQueue.hasUrgentChunk() || TaskQueue.isServerBlockedOnChunks()) {
            return workers;
        }
        int limit = workers;
        if (TaskQueue.hasQueuedWork()) {
            int reserved = TaskQueue.reservedUpstreamWorkers(workers);
            // Soften upstream reservation on wide pools (e.g. 16T) so features aren't
            // needlessly capped to 12/16 workers when upstream queues are shallow.
            int softReserved = (workers >= 6)
                    ? Math.min(reserved, Math.max(1, (TaskQueue.inFlightCount() >= reserved) ? reserved - 1 : reserved / 2))
                    : reserved;
            limit = Math.max(1, workers - softReserved);
        }
        FrameGuard gov = FrameGuard.get();
        if (gov.isRunning() && gov.hasActiveClientFrames()) {
            limit = Math.min(limit, Math.max(1, gov.inFlightCap(workers)));
        }
        return limit;
    }

    private void setR1Bit(int color) {
        int bit = 1 << color;
        int cur = this.r1NonEmptyMask.get();
        if ((cur & bit) != 0) {
            return;
        }
        while (true) {
            int next = cur | bit;
            if (cur == next || this.r1NonEmptyMask.compareAndSet(cur, next)) {
                return;
            }
            cur = this.r1NonEmptyMask.get();
        }
    }

    private void clearR1BitIfEmpty(int color, ConcurrentLinkedQueue<AreaRequest<?>> q) {
        int bit = 1 << color;
        while (true) {
            int cur = this.r1NonEmptyMask.get();
            int next = cur & ~bit;
            if (cur == next || this.r1NonEmptyMask.compareAndSet(cur, next)) {
                break;
            }
        }
        if (!q.isEmpty()) {
            setR1Bit(color);
        }
    }

    private void enqueueReady(AreaRequest<?> req) {
        RadiusBand band = req.band;
        if (band == null) {
            long up = TaskQueue.urgentChunkPacked();
            if (up != TaskQueue.NO_URGENT_CHUNK) {
                int ux = ChunkPos.getX(up);
                int uz = ChunkPos.getZ(up);
                if (Math.max(Math.abs((long) req.chunkX - (long) ux), Math.abs((long) req.chunkZ - (long) uz)) <= 1L) {
                    this.r1UrgentQueue.offer(req);
                    return;
                }
            }
            int c = req.color;
            this.r1Queues[c].offer(req);
            setR1Bit(c);
            return;
        }
        band.queues[req.color].offer(req);
        band.queued.incrementAndGet();
    }

    private boolean hasAnyReady() {
        if (!this.r1UrgentQueue.isEmpty() || this.r1NonEmptyMask.get() != 0) {
            return true;
        }
        RadiusBand[] extras = this.extraBands;
        if (extras != null) {
            for (int i = 0; i < extras.length; i++) {
                if (extras[i].queued.get() > 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private AreaRequest<?> pollR1(int allowedMask) {
        AreaRequest<?> urgentReq = this.r1UrgentQueue.poll();
        if (urgentReq != null) {
            return urgentReq;
        }
        int mask = this.r1NonEmptyMask.get() & allowedMask;
        if (mask == 0) {
            return null;
        }
        long up = TaskQueue.urgentChunkPacked();
        if (up != TaskQueue.NO_URGENT_CHUNK) {
            int ux = ChunkPos.getX(up);
            int uz = ChunkPos.getZ(up);
            int urgentMask = mask;
            while (urgentMask != 0) {
                int c = Integer.numberOfTrailingZeros(urgentMask);
                urgentMask &= urgentMask - 1;
                ConcurrentLinkedQueue<AreaRequest<?>> q = this.r1Queues[c];
                AreaRequest<?> head = q.peek();
                if (head != null && Math.max(Math.abs((long) head.chunkX - (long) ux), Math.abs((long) head.chunkZ - (long) uz)) <= 1L) {
                    AreaRequest<?> req = q.poll();
                    if (req != null) {
                        this.activeR1Color = c;
                        if (q.isEmpty()) {
                            clearR1BitIfEmpty(c, q);
                        }
                        return req;
                    }
                }
            }
        }
        MoveTracker.PlayerMotion[] motions = ChunkEngine.get().velocityTracker().getAnyActiveMotions();
        if (motions != null && motions.length > 0 && motions[0] != null) {
            MoveTracker.PlayerMotion primary = motions[0];
            int pcx = ((int) Math.floor(primary.x)) >> 4;
            int pcz = ((int) Math.floor(primary.z)) >> 4;
            double[] params = HEADING_PARAMS.get();
            LookAhead.computeHeadingParams(primary.vx, primary.vz, primary.lookX, primary.lookZ, params);
            double hx = params[0];
            double hz = params[1];
            double bias = params[2];

            int bestFreeColor = -1;
            double bestFreeScore = Double.POSITIVE_INFINITY;
            int bestFallbackColor = -1;
            double bestFallbackScore = Double.POSITIVE_INFINITY;
            int scanMask = mask;
            while (scanMask != 0) {
                int c = Integer.numberOfTrailingZeros(scanMask);
                scanMask &= scanMask - 1;
                ConcurrentLinkedQueue<AreaRequest<?>> q = this.r1Queues[c];
                AreaRequest<?> head = q.peek();
                if (head == null) {
                    clearR1BitIfEmpty(c, q);
                    continue;
                }
                double eff = LookAhead.computeEffectiveDistanceWithHeading(
                        pcx, pcz, hx, hz, bias, head.chunkX, head.chunkZ);
                long centerKey = (((long) head.chunkX) << 32) | (head.chunkZ & 0xFFFFFFFFL);
                if (this.stripes[stripeIndex(centerKey)].ownedCount() == 0) {
                    if (eff < bestFreeScore) {
                        bestFreeScore = eff;
                        bestFreeColor = c;
                    }
                } else if (eff < bestFallbackScore) {
                    bestFallbackScore = eff;
                    bestFallbackColor = c;
                }
            }
            int chosen = bestFreeColor >= 0 ? bestFreeColor : bestFallbackColor;
            if (chosen >= 0) {
                ConcurrentLinkedQueue<AreaRequest<?>> q = this.r1Queues[chosen];
                AreaRequest<?> req = q.poll();
                if (req != null) {
                    this.activeR1Color = chosen;
                    if (q.isEmpty()) {
                        clearR1BitIfEmpty(chosen, q);
                    }
                    return req;
                }
                clearR1BitIfEmpty(chosen, q);
            }
        }
        int start = this.activeR1Color;
        int rotated = ((mask >>> start) | (mask << (R1_COLOR_COUNT - start))) & R1_ALL_BITS_MASK;
        int fallbackColor = -1;
        while (rotated != 0) {
            int offset = Integer.numberOfTrailingZeros(rotated);
            rotated &= rotated - 1;
            int c = start + offset;
            if (c >= R1_COLOR_COUNT) {
                c -= R1_COLOR_COUNT;
            }
            ConcurrentLinkedQueue<AreaRequest<?>> q = this.r1Queues[c];
            if (offset == 0) {
                AreaRequest<?> req = q.poll();
                if (req != null) {
                    this.activeR1Color = c;
                    if (q.isEmpty()) {
                        clearR1BitIfEmpty(c, q);
                    }
                    return req;
                }
                clearR1BitIfEmpty(c, q);
                continue;
            }
            AreaRequest<?> head = q.peek();
            if (head == null) {
                clearR1BitIfEmpty(c, q);
                continue;
            }
            long centerKey = (((long) head.chunkX) << 32) | (head.chunkZ & 0xFFFFFFFFL);
            if (this.stripes[stripeIndex(centerKey)].ownedCount() == 0) {
                AreaRequest<?> req = q.poll();
                if (req != null) {
                    this.activeR1Color = c;
                    if (q.isEmpty()) {
                        clearR1BitIfEmpty(c, q);
                    }
                    return req;
                }
                clearR1BitIfEmpty(c, q);
                continue;
            }
            if (fallbackColor < 0) {
                fallbackColor = c;
            }
        }
        if (fallbackColor >= 0) {
            ConcurrentLinkedQueue<AreaRequest<?>> q = this.r1Queues[fallbackColor];
            AreaRequest<?> req = q.poll();
            if (req != null) {
                this.activeR1Color = fallbackColor;
                if (q.isEmpty()) {
                    clearR1BitIfEmpty(fallbackColor, q);
                }
                return req;
            }
            clearR1BitIfEmpty(fallbackColor, q);
        }
        return null;
    }

    private static AreaRequest<?> pollBand(RadiusBand band) {
        if (band.queued.get() <= 0) {
            return null;
        }
        int count = band.colorCount;
        int start = band.activeColor;
        for (int offset = 0; offset < count; offset++) {
            int c = (start + offset) % count;
            AreaRequest<?> req = band.queues[c].poll();
            if (req != null) {
                band.queued.decrementAndGet();
                band.activeColor = c;
                return req;
            }
        }
        return null;
    }

    private AreaRequest<?> pollNextChromatic(int allowedMask) {
        RadiusBand[] extras = this.extraBands;
        if (extras == null) {
            return pollR1(allowedMask);
        }
        int totalBands = extras.length + 1;
        int startBand = this.activeBandIdx % totalBands;
        for (int off = 0; off < totalBands; off++) {
            int bIdx = (startBand + off) % totalBands;
            AreaRequest<?> req = (bIdx == 0) ? pollR1(allowedMask) : pollBand(extras[bIdx - 1]);
            if (req != null) {
                this.activeBandIdx = bIdx;
                return req;
            }
        }
        return null;
    }

    private boolean tryClaimPermit() {
        while (true) {
            int cur = this.activeDispatched.get();
            int limit = maxConcurrentFeatures();
            if (cur >= limit) {
                return false;
            }
            if (this.activeDispatched.compareAndSet(cur, cur + 1)) {
                return true;
            }
        }
    }

    public <T> CompletableFuture<T> executeAsync(int chunkX, int chunkZ, Supplier<T> work, Executor executor) {
        return executeAsync(chunkX, chunkZ, 1, work, executor);
    }

    public <T> CompletableFuture<T> executeAsync(
            int chunkX,
            int chunkZ,
            int writeRadius,
            Supplier<T> work,
            Executor executor
    ) {
        int r = Math.max(1, writeRadius);
        RadiusBand band = (r == 1) ? null : getOrCreateBand(r);
        int color = (r == 1) ? chromaticColor(chunkX, chunkZ) : chromaticColor(chunkX, chunkZ, r);
        CompletableFuture<T> future = new CompletableFuture<>();
        AreaRequest<T> req = new AreaRequest<>(this, chunkX, chunkZ, r, color, band, work, executor, future);

        if (tryClaimPermit()) {
            int acquireRes = tryAcquireAllOrPark(req);
            if (acquireRes == ACQUIRE_OK) {
                this.immediateAdmits.increment();
                dispatchOwned(req);
            } else {
                this.activeDispatched.decrementAndGet();
                if (hasAnyReady() && (acquireRes != ACQUIRE_CONTENTION_REENQUEUED || this.activeDispatched.get() == 0)) {
                    triggerPump();
                }
            }
        } else {
            if (req.wasPending.compareAndSet(false, true)) {
                this.pendingTasks.incrementAndGet();
                this.deferredAdmits.increment();
            }
            enqueueReady(req);
            triggerPump();
        }
        return future;
    }

    public <T> CompletableFuture<T> executeAsyncFuture(
            int chunkX,
            int chunkZ,
            int writeRadius,
            Supplier<CompletableFuture<T>> asyncWork,
            Executor executor
    ) {
        int r = Math.max(1, writeRadius);
        RadiusBand band = (r == 1) ? null : getOrCreateBand(r);
        int color = (r == 1) ? chromaticColor(chunkX, chunkZ) : chromaticColor(chunkX, chunkZ, r);
        CompletableFuture<T> future = new CompletableFuture<>();
        AreaRequest<T> req = new AreaRequest<>(this, chunkX, chunkZ, r, color, band, asyncWork, executor, future, true);

        if (tryClaimPermit()) {
            int acquireRes = tryAcquireAllOrPark(req);
            if (acquireRes == ACQUIRE_OK) {
                this.immediateAdmits.increment();
                dispatchOwned(req);
            } else {
                this.activeDispatched.decrementAndGet();
                if (hasAnyReady() && (acquireRes != ACQUIRE_CONTENTION_REENQUEUED || this.activeDispatched.get() == 0)) {
                    triggerPump();
                }
            }
        } else {
            if (req.wasPending.compareAndSet(false, true)) {
                this.pendingTasks.incrementAndGet();
                this.deferredAdmits.increment();
            }
            enqueueReady(req);
            triggerPump();
        }
        return future;
    }

    private static final int ACQUIRE_OK = 0;
    private static final int ACQUIRE_PARKED = 1;
    private static final int ACQUIRE_CONTENTION_REENQUEUED = 2;

    private int tryAcquireAllOrPark(AreaRequest<?> req) {
        AcquireScratch scratch = ACQUIRE_SCRATCH.get();
        int cx = req.chunkX;
        int cz = req.chunkZ;
        int r = req.writeRadius;
        int side = (r << 1) + 1;
        int cellCount = side * side;
        scratch.ensureCapacity(cellCount);

        long[] keys = scratch.keys;
        int[] stripeIds = scratch.stripes;
        int k = 0;
        for (int x = cx - r; x <= cx + r; x++) {
            long hi = ((long) x) << 32;
            for (int z = cz - r; z <= cz + r; z++) {
                long key = hi | (z & 0xFFFFFFFFL);
                keys[k] = key;
                stripeIds[k] = stripeIndex(key);
                k++;
            }
        }

        // Acquire one stripe monitor at a time to eliminate multi-lock convoying at 8-16T.
        for (int attempt = 0; attempt < MAX_ACQUIRE_ATTEMPTS; attempt++) {
            int acquiredCount = 0;
            long blockerKey = 0L;
            CellStripe blockerStripe = null;

            for (int i = 0; i < cellCount; i++) {
                long key = keys[i];
                CellStripe stripe = this.stripes[stripeIds[i]];
                synchronized (stripe) {
                    int slot = stripe.findSlot(key);
                    if (slot < 0) {
                        stripe.insertOwned(key, req);
                        acquiredCount++;
                    } else if (acquiredCount == 0) {
                        if (req.wasPending.compareAndSet(false, true)) {
                            this.pendingTasks.incrementAndGet();
                            this.deferredAdmits.increment();
                        }
                        stripe.addWaiter(slot, req);
                        return ACQUIRE_PARKED;
                    } else {
                        blockerKey = key;
                        blockerStripe = stripe;
                        break;
                    }
                }
            }

            if (blockerStripe == null) {
                return ACQUIRE_OK;
            }

            releaseKeys(req, keys, stripeIds, acquiredCount);
            if (parkOnBlocker(req, blockerKey, blockerStripe)) {
                return ACQUIRE_PARKED;
            }
        }

        if (req.wasPending.compareAndSet(false, true)) {
            this.pendingTasks.incrementAndGet();
            this.deferredAdmits.increment();
        }
        enqueueReady(req);
        return ACQUIRE_CONTENTION_REENQUEUED;
    }

    private boolean parkOnBlocker(AreaRequest<?> req, long blockerKey, CellStripe stripe) {
        synchronized (stripe) {
            int slot = stripe.findSlot(blockerKey);
            if (slot < 0) {
                return false;
            }
            if (req.wasPending.compareAndSet(false, true)) {
                this.pendingTasks.incrementAndGet();
                this.deferredAdmits.increment();
            }
            stripe.addWaiter(slot, req);
            return true;
        }
    }

    // Non-blocking stage-boundary fence so INITIALIZE_LIGHT never scans a chunk while a neighbor's
    // FEATURES task still holds write ownership of that cell.
    public CompletableFuture<Void> whenCellFree(int chunkX, int chunkZ) {
        long key = (((long) chunkX) << 32) | (chunkZ & 0xFFFFFFFFL);
        CellStripe stripe = this.stripes[stripeIndex(key)];
        if (stripe.ownedCount() == 0) {
            return COMPLETED;
        }
        synchronized (stripe) {
            int slot = stripe.findSlot(key);
            if (slot < 0) {
                return COMPLETED;
            }
            CompletableFuture<Void> fence = new CompletableFuture<>();
            stripe.addFence(slot, fence);
            return fence;
        }
    }

    // Exclusive radius-0 single-cell lock for INITIALIZE_LIGHT so no neighbor FEATURES task can
    // write into (chunkX, chunkZ) concurrently without consuming a FEATURES permit.
    public <T> CompletableFuture<T> executeSingleCellAsyncFuture(
            int chunkX,
            int chunkZ,
            Supplier<CompletableFuture<T>> asyncWork
    ) {
        long key = (((long) chunkX) << 32) | (chunkZ & 0xFFFFFFFFL);
        CellStripe stripe = this.stripes[stripeIndex(key)];
        AreaRequest<Void> owner = new AreaRequest<>(this, chunkX, chunkZ, 0, 0, null, null, null, null, false);
        CompletableFuture<Void> fence;
        synchronized (stripe) {
            int slot = stripe.findSlot(key);
            if (slot < 0) {
                stripe.insertOwned(key, owner);
                fence = null;
            } else {
                fence = new CompletableFuture<>();
                stripe.addFence(slot, fence);
            }
        }
        if (fence != null) {
            return fence.thenCompose(ignored -> executeSingleCellAsyncFuture(chunkX, chunkZ, asyncWork));
        }
        CompletableFuture<T> workFuture;
        try {
            workFuture = asyncWork.get();
        } catch (Throwable t) {
            releaseSingleCell(key, stripe, owner);
            CompletableFuture<T> failed = new CompletableFuture<>();
            failed.completeExceptionally(t);
            return failed;
        }
        if (workFuture == null) {
            releaseSingleCell(key, stripe, owner);
            return CompletableFuture.completedFuture(null);
        }
        if (workFuture.isDone()) {
            releaseSingleCell(key, stripe, owner);
            return workFuture;
        }
        return workFuture.whenComplete((r, e) -> releaseSingleCell(key, stripe, owner));
    }

    private void releaseSingleCell(long key, CellStripe stripe, AreaRequest<?> owner) {
        ArrayDeque<AreaRequest<?>> drained = null;
        ArrayDeque<CompletableFuture<Void>> drainedFences = null;
        synchronized (stripe) {
            int slot = stripe.findSlot(key);
            if (slot >= 0 && stripe.isOwner(slot, owner)) {
                drained = stripe.takeWaiters(slot);
                drainedFences = stripe.takeFences(slot);
                stripe.removeAt(slot);
            }
        }
        wakeWaiters(drained, drainedFences);
        if (hasAnyReady()) {
            triggerPump();
        }
    }

    private void releaseKeys(AreaRequest<?> req, long[] keys, int[] stripeIds, int count) {
        ArrayDeque<AreaRequest<?>> firstDrained = null;
        ArrayDeque<CompletableFuture<Void>> firstFences = null;

        for (int i = 0; i < count; i++) {
            CellStripe stripe = this.stripes[stripeIds[i]];
            ArrayDeque<AreaRequest<?>> drained = null;
            ArrayDeque<CompletableFuture<Void>> drainedFences = null;
            synchronized (stripe) {
                int slot = stripe.findSlot(keys[i]);
                if (slot >= 0 && stripe.isOwner(slot, req)) {
                    drained = stripe.takeWaiters(slot);
                    drainedFences = stripe.takeFences(slot);
                    stripe.removeAt(slot);
                }
            }
            if (drained != null && !drained.isEmpty()) {
                if (firstDrained == null) {
                    firstDrained = drained;
                } else {
                    while (!drained.isEmpty()) {
                        firstDrained.addLast(drained.pollFirst());
                    }
                }
            }
            if (drainedFences != null && !drainedFences.isEmpty()) {
                if (firstFences == null) {
                    firstFences = drainedFences;
                } else {
                    while (!drainedFences.isEmpty()) {
                        firstFences.addLast(drainedFences.pollFirst());
                    }
                }
            }
        }
        wakeWaiters(firstDrained, firstFences);
    }

    private void releaseCells(AreaRequest<?> req) {
        int cx = req.chunkX;
        int cz = req.chunkZ;
        int r = req.writeRadius;
        ArrayDeque<AreaRequest<?>> firstDrained = null;
        ArrayDeque<CompletableFuture<Void>> firstFences = null;

        for (int x = cx - r; x <= cx + r; x++) {
            long hi = ((long) x) << 32;
            for (int z = cz - r; z <= cz + r; z++) {
                long key = hi | (z & 0xFFFFFFFFL);
                CellStripe stripe = this.stripes[stripeIndex(key)];
                ArrayDeque<AreaRequest<?>> drained = null;
                ArrayDeque<CompletableFuture<Void>> drainedFences = null;
                synchronized (stripe) {
                    int slot = stripe.findSlot(key);
                    if (slot >= 0 && stripe.isOwner(slot, req)) {
                        drained = stripe.takeWaiters(slot);
                        drainedFences = stripe.takeFences(slot);
                        stripe.removeAt(slot);
                    }
                }
                if (drained != null && !drained.isEmpty()) {
                    if (firstDrained == null) {
                        firstDrained = drained;
                    } else {
                        while (!drained.isEmpty()) {
                            firstDrained.addLast(drained.pollFirst());
                        }
                    }
                }
                if (drainedFences != null && !drainedFences.isEmpty()) {
                    if (firstFences == null) {
                        firstFences = drainedFences;
                    } else {
                        while (!drainedFences.isEmpty()) {
                            firstFences.addLast(drainedFences.pollFirst());
                        }
                    }
                }
            }
        }
        wakeWaiters(firstDrained, firstFences);
    }

    private void wakeWaiters(
            ArrayDeque<AreaRequest<?>> firstDrained,
            ArrayDeque<CompletableFuture<Void>> firstFences
    ) {
        // Re-enqueue woken waiters and complete stage fences only after every cell of req is released.
        if (firstDrained != null) {
            while (!firstDrained.isEmpty()) {
                enqueueReady(firstDrained.pollFirst());
            }
        }
        if (firstFences != null) {
            while (!firstFences.isEmpty()) {
                firstFences.pollFirst().complete(null);
            }
        }
    }

    private void dispatchOwned(AreaRequest<?> req) {
        try {
            req.executor.execute(req);
        } catch (Throwable submitError) {
            this.completedTasks.increment();
            releaseCellsAndPump(req);
            req.future.completeExceptionally(submitError);
        }
    }

    public void pumpPending() {
        if (hasAnyReady()) {
            triggerPump();
        }
    }

    private void triggerPump() {
        // Race-free fast exit: releaseCellsAndPump decrements activeDispatched before reading
        // hasAnyReady(), and enqueueReady publishes the ready bit before calling triggerPump().
        if (this.activeDispatched.get() >= maxConcurrentFeatures() || !hasAnyReady()) {
            return;
        }
        if (this.pumpWip.getAndIncrement() != 0) {
            return;
        }
        int missed = 1;
        for (;;) {
            int misses = 0;
            int contentionRetries = 0;
            while (true) {
                int limit = maxConcurrentFeatures();
                int cur = this.activeDispatched.get();
                if (cur >= limit) {
                    break;
                }
                AreaRequest<?> next = pollNextChromatic(R1_ALL_BITS_MASK);
                if (next == null) {
                    break;
                }
                if (!this.activeDispatched.compareAndSet(cur, cur + 1)) {
                    enqueueReady(next);
                    continue;
                }
                int acquireRes = tryAcquireAllOrPark(next);
                if (acquireRes == ACQUIRE_OK) {
                    misses = 0;
                    contentionRetries = 0;
                    if (next.wasPending.compareAndSet(true, false)) {
                        this.pendingTasks.decrementAndGet();
                    }
                    dispatchOwned(next);
                } else {
                    this.activeDispatched.decrementAndGet();
                    if (acquireRes == ACQUIRE_CONTENTION_REENQUEUED) {
                        if (this.activeDispatched.get() == 0 && hasAnyReady()) {
                            if (++contentionRetries < 8) {
                                continue;
                            }
                            if (next.executor != null) {
                                try {
                                    next.executor.execute(this::pumpPending);
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                        break;
                    }
                    if (next.band == null) {
                        this.activeR1Color = (next.color + 1) % R1_COLOR_COUNT;
                    } else {
                        next.band.activeColor = (next.color + 1) % next.band.colorCount;
                    }
                    if (++misses >= 32) {
                        if (this.activeDispatched.get() == 0 && hasAnyReady() && next.executor != null) {
                            try {
                                next.executor.execute(this::pumpPending);
                            } catch (Throwable ignored) {
                            }
                        }
                        break;
                    }
                }
            }
            missed = this.pumpWip.addAndGet(-missed);
            if (missed == 0) {
                return;
            }
        }
    }

    private void releaseCellsAndPump(AreaRequest<?> req) {
        releaseCells(req);
        this.activeDispatched.decrementAndGet();
        if (req.executor != null && TaskQueue.hasQueuedWork() && TaskQueue.inFlightCount() == 0) {
            TaskQueue.onFeatureReleased(req.executor);
        }
        if (hasAnyReady()) {
            triggerPump();
        }
        if (req.executor != null && TaskQueue.hasQueuedWork()) {
            TaskQueue.onFeatureReleased(req.executor);
        }
    }

    public int activeOwnedChunkCells() {
        int total = 0;
        for (int i = 0; i < STRIPE_COUNT; i++) {
            total += this.stripes[i].ownedCount();
        }
        return total;
    }

    public int pendingCount() {
        return Math.max(0, this.pendingTasks.get());
    }

    public long immediateAdmits() {
        return this.immediateAdmits.sum();
    }

    public long deferredAdmits() {
        return this.deferredAdmits.sum();
    }

    public long completedTasks() {
        return this.completedTasks.sum();
    }
}
