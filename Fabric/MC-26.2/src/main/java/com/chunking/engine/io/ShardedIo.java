package com.chunking.engine.io;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.ThreadHints;
import com.chunking.engine.io.access.RawFrameReadAccess;
import com.chunking.engine.io.access.RegionStorageAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.StreamTagVisitor;
import net.minecraft.util.thread.PriorityConsecutiveExecutor;
import net.minecraft.util.thread.StrictQueue;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

// Region-sharded parallel disk I/O engine for dedicated servers and high-core clients. Routes each
// chunk (rx, rz) deterministically to one of S (power-of-2) independent shards via a bit-mixed hash
// masked with (S - 1). Because each .mca region file belongs to exactly one shard, region reads,
// writes, pending-write maps, and frame caches execute in parallel across Chunking-ShardedIO-* threads
// with zero cross-shard lock contention.
public final class ShardedIo {
    private static final Logger LOGGER = LoggerFactory.getLogger("Chunking");
    private static final int PRIO_FOREGROUND = 0;
    private static final int PRIO_SCAN = 1;
    private static final int PRIO_BACKGROUND = 2;
    private static final int PRIO_SHUTDOWN = 3;
    private static final int BG_DRAIN_BATCH = 4;
    private static final int BG_DRAIN_BATCH_BACKPRESSURE = 8;
    private static final int BG_BACKPRESSURE_THRESHOLD = 64;
    private static final int EMERGENCY_STORE_WRITE_THRESHOLD = 2048;

    private static final AtomicInteger THREAD_IDS = new AtomicInteger(1);
    private static final Object POOL_LOCK = new Object();
    private static volatile ExecutorService sharedIoPool;

    public static final class RawReadResult {
        public static final RawReadResult EMPTY = new RawReadResult(null, null);
        public final byte[] frame;
        public final CompoundTag tag;

        private RawReadResult(byte[] frame, CompoundTag tag) {
            this.frame = frame;
            this.tag = tag;
        }

        public boolean isEmpty() {
            return this.frame == null && this.tag == null;
        }

        public static RawReadResult ofFrame(byte[] frame) {
            return new RawReadResult(frame, null);
        }

        public static RawReadResult ofTag(CompoundTag tag) {
            return new RawReadResult(null, tag);
        }
    }

    private static final class PendingWrite {
        CompoundTag data;
        int coalescedCount = 1;
        final CompletableFuture<Void> result;
        List<CompletableFuture<Void>> extras;

        PendingWrite(CompoundTag data, CompletableFuture<Void> result) {
            this.data = data;
            this.result = result;
        }

        void addWaiter(CompletableFuture<Void> extra) {
            if (this.extras == null) {
                this.extras = new ArrayList<>(2);
            }
            this.extras.add(extra);
        }

        void complete() {
            this.result.complete(null);
            if (this.extras != null) {
                for (int i = 0, n = this.extras.size(); i < n; i++) {
                    this.extras.get(i).complete(null);
                }
            }
        }

        void completeExceptionally(Throwable t) {
            this.result.completeExceptionally(t);
            if (this.extras != null) {
                for (int i = 0, n = this.extras.size(); i < n; i++) {
                    this.extras.get(i).completeExceptionally(t);
                }
            }
        }
    }

    private static final class Shard {
        final RegionFileStorage storage;
        final PriorityConsecutiveExecutor executor;
        final LinkedHashMap<ChunkPos, PendingWrite> pendingWrites = new LinkedHashMap<>();
        final ConcurrentHashMap<Long, AtomicInteger> inflightWriteCounts = new ConcurrentHashMap<>(64);
        final ConcurrentHashMap<Long, Boolean> knownRegions = new ConcurrentHashMap<>(64);
        final AtomicInteger activeOps = new AtomicInteger();
        final FrameCache frameCache;
        boolean storeScheduled;
        volatile boolean flushing;

        Shard(RegionFileStorage storage, PriorityConsecutiveExecutor executor, int frameCacheCap) {
            this.storage = storage;
            this.executor = executor;
            this.frameCache = frameCacheCap > 0 ? FrameCache.createUnsynchronized(frameCacheCap) : null;
        }
    }

    private final Path folder;
    private final Shard[] shards;
    private final int shardMask;
    private final RegionMask writtenChunks = new RegionMask(64);
    private final AtomicBoolean closeStarted = new AtomicBoolean();
    private volatile boolean closed;

    private static long mix64(long z) {
        z += 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static int roundDownPow2(int n) {
        int bit = Integer.highestOneBit(n);
        return bit > 0 ? bit : 1;
    }

    public ShardedIo(
            RegionStorageInfo info,
            Path folder,
            boolean sync,
            RegionFileStorage primaryStorage
    ) {
        int cpus = Runtime.getRuntime().availableProcessors();
        long maxHeapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L);
        boolean isClient = ModConfig.isClientEnvironment();
        boolean lowHeap = maxHeapMb <= 2560L;
        int maxShards = lowHeap ? 4 : (cpus >= 48 ? 32 : (cpus >= 20 ? 16 : 8));
        int defaultShards = isClient
                ? roundDownPow2(Math.max(2, Math.min(4, cpus / 4)))
                : Math.max(2, Math.min(maxShards, cpus / 3));
        int requestedShards = Integer.getInteger("chunking.io_shards", defaultShards);
        int count = roundDownPow2(Math.max(2, Math.min(maxShards, requestedShards)));
        int defaultFrameCap = isClient ? 128 : (lowHeap ? 512 : 2_048);
        int totalFrameCap = Integer.getInteger("chunking.io_frame_cache", defaultFrameCap);
        int minPerShardCap = (isClient || lowHeap) ? 32 : 128;
        int perShardCap = totalFrameCap > 0 ? Math.max(minPerShardCap, totalFrameCap / count) : 0;
        ExecutorService pool = sharedPool(count);
        this.folder = folder;
        this.shards = new Shard[count];
        this.shardMask = count - 1;
        int perShardRegionCache = Math.max(32, 256 / count);
        for (int i = 0; i < count; i++) {
            RegionFileStorage storage = (i == 0) ? primaryStorage : new RegionFileStorage(info, folder, sync);
            if ((Object) storage instanceof RegionStorageAccess access) {
                access.chunking$setMaxRegionCacheSize(perShardRegionCache);
            }
            PriorityConsecutiveExecutor exec = new PriorityConsecutiveExecutor(4, pool, info.type() + "-S" + i);
            this.shards[i] = new Shard(storage, exec, perShardCap);
        }
    }

    private static ExecutorService sharedPool(int minThreads) {
        ExecutorService exec = sharedIoPool;
        if (exec == null) {
            synchronized (POOL_LOCK) {
                exec = sharedIoPool;
                if (exec == null) {
                    boolean isClient = ModConfig.isClientEnvironment();
                    int cpus = Runtime.getRuntime().availableProcessors();
                    int maxPoolThreads = cpus >= 48 ? 32 : (cpus >= 20 ? 16 : 8);
                    int threads = isClient
                            ? Math.max(2, Math.min(minThreads, 4))
                            : Math.max(minThreads, Math.min(maxPoolThreads, Math.max(4, cpus / 4)));
                    exec = Executors.newFixedThreadPool(threads, r -> {
                        Thread t = new Thread(() -> {
                            if (!isClient) {
                                ThreadHints.preferBackgroundECoreCurrentThread();
                            }
                            r.run();
                        }, "Chunking-ShardedIO-" + THREAD_IDS.getAndIncrement());
                        t.setDaemon(true);
                        t.setPriority(com.chunking.engine.scheduler.WorkerPool.workerThreadPriority(isClient));
                        return t;
                    });
                    sharedIoPool = exec;
                }
            }
        }
        return exec;
    }

    public int shardCount() {
        return this.shards.length;
    }

    private Shard shardFor(int rx, int rz) {
        int h = (rx * 0x9E3779B9) ^ (rz * 0x85EBCA6B);
        h ^= (h >>> 16);
        return this.shards[h & this.shardMask];
    }

    public CompletableFuture<Void> store(
            ChunkPos pos,
            Supplier<CompoundTag> dataSupplier,
            AtomicBoolean shutdownRequested
    ) {
        if (this.closed || shutdownRequested.get()) {
            return CompletableFuture.completedFuture(null);
        }
        int rx = pos.getRegionX();
        int rz = pos.getRegionZ();
        Shard shard = shardFor(rx, rz);
        Long regionKey = Long.valueOf(mix64(ChunkPos.pack(rx, rz)));
        if (shard.knownRegions.get(regionKey) != Boolean.TRUE) {
            shard.knownRegions.put(regionKey, Boolean.TRUE);
        }
        this.writtenChunks.add(pos.x(), pos.z());
        CompletableFuture<Void> outer = new CompletableFuture<>();
        shard.activeOps.incrementAndGet();
        try {
            if (this.closed || shutdownRequested.get()) {
                return CompletableFuture.completedFuture(null);
            }
            long packedPos = mix64(pos.pack());
            shard.inflightWriteCounts.computeIfAbsent(packedPos, k -> new AtomicInteger()).incrementAndGet();
            try {
                shard.executor.schedule(new StrictQueue.RunnableWithPriority(PRIO_FOREGROUND, () -> {
                    // Do NOT drop already-accepted writes if shutdownRequested flips before this
                    // PRIO_FOREGROUND task executes; PRIO_SHUTDOWN drains after all PRIO_FOREGROUND tasks.
                    try {
                        CompoundTag tag = dataSupplier.get();
                        PendingWrite existing = shard.pendingWrites.get(pos);
                        if (existing != null) {
                            existing.data = tag;
                            existing.coalescedCount++;
                            existing.addWaiter(outer);
                        } else {
                            shard.pendingWrites.put(pos, new PendingWrite(tag, outer));
                        }
                        if (shard.pendingWrites.size() > EMERGENCY_STORE_WRITE_THRESHOLD) {
                            storeOnePending(shard);
                        }
                        tellStorePending(shard, shutdownRequested);
                    } catch (Throwable t) {
                        decrementInflightWrite(shard, packedPos, 1);
                        outer.completeExceptionally(t);
                    }
                }));
            } catch (Throwable t) {
                decrementInflightWrite(shard, packedPos, 1);
                throw t;
            }
        } finally {
            shard.activeOps.decrementAndGet();
        }
        return outer;
    }

    public CompletableFuture<RawReadResult> loadRawAsync(ChunkPos pos, AtomicBoolean shutdownRequested) {
        if (this.closed || shutdownRequested.get()) {
            return CompletableFuture.completedFuture(RawReadResult.EMPTY);
        }
        Shard shard = shardFor(pos.getRegionX(), pos.getRegionZ());
        CompletableFuture<RawReadResult> future = new CompletableFuture<>();
        shard.activeOps.incrementAndGet();
        try {
            if (this.closed || shutdownRequested.get()) {
                return CompletableFuture.completedFuture(RawReadResult.EMPTY);
            }
            shard.executor.schedule(new StrictQueue.RunnableWithPriority(PRIO_FOREGROUND, () -> {
                if (shutdownRequested.get()) {
                    future.complete(RawReadResult.EMPTY);
                    return;
                }
                try {
                    future.complete(readRawOnShardThread(shard, pos));
                } catch (Throwable t) {
                    LOGGER.warn("Failed to read chunk {} on sharded I/O", pos, t);
                    future.completeExceptionally(t);
                } finally {
                    tellStorePending(shard, shutdownRequested);
                }
            }));
        } finally {
            shard.activeOps.decrementAndGet();
        }
        return future;
    }

    private static RawReadResult readRawOnShardThread(Shard shard, ChunkPos pos) throws IOException {
        PendingWrite pending = shard.pendingWrites.get(pos);
        if (pending != null) {
            CompoundTag rawTag = pending.data;
            if (rawTag == null) {
                return RawReadResult.EMPTY;
            }
            byte[] preEncoded = EncodedCache.extractPreEncodedFrame(rawTag);
            if (preEncoded != null) {
                return RawReadResult.ofFrame(preEncoded);
            }
            return RawReadResult.ofTag(rawTag.copy());
        }
        long packed = pos.pack();
        if (shard.frameCache != null) {
            byte[] cached = shard.frameCache.get(packed);
            if (cached != null) {
                return RawReadResult.ofFrame(cached);
            }
        }
        if ((Object) shard.storage instanceof RawFrameReadAccess rawAccess) {
            byte[] diskFrame = rawAccess.chunking$readRawDeflateFrame(pos);
            if (diskFrame == RawFrameReadAccess.EMPTY_ABSENT_FRAME) {
                return RawReadResult.EMPTY;
            }
            if (diskFrame != null) {
                if (shard.frameCache != null) {
                    shard.frameCache.put(packed, diskFrame);
                }
                return RawReadResult.ofFrame(diskFrame);
            }
        }
        CompoundTag tag = shard.storage.read(pos);
        return tag != null ? RawReadResult.ofTag(tag) : RawReadResult.EMPTY;
    }

    public CompletableFuture<Void> scanChunk(
            ChunkPos pos,
            StreamTagVisitor visitor,
            AtomicBoolean shutdownRequested
    ) {
        if (this.closed || shutdownRequested.get()) {
            return CompletableFuture.completedFuture(null);
        }
        Shard shard = shardFor(pos.getRegionX(), pos.getRegionZ());
        CompletableFuture<Void> future = new CompletableFuture<>();
        shard.activeOps.incrementAndGet();
        try {
            if (this.closed || shutdownRequested.get()) {
                return CompletableFuture.completedFuture(null);
            }
            shard.executor.schedule(new StrictQueue.RunnableWithPriority(PRIO_SCAN, () -> {
                if (shutdownRequested.get()) {
                    future.complete(null);
                    return;
                }
                try {
                    PendingWrite pending = shard.pendingWrites.get(pos);
                    if (pending != null) {
                        if (pending.data != null) {
                            EncodedCache.unwrapIfPreEncoded(pending.data).acceptAsRoot(visitor);
                        }
                        future.complete(null);
                        return;
                    }
                    shard.storage.scanChunk(pos, visitor);
                    future.complete(null);
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            }));
        } finally {
            shard.activeOps.decrementAndGet();
        }
        return future;
    }

    public CompletableFuture<Void> synchronize(boolean flush, AtomicBoolean shutdownRequested) {
        if (this.closed || shutdownRequested.get()) {
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<?>[] shardFutures = new CompletableFuture<?>[this.shards.length];
        for (int i = 0; i < this.shards.length; i++) {
            final Shard shard = this.shards[i];
            CompletableFuture<Void> shardSync = new CompletableFuture<>();
            shard.activeOps.incrementAndGet();
            try {
                if (this.closed || shutdownRequested.get()) {
                    shardSync.complete(null);
                } else {
                    shard.executor.schedule(new StrictQueue.RunnableWithPriority(PRIO_SCAN, () -> {
                        while (!shard.pendingWrites.isEmpty()) {
                            storeOnePending(shard);
                        }
                        if (flush) {
                            try {
                                shard.storage.flush();
                            } catch (Throwable t) {
                                shardSync.completeExceptionally(t);
                                return;
                            }
                        }
                        shardSync.complete(null);
                    }));
                }
            } finally {
                shard.activeOps.decrementAndGet();
            }
            shardFutures[i] = shardSync;
        }
        return CompletableFuture.allOf(shardFutures);
    }

    public boolean hasPreExistingRegionFile(int regionX, int regionZ) {
        Shard shard = shardFor(regionX, regionZ);
        return (Object) shard.storage instanceof RegionStorageAccess access
                && access.chunking$hasPreExistingRegionFile(regionX, regionZ);
    }

    public boolean hasRegionFileOnDisk(int regionX, int regionZ) {
        Shard shard = shardFor(regionX, regionZ);
        if (shard.knownRegions.get(Long.valueOf(mix64(ChunkPos.pack(regionX, regionZ)))) == Boolean.TRUE) {
            return true;
        }
        return (Object) shard.storage instanceof RegionStorageAccess access
                && access.chunking$hasRegionFileOnDisk(regionX, regionZ);
    }

    public boolean hasChunkInStorage(int chunkX, int chunkZ) {
        return this.writtenChunks.contains(chunkX, chunkZ)
                || hasPreExistingRegionFile(chunkX >> 5, chunkZ >> 5);
    }

    public boolean hasPendingWrite(ChunkPos pos) {
        Shard shard = shardFor(pos.getRegionX(), pos.getRegionZ());
        AtomicInteger count = shard.inflightWriteCounts.get(mix64(pos.pack()));
        return count != null && count.get() > 0;
    }

    private static void decrementInflightWrite(Shard shard, long packedPos, int delta) {
        shard.inflightWriteCounts.computeIfPresent(packedPos, (k, count) ->
                count.addAndGet(-delta) <= 0 ? null : count);
    }

    public byte[] readRegionLocationHeader(int regionX, int regionZ) {
        Path dir = this.folder;
        if (dir == null) {
            return null;
        }
        Path file = dir.resolve("r." + regionX + "." + regionZ + ".mca");
        if (!java.nio.file.Files.exists(file)) {
            return null;
        }
        byte[] header = new byte[4096];
        try (java.nio.channels.SeekableByteChannel ch = java.nio.file.Files.newByteChannel(file)) {
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(header);
            int total = 0;
            while (buf.hasRemaining()) {
                int n = ch.read(buf);
                if (n < 0) {
                    break;
                }
                total += n;
            }
            return total >= 4096 ? header : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    private static void tellStorePending(Shard shard, AtomicBoolean shutdownRequested) {
        if (!shard.storeScheduled && !shard.pendingWrites.isEmpty() && !shutdownRequested.get()) {
            shard.storeScheduled = true;
            shard.executor.schedule(new StrictQueue.RunnableWithPriority(PRIO_BACKGROUND, () -> {
                shard.storeScheduled = false;
                if (!shutdownRequested.get()) {
                    int batch = shard.pendingWrites.size() > BG_BACKPRESSURE_THRESHOLD
                            ? BG_DRAIN_BATCH_BACKPRESSURE
                            : BG_DRAIN_BATCH;
                    int drained = 0;
                    while (drained < batch && !shard.pendingWrites.isEmpty() && !shutdownRequested.get()) {
                        storeOnePending(shard);
                        drained++;
                    }
                    if (!shard.pendingWrites.isEmpty() && !shutdownRequested.get()) {
                        tellStorePending(shard, shutdownRequested);
                    }
                }
            }));
        }
    }

    private static void storeOnePending(Shard shard) {
        Iterator<Map.Entry<ChunkPos, PendingWrite>> it = shard.pendingWrites.entrySet().iterator();
        if (!it.hasNext()) {
            return;
        }
        Map.Entry<ChunkPos, PendingWrite> entry = it.next();
        it.remove();
        runStore(shard, entry.getKey(), entry.getValue());
    }

    private static void runStore(Shard shard, ChunkPos pos, PendingWrite pw) {
        try {
            shard.storage.write(pos, pw.data);
            if (shard.frameCache != null) {
                long packed = pos.pack();
                if (pw.data == null) {
                    shard.frameCache.remove(packed);
                } else {
                    byte[] frame = EncodedCache.extractPreEncodedFrame(pw.data);
                    if (frame != null) {
                        shard.frameCache.put(packed, frame);
                    } else {
                        shard.frameCache.remove(packed);
                    }
                }
            }
            pw.complete();
        } catch (Throwable t) {
            LOGGER.error("Failed to store chunk {} on sharded I/O", pos, t);
            pw.completeExceptionally(t);
        } finally {
            decrementInflightWrite(shard, mix64(pos.pack()), pw.coalescedCount);
        }
    }

    public void close() throws IOException {
        if (!this.closeStarted.compareAndSet(false, true)) {
            return;
        }
        this.closed = true;
        // Dekker drain (bounded): wait for any caller that passed the `closed` check before it flipped
        // to finish calling `shard.executor.schedule(...)` before we enqueue PRIO_SHUTDOWN.
        long spinDeadline = System.nanoTime() + 2_000_000_000L;
        for (Shard shard : this.shards) {
            int spins = 0;
            while (shard.activeOps.get() > 0 && System.nanoTime() < spinDeadline) {
                if (++spins < 1024) {
                    Thread.onSpinWait();
                } else {
                    Thread.yield();
                }
            }
        }
        CompletableFuture<?>[] barriers = new CompletableFuture<?>[this.shards.length];
        IOException[] flushErrors = new IOException[this.shards.length];
        for (int i = 0; i < this.shards.length; i++) {
            final int idx = i;
            final Shard shard = this.shards[i];
            CompletableFuture<Void> barrier = new CompletableFuture<>();
            try {
                shard.executor.schedule(new StrictQueue.RunnableWithPriority(PRIO_SHUTDOWN, () -> {
                    try {
                        while (!shard.pendingWrites.isEmpty()) {
                            storeOnePending(shard);
                        }
                        try {
                            shard.flushing = true;
                            shard.storage.flush();
                        } catch (IOException e) {
                            flushErrors[idx] = e;
                        } finally {
                            shard.flushing = false;
                        }
                    } finally {
                        barrier.complete(null);
                    }
                }));
            } catch (Throwable t) {
                barrier.complete(null);
            }
            barriers[i] = barrier;
        }
        CompletableFuture<Void> allBarriers = CompletableFuture.allOf(barriers);
        long lastProgressNanos = System.nanoTime();
        int lastTotalPending = -1;
        boolean allCompleted = false;
        while (!allCompleted) {
            try {
                allBarriers.get(10L, java.util.concurrent.TimeUnit.SECONDS);
                allCompleted = true;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                LOGGER.warn("Interrupted while waiting for ShardedIo close flush barriers");
                break;
            } catch (java.util.concurrent.TimeoutException te) {
                int remainingShards = 0;
                int totalPending = 0;
                boolean anyFlushing = false;
                for (int i = 0; i < barriers.length; i++) {
                    if (!barriers[i].isDone()) {
                        remainingShards++;
                        totalPending += this.shards[i].inflightWriteCounts.size();
                        if (this.shards[i].flushing) {
                            anyFlushing = true;
                        }
                    }
                }
                if (remainingShards == 0) {
                    allCompleted = true;
                    break;
                }
                long now = System.nanoTime();
                if (lastTotalPending < 0 || totalPending < lastTotalPending) {
                    lastTotalPending = totalPending;
                    lastProgressNanos = now;
                }
                long stalledSeconds = (now - lastProgressNanos) / 1_000_000_000L;
                long stallLimitSeconds = anyFlushing ? 300L : 60L;
                LOGGER.warn(
                        "Waiting for ShardedIo close flush barriers: {} shard(s) remaining, ~{} pending write(s), flushing={}, stalled {}s/{}s",
                        remainingShards, totalPending, anyFlushing, stalledSeconds, stallLimitSeconds);
                if (stalledSeconds >= stallLimitSeconds) {
                    LOGGER.error(
                            "Aborting ShardedIo close flush wait after {}s with zero progress ({} shard(s) still flushing)",
                            stallLimitSeconds, remainingShards);
                    break;
                }
            } catch (Throwable err) {
                LOGGER.warn("Error waiting for ShardedIo close flush barriers", err);
                break;
            }
        }

        IOException firstError = null;
        for (IOException fe : flushErrors) {
            if (fe != null) {
                if (firstError == null) {
                    firstError = fe;
                } else {
                    firstError.addSuppressed(fe);
                }
            }
        }
        for (int i = 0; i < this.shards.length; i++) {
            Shard shard = this.shards[i];
            try {
                shard.executor.close();
            } catch (Throwable ignored) {
            }
            if (barriers[i].isDone()) {
                try {
                    shard.storage.close();
                } catch (IOException e) {
                    if (firstError == null) {
                        firstError = e;
                    } else {
                        firstError.addSuppressed(e);
                    }
                }
                if (shard.frameCache != null) {
                    shard.frameCache.clear();
                }
            } else {
                LOGGER.error("Skipping RegionFileStorage.close() for shard {} because flush barrier did not complete", i);
            }
        }
        if (firstError != null) {
            throw firstError;
        }
    }
}
