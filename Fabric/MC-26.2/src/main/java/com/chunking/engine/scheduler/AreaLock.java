package com.chunking.engine.scheduler;

import com.chunking.engine.base.config.ModConfig;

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

    private static final int STRIPE_SHIFT = 8;
    private static final int STRIPE_COUNT = 1 << STRIPE_SHIFT; // 256
    private static final int STRIPE_RIGHT_SHIFT = 64 - STRIPE_SHIFT;

    private static final ThreadLocal<AcquireScratch> ACQUIRE_SCRATCH =
            ThreadLocal.withInitial(AcquireScratch::new);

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

        ArrayDeque<AreaRequest<?>> releaseIfOwner(long key, AreaRequest<?> req) {
            int idx = findSlot(key);
            if (idx < 0 || this.owners[idx] != req) {
                return null;
            }
            ArrayDeque<AreaRequest<?>> drained = this.waiters[idx];
            removeAt(idx);
            return drained;
        }

        private void removeAt(int idx) {
            final long[] ks = this.keys;
            final AreaRequest<?>[] os = this.owners;
            final ArrayDeque<AreaRequest<?>>[] ws = this.waiters;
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
                    empty = scan;
                }
                scan = (scan + 1) & m;
            }
            ks[empty] = 0L;
            os[empty] = null;
            ws[empty] = null;
            this.size--;
        }

        @SuppressWarnings("unchecked")
        private void rehash(int newCap) {
            final long[] oldKs = this.keys;
            final AreaRequest<?>[] oldOs = this.owners;
            final ArrayDeque<AreaRequest<?>>[] oldWs = this.waiters;

            final long[] newKs = new long[newCap];
            final AreaRequest<?>[] newOs = new AreaRequest<?>[newCap];
            final ArrayDeque<AreaRequest<?>>[] newWs = new ArrayDeque[newCap];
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
            }
            this.keys = newKs;
            this.owners = newOs;
            this.waiters = newWs;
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
            this.executor = executor;
            this.future = future;
        }

        @Override
        public void run() {
            AreaLock lock = this.owner;
            try {
                T result = this.work.get();
                lock.completedTasks.increment();
                lock.releaseCellsAndPump(this);
                this.future.complete(result);
            } catch (Throwable t) {
                lock.completedTasks.increment();
                lock.releaseCellsAndPump(this);
                this.future.completeExceptionally(t);
            }
        }
    }

    private final CellStripe[] stripes;
    private final ConcurrentLinkedQueue<AreaRequest<?>>[] r1Queues;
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
        long h = (key ^ (key >>> 32)) * 0x9E3779B97F4A7C15L;
        return (int) (h >>> STRIPE_RIGHT_SHIFT);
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
        int limit = workers;
        if (TaskQueue.hasQueuedWork()) {
            int reserved = TaskQueue.reservedUpstreamWorkers(workers);
            // Soften upstream reservation on wide pools (e.g. 16T) so features aren't
            // needlessly capped to 12/16 workers when upstream queues are shallow.
            int softReserved = (workers >= 12)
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
            int c = req.color;
            this.r1Queues[c].offer(req);
            setR1Bit(c);
            return;
        }
        band.queues[req.color].offer(req);
        band.queued.incrementAndGet();
    }

    private boolean hasAnyReady() {
        if (this.r1NonEmptyMask.get() != 0) {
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

    private AreaRequest<?> pollR1() {
        int mask = this.r1NonEmptyMask.get();
        if (mask == 0) {
            return null;
        }
        int start = this.activeR1Color;
        int rotated = ((mask >>> start) | (mask << (R1_COLOR_COUNT - start))) & R1_ALL_BITS_MASK;
        while (rotated != 0) {
            int offset = Integer.numberOfTrailingZeros(rotated);
            rotated &= rotated - 1;
            int c = start + offset;
            if (c >= R1_COLOR_COUNT) {
                c -= R1_COLOR_COUNT;
            }
            ConcurrentLinkedQueue<AreaRequest<?>> q = this.r1Queues[c];
            AreaRequest<?> req = q.poll();
            if (req != null) {
                this.activeR1Color = c;
                if (q.isEmpty()) {
                    clearR1BitIfEmpty(c, q);
                }
                return req;
            }
            clearR1BitIfEmpty(c, q);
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

    private AreaRequest<?> pollNextChromatic() {
        RadiusBand[] extras = this.extraBands;
        if (extras == null) {
            return pollR1();
        }
        int totalBands = extras.length + 1;
        int startBand = this.activeBandIdx % totalBands;
        for (int off = 0; off < totalBands; off++) {
            int bIdx = (startBand + off) % totalBands;
            AreaRequest<?> req = (bIdx == 0) ? pollR1() : pollBand(extras[bIdx - 1]);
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
            if (tryAcquireAllOrPark(req)) {
                this.immediateAdmits.increment();
                dispatchOwned(req);
            } else {
                this.activeDispatched.decrementAndGet();
                if (hasAnyReady()) {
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

    private boolean tryAcquireAllOrPark(AreaRequest<?> req) {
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
                        return false;
                    } else {
                        blockerKey = key;
                        blockerStripe = stripe;
                        break;
                    }
                }
            }

            if (blockerStripe == null) {
                return true;
            }

            releaseKeys(req, keys, stripeIds, acquiredCount);
            if (parkOnBlocker(req, blockerKey, blockerStripe)) {
                return false;
            }
        }

        if (req.wasPending.compareAndSet(false, true)) {
            this.pendingTasks.incrementAndGet();
            this.deferredAdmits.increment();
        }
        enqueueReady(req);
        return false;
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

    private void releaseKeys(AreaRequest<?> req, long[] keys, int[] stripeIds, int count) {
        ArrayDeque<AreaRequest<?>> firstDrained = null;
        ArrayList<AreaRequest<?>> extraWoken = null;

        for (int i = 0; i < count; i++) {
            CellStripe stripe = this.stripes[stripeIds[i]];
            ArrayDeque<AreaRequest<?>> drained;
            synchronized (stripe) {
                drained = stripe.releaseIfOwner(keys[i], req);
            }
            if (drained != null && !drained.isEmpty()) {
                if (firstDrained == null) {
                    firstDrained = drained;
                } else {
                    if (extraWoken == null) {
                        extraWoken = new ArrayList<>(drained.size());
                    }
                    while (!drained.isEmpty()) {
                        extraWoken.add(drained.pollFirst());
                    }
                }
            }
        }
        wakeWaiters(firstDrained, extraWoken);
    }

    private void releaseCells(AreaRequest<?> req) {
        int cx = req.chunkX;
        int cz = req.chunkZ;
        int r = req.writeRadius;
        ArrayDeque<AreaRequest<?>> firstDrained = null;
        ArrayList<AreaRequest<?>> extraWoken = null;

        for (int x = cx - r; x <= cx + r; x++) {
            long hi = ((long) x) << 32;
            for (int z = cz - r; z <= cz + r; z++) {
                long key = hi | (z & 0xFFFFFFFFL);
                CellStripe stripe = this.stripes[stripeIndex(key)];
                ArrayDeque<AreaRequest<?>> drained;
                synchronized (stripe) {
                    drained = stripe.releaseIfOwner(key, req);
                }
                if (drained != null && !drained.isEmpty()) {
                    if (firstDrained == null) {
                        firstDrained = drained;
                    } else {
                        if (extraWoken == null) {
                            extraWoken = new ArrayList<>(drained.size());
                        }
                        while (!drained.isEmpty()) {
                            extraWoken.add(drained.pollFirst());
                        }
                    }
                }
            }
        }
        wakeWaiters(firstDrained, extraWoken);
    }

    private void wakeWaiters(ArrayDeque<AreaRequest<?>> firstDrained, ArrayList<AreaRequest<?>> extraWoken) {
        // Re-enqueue woken waiters only after every cell of req has been released.
        if (firstDrained != null) {
            while (!firstDrained.isEmpty()) {
                enqueueReady(firstDrained.pollFirst());
            }
        }
        if (extraWoken != null) {
            for (int i = 0; i < extraWoken.size(); i++) {
                enqueueReady(extraWoken.get(i));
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
        if (this.pumpWip.getAndIncrement() != 0) {
            return;
        }
        int missed = 1;
        for (;;) {
            while (true) {
                int limit = maxConcurrentFeatures();
                int cur = this.activeDispatched.get();
                if (cur >= limit) {
                    break;
                }
                AreaRequest<?> next = pollNextChromatic();
                if (next == null) {
                    break;
                }
                if (!this.activeDispatched.compareAndSet(cur, cur + 1)) {
                    enqueueReady(next);
                    continue;
                }
                if (tryAcquireAllOrPark(next)) {
                    if (next.wasPending.compareAndSet(true, false)) {
                        this.pendingTasks.decrementAndGet();
                    }
                    dispatchOwned(next);
                } else {
                    this.activeDispatched.decrementAndGet();
                    if (next.band == null) {
                        this.activeR1Color = (next.color + 1) % R1_COLOR_COUNT;
                    } else {
                        next.band.activeColor = (next.color + 1) % next.band.colorCount;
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
