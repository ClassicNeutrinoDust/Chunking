package com.chunking.engine.io;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.scheduler.FrameGuard;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLongArray;

// 3-tier bounded per-dimension cache of recently serialized SerializableChunkData snapshots. Separates
// tiny early-status ProtoChunk snapshots (lightProtoMap, <= STRUCTURE_REFERENCES), heavier partial
// ProtoChunk snapshots (heavyProtoMap, BIOMES..INITIALIZE_LIGHT), and completed FULL chunk snapshots
// (fullMap) under independent locks using primitive-key FastUtil LRU maps. Dynamically tightens cache
// bounds and Old Gen eviction thresholds when active client rendering is detected (4 GB runClient
// heaps) while preserving full capacities on dedicated servers.
public final class RecentChunks {
    public record Entry(SerializableChunkData data, CompletableFuture<Void> serializeDone) {}

    public record LoadResult(
            SerializableChunkData data,
            CompletableFuture<Void> serializeDone,
            boolean cloneRequired
    ) {}

    private static final MemoryPoolMXBean OLD_GEN_POOL = findOldGenPool();
    private static final int MAX_HEAVY_PROTO_CAP = 384;
    private static final int MAX_FULL_CAP = 128;
    private static final int CLIENT_LIGHT_PROTO_CAP = 1024;
    private static final int CLIENT_HEAVY_PROTO_CAP = 96;
    private static final int CLIENT_FULL_CAP = 32;

    private final int maxLightProtoEntries;
    private final int maxHeavyProtoEntries;
    private final int maxFullEntries;
    private volatile int effectiveLightProtoCap;
    private volatile int effectiveHeavyProtoCap;
    private volatile int effectiveFullCap;
    private final Object lightProtoLock = new Object();
    private final Object protoLock = new Object();
    private final Object fullLock = new Object();
    private final Long2ObjectLinkedOpenHashMap<Entry> lightProtoMap;
    private final Long2ObjectLinkedOpenHashMap<Entry> heavyProtoMap;
    private final Long2ObjectLinkedOpenHashMap<Entry> fullMap;
    private static final int TIER_NONE = 0;
    private static final int TIER_LIGHT = 1;
    private static final int TIER_HEAVY = 2;
    private static final int TIER_FULL = 3;
    private static final int PRESSURE_CHECK_MASK = 31;
    private static final ThreadLocal<int[]> PRESSURE_TICK_TL = ThreadLocal.withInitial(() -> new int[1]);

    private static final class TierHints {
        private static final int LONGS_PER_REGION = 32;
        private static final java.util.concurrent.atomic.AtomicLong INSTANCE_SEQ =
                new java.util.concurrent.atomic.AtomicLong();
        private static final ThreadLocal<LastRegion> LAST_TL = ThreadLocal.withInitial(LastRegion::new);
        private final long instanceId = INSTANCE_SEQ.incrementAndGet();
        private final ConcurrentHashMap<Long, AtomicLongArray> regions = new ConcurrentHashMap<>(64);
        private volatile int clearEpoch;

        private static final class LastRegion {
            long ownerId;
            long key = Long.MIN_VALUE;
            int epoch;
            AtomicLongArray arr;
        }

        private AtomicLongArray region(int rx, int rz, boolean create) {
            long rk = (((long) rx) << 32) | (rz & 0xFFFFFFFFL);
            int epoch = this.clearEpoch;
            LastRegion last = LAST_TL.get();
            if (last.arr != null && last.ownerId == this.instanceId && last.key == rk && last.epoch == epoch) {
                return last.arr;
            }
            Long key = Long.valueOf(rk);
            AtomicLongArray arr = this.regions.get(key);
            if (arr == null && create) {
                arr = this.regions.computeIfAbsent(key, k -> new AtomicLongArray(LONGS_PER_REGION));
            }
            if (arr != null) {
                last.ownerId = this.instanceId;
                last.key = rk;
                last.epoch = epoch;
                last.arr = arr;
            }
            return arr;
        }

        int get(long packedPos) {
            int cx = ChunkPos.getX(packedPos);
            int cz = ChunkPos.getZ(packedPos);
            AtomicLongArray arr = region(cx >> 5, cz >> 5, false);
            if (arr == null) {
                return TIER_NONE;
            }
            int idx = ((cz & 31) << 5) | (cx & 31);
            long word = arr.get(idx >>> 5);
            return (int) ((word >>> ((idx & 31) << 1)) & 3L);
        }

        int getAndSet(long packedPos, int newTier) {
            int cx = ChunkPos.getX(packedPos);
            int cz = ChunkPos.getZ(packedPos);
            AtomicLongArray arr = region(cx >> 5, cz >> 5, true);
            int idx = ((cz & 31) << 5) | (cx & 31);
            int wordIdx = idx >>> 5;
            int shift = (idx & 31) << 1;
            long clearMask = ~(3L << shift);
            long setBits = ((long) (newTier & 3)) << shift;
            while (true) {
                long cur = arr.get(wordIdx);
                int prev = (int) ((cur >>> shift) & 3L);
                if (prev == newTier) {
                    return prev;
                }
                long next = (cur & clearMask) | setBits;
                if (arr.compareAndSet(wordIdx, cur, next)) {
                    return prev;
                }
            }
        }

        void clear() {
            this.regions.clear();
            this.clearEpoch++;
        }
    }

    private final TierHints tierHints = new TierHints();
    private final AtomicBoolean checkingPressure = new AtomicBoolean();
    private volatile long lastPressureCheckNs;
    private volatile long lastEvictNs;
    private volatile int pressureLevel;

    public RecentChunks(int maxProtoEntries, int maxFullEntries) {
        this(maxProtoEntries, maxProtoEntries, maxFullEntries);
    }

    public RecentChunks(int maxLightProtoEntries, int maxHeavyProtoEntries, int maxFullEntries) {
        this.maxLightProtoEntries = Math.max(0, Math.min(16_384, maxLightProtoEntries));
        this.maxHeavyProtoEntries = Math.max(0, Math.min(MAX_HEAVY_PROTO_CAP, maxHeavyProtoEntries));
        this.maxFullEntries = Math.max(0, Math.min(MAX_FULL_CAP, maxFullEntries));
        this.effectiveLightProtoCap = this.maxLightProtoEntries;
        this.effectiveHeavyProtoCap = this.maxHeavyProtoEntries;
        this.effectiveFullCap = this.maxFullEntries;
        this.lightProtoMap = this.maxLightProtoEntries > 0
                ? new Long2ObjectLinkedOpenHashMap<>(Math.min(1024, this.maxLightProtoEntries), 0.75F)
                : null;
        this.heavyProtoMap = this.maxHeavyProtoEntries > 0
                ? new Long2ObjectLinkedOpenHashMap<>(Math.min(256, this.maxHeavyProtoEntries), 0.75F)
                : null;
        this.fullMap = this.maxFullEntries > 0
                ? new Long2ObjectLinkedOpenHashMap<>(Math.min(128, this.maxFullEntries), 0.75F)
                : null;
    }

    private static MemoryPoolMXBean findOldGenPool() {
        try {
            for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
                if (pool.getType() == MemoryType.HEAP) {
                    String lower = pool.getName().toLowerCase(Locale.ROOT);
                    if (lower.contains("old") || lower.contains("tenured")) {
                        return pool;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void updateEffectiveCaps(boolean clientActive) {
        int nextLight = clientActive
                ? Math.min(this.maxLightProtoEntries, CLIENT_LIGHT_PROTO_CAP)
                : this.maxLightProtoEntries;
        int nextHeavy = clientActive
                ? Math.min(this.maxHeavyProtoEntries, CLIENT_HEAVY_PROTO_CAP)
                : this.maxHeavyProtoEntries;
        int nextFull = clientActive
                ? Math.min(this.maxFullEntries, CLIENT_FULL_CAP)
                : this.maxFullEntries;
        boolean tightened = nextLight < this.effectiveLightProtoCap
                || nextHeavy < this.effectiveHeavyProtoCap
                || nextFull < this.effectiveFullCap;
        this.effectiveLightProtoCap = nextLight;
        this.effectiveHeavyProtoCap = nextHeavy;
        this.effectiveFullCap = nextFull;
        if (tightened) {
            if (this.fullMap != null) {
                synchronized (this.fullLock) {
                    trimToCap(this.fullMap, nextFull);
                }
            }
            if (this.heavyProtoMap != null) {
                synchronized (this.protoLock) {
                    trimToCap(this.heavyProtoMap, nextHeavy);
                }
            }
            if (this.lightProtoMap != null) {
                synchronized (this.lightProtoLock) {
                    trimToCap(this.lightProtoMap, nextLight);
                }
            }
        }
    }

    private static void trimToCap(Long2ObjectLinkedOpenHashMap<Entry> map, int cap) {
        while (map.size() > cap) {
            map.removeLast();
        }
    }

    private void checkMemoryPressure() {
        int[] tick = PRESSURE_TICK_TL.get();
        if ((++tick[0] & PRESSURE_CHECK_MASK) != 0) {
            return;
        }
        long now = System.nanoTime();
        if (now - this.lastPressureCheckNs < 50_000_000L) {
            return;
        }
        if (!this.checkingPressure.compareAndSet(false, true)) {
            return;
        }
        try {
            if (now - this.lastPressureCheckNs < 50_000_000L) {
                return;
            }
            this.lastPressureCheckNs = now;
            boolean clientActive = ModConfig.isClientEnvironment()
                    && FrameGuard.get().hasActiveClientFrames();
            updateEffectiveCaps(clientActive);
            long maxHeap = Runtime.getRuntime().maxMemory();
            MemoryPoolMXBean oldPool = OLD_GEN_POOL;
            if (oldPool != null) {
                MemoryUsage usage = oldPool.getUsage();
                long oldUsed = usage != null ? usage.getUsed() : 0L;
                long oldMax = (usage != null && usage.getMax() > 0L) ? Math.min(maxHeap, usage.getMax()) : maxHeap;
                boolean isZgc = oldPool.getName().toLowerCase(Locale.ROOT).contains("zgc");
                long critPct = isZgc ? 90L : (clientActive ? 70L : 82L);
                long highPct = isZgc ? 84L : (clientActive ? 60L : 72L);
                long warnPct = isZgc ? 78L : (clientActive ? 48L : 60L);
                if (oldUsed > (oldMax * critPct) / 100L) {
                    this.pressureLevel = 2;
                    if (now - this.lastEvictNs >= 250_000_000L) {
                        this.lastEvictNs = now;
                        synchronized (this.fullLock) {
                            evictFraction(this.fullMap, 4);
                        }
                        synchronized (this.protoLock) {
                            evictFraction(this.heavyProtoMap, 4);
                        }
                        synchronized (this.lightProtoLock) {
                            evictFraction(this.lightProtoMap, 4);
                        }
                    }
                } else if (oldUsed > (oldMax * highPct) / 100L) {
                    this.pressureLevel = 1;
                    if (now - this.lastEvictNs >= 250_000_000L) {
                        this.lastEvictNs = now;
                        synchronized (this.fullLock) {
                            evictFraction(this.fullMap, 4);
                        }
                        synchronized (this.protoLock) {
                            evictFraction(this.heavyProtoMap, 6);
                        }
                    }
                } else if (oldUsed > (oldMax * warnPct) / 100L) {
                    this.pressureLevel = 0;
                    if (now - this.lastEvictNs >= 250_000_000L) {
                        this.lastEvictNs = now;
                        synchronized (this.fullLock) {
                            evictFraction(this.fullMap, 6);
                        }
                    }
                } else {
                    this.pressureLevel = 0;
                }
                return;
            }

            Runtime rt = Runtime.getRuntime();
            long used = rt.totalMemory() - rt.freeMemory();
            long critPct = clientActive ? 78L : 88L;
            long highPct = clientActive ? 68L : 80L;
            if (used > (maxHeap * critPct) / 100L) {
                this.pressureLevel = 2;
                if (now - this.lastEvictNs >= 250_000_000L) {
                    this.lastEvictNs = now;
                    synchronized (this.fullLock) {
                        evictFraction(this.fullMap, 4);
                    }
                    synchronized (this.protoLock) {
                        evictFraction(this.heavyProtoMap, 4);
                    }
                    synchronized (this.lightProtoLock) {
                        evictFraction(this.lightProtoMap, 4);
                    }
                }
            } else if (used > (maxHeap * highPct) / 100L) {
                this.pressureLevel = 1;
                if (now - this.lastEvictNs >= 250_000_000L) {
                    this.lastEvictNs = now;
                    synchronized (this.fullLock) {
                        evictFraction(this.fullMap, 4);
                    }
                }
            } else {
                this.pressureLevel = 0;
            }
        } finally {
            this.checkingPressure.set(false);
        }
    }

    private void removeFromTier(int tier, long packedPos) {
        switch (tier) {
            case TIER_LIGHT -> {
                if (this.lightProtoMap != null) {
                    synchronized (this.lightProtoLock) {
                        this.lightProtoMap.remove(packedPos);
                    }
                }
            }
            case TIER_HEAVY -> {
                if (this.heavyProtoMap != null) {
                    synchronized (this.protoLock) {
                        this.heavyProtoMap.remove(packedPos);
                    }
                }
            }
            case TIER_FULL -> {
                if (this.fullMap != null) {
                    synchronized (this.fullLock) {
                        this.fullMap.remove(packedPos);
                    }
                }
            }
            default -> {}
        }
    }

    public void put(long packedPos, SerializableChunkData data, CompletableFuture<Void> serializeDone) {
        if (data == null || serializeDone == null
                || (this.lightProtoMap == null && this.heavyProtoMap == null && this.fullMap == null)) {
            return;
        }
        checkMemoryPressure();
        ChunkStatus status = data.chunkStatus();
        boolean isFull = status == ChunkStatus.FULL;
        int pressure = this.pressureLevel;
        if (pressure >= 2 || (isFull && pressure >= 1)) {
            invalidate(packedPos);
            return;
        }

        int newTier = isFull
                ? TIER_FULL
                : (status.isOrBefore(ChunkStatus.STRUCTURE_REFERENCES) ? TIER_LIGHT : TIER_HEAVY);
        int prevTier = this.tierHints.getAndSet(packedPos, newTier);
        if (prevTier != TIER_NONE && prevTier != newTier) {
            removeFromTier(prevTier, packedPos);
        }

        Entry entry = new Entry(data, serializeDone);
        if (newTier == TIER_FULL) {
            if (this.fullMap != null) {
                int cap = this.effectiveFullCap;
                synchronized (this.fullLock) {
                    this.fullMap.putAndMoveToFirst(packedPos, entry);
                    while (this.fullMap.size() > cap) {
                        this.fullMap.removeLast();
                    }
                }
            }
        } else if (newTier == TIER_LIGHT) {
            if (this.lightProtoMap != null) {
                int cap = this.effectiveLightProtoCap;
                synchronized (this.lightProtoLock) {
                    this.lightProtoMap.putAndMoveToFirst(packedPos, entry);
                    while (this.lightProtoMap.size() > cap) {
                        this.lightProtoMap.removeLast();
                    }
                }
            }
        } else {
            if (this.heavyProtoMap != null) {
                int cap = this.effectiveHeavyProtoCap;
                synchronized (this.protoLock) {
                    this.heavyProtoMap.putAndMoveToFirst(packedPos, entry);
                    while (this.heavyProtoMap.size() > cap) {
                        this.heavyProtoMap.removeLast();
                    }
                }
            }
        }
    }

    private static void evictFraction(Long2ObjectLinkedOpenHashMap<Entry> map, int divisor) {
        if (map == null || map.isEmpty()) {
            return;
        }
        int toEvict = Math.max(1, map.size() / divisor);
        while (toEvict-- > 0 && !map.isEmpty()) {
            map.removeLast();
        }
    }

    // Returns 1 if cached as FULL, -1 if cached as partial ProtoChunk, 0 if absent.
    public int peekChunkType(long packedPos) {
        if (this.lightProtoMap == null && this.heavyProtoMap == null && this.fullMap == null) {
            return 0;
        }
        if (this.fullMap != null) {
            synchronized (this.fullLock) {
                if (this.fullMap.containsKey(packedPos)) {
                    return 1;
                }
            }
        }
        if (this.heavyProtoMap != null) {
            synchronized (this.protoLock) {
                if (this.heavyProtoMap.containsKey(packedPos)) {
                    return -1;
                }
            }
        }
        if (this.lightProtoMap != null) {
            synchronized (this.lightProtoLock) {
                if (this.lightProtoMap.containsKey(packedPos)) {
                    return -1;
                }
            }
        }
        return 0;
    }

    // Atomically moves a cached snapshot out on load (one-shot ownership).
    public LoadResult acquireForLoad(long packedPos) {
        if (this.lightProtoMap == null && this.heavyProtoMap == null && this.fullMap == null) {
            return null;
        }
        if (this.lightProtoMap != null) {
            synchronized (this.lightProtoLock) {
                Entry proto = this.lightProtoMap.remove(packedPos);
                if (proto != null) {
                    return new LoadResult(proto.data(), proto.serializeDone(), false);
                }
            }
        }
        if (this.heavyProtoMap != null) {
            synchronized (this.protoLock) {
                Entry proto = this.heavyProtoMap.remove(packedPos);
                if (proto != null) {
                    return new LoadResult(proto.data(), proto.serializeDone(), false);
                }
            }
        }
        if (this.fullMap != null) {
            synchronized (this.fullLock) {
                Entry full = this.fullMap.remove(packedPos);
                if (full != null) {
                    return new LoadResult(full.data(), full.serializeDone(), false);
                }
            }
        }
        return null;
    }

    public void invalidate(long packedPos) {
        int prevTier = this.tierHints.getAndSet(packedPos, TIER_NONE);
        if (prevTier != TIER_NONE) {
            removeFromTier(prevTier, packedPos);
        }
    }

    public void clear() {
        this.tierHints.clear();
        if (this.lightProtoMap != null) {
            synchronized (this.lightProtoLock) {
                this.lightProtoMap.clear();
            }
        }
        if (this.heavyProtoMap != null) {
            synchronized (this.protoLock) {
                this.heavyProtoMap.clear();
            }
        }
        if (this.fullMap != null) {
            synchronized (this.fullLock) {
                this.fullMap.clear();
            }
        }
    }
}
