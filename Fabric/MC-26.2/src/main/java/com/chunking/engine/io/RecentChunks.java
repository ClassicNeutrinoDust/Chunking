package com.chunking.engine.io;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.scheduler.FrameGuard;
import it.unimi.dsi.fastutil.HashCommon;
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
// (fullMap) under padded striped LRU tables with a lock-free TierHints miss fast-path. Dynamically
// tightens cache bounds and Old Gen eviction thresholds when active client rendering is detected
// while preserving full capacities and multi-core scalability on dedicated servers.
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

    private static class StripePad {
        @SuppressWarnings("unused")
        long p0, p1, p2, p3, p4, p5, p6, p7;
    }

    private static final class Stripe extends StripePad {
        final Long2ObjectLinkedOpenHashMap<Entry> map;
        @SuppressWarnings("unused")
        long q0, q1, q2, q3, q4, q5, q6, q7;

        Stripe(int initialCapacity) {
            this.map = new Long2ObjectLinkedOpenHashMap<>(Math.max(4, initialCapacity), 0.75F);
        }
    }

    private static final class TierTable {
        final Stripe[] stripes;
        final int mask;

        TierTable(int maxCap, int maxInitCap, int stripeCount) {
            int count = Math.max(1, stripeCount);
            this.stripes = new Stripe[count];
            this.mask = count - 1;
            int perStripeInit = Math.max(4, Math.min(maxInitCap, maxCap) / count);
            for (int i = 0; i < count; i++) {
                this.stripes[i] = new Stripe(perStripeInit);
            }
        }

        private Stripe stripeFor(long packedPos) {
            if (this.mask == 0) {
                return this.stripes[0];
            }
            return this.stripes[(int) (HashCommon.mix(packedPos) & this.mask)];
        }

        private int perStripeCap(int totalCap) {
            if (totalCap <= 0) {
                return 0;
            }
            return Math.max(1, (totalCap + this.stripes.length - 1) / this.stripes.length);
        }

        void put(long packedPos, Entry entry, int totalCap, TierHints hints, int thisTier) {
            int cap = perStripeCap(totalCap);
            Stripe s = stripeFor(packedPos);
            synchronized (s) {
                s.map.putAndMoveToFirst(packedPos, entry);
                while (s.map.size() > cap) {
                    hints.clearIfTier(s.map.lastLongKey(), thisTier);
                    s.map.removeLast();
                }
            }
        }

        boolean containsKey(long packedPos) {
            Stripe s = stripeFor(packedPos);
            synchronized (s) {
                return s.map.containsKey(packedPos);
            }
        }

        Entry remove(long packedPos) {
            Stripe s = stripeFor(packedPos);
            synchronized (s) {
                return s.map.remove(packedPos);
            }
        }

        void trimToTotalCap(int totalCap, TierHints hints, int thisTier) {
            int cap = perStripeCap(totalCap);
            for (Stripe s : this.stripes) {
                synchronized (s) {
                    while (s.map.size() > cap) {
                        hints.clearIfTier(s.map.lastLongKey(), thisTier);
                        s.map.removeLast();
                    }
                }
            }
        }

        void evictFraction(int divisor, TierHints hints, int thisTier) {
            for (Stripe s : this.stripes) {
                synchronized (s) {
                    if (s.map.isEmpty()) {
                        continue;
                    }
                    int toEvict = Math.max(1, s.map.size() / divisor);
                    while (toEvict-- > 0 && !s.map.isEmpty()) {
                        hints.clearIfTier(s.map.lastLongKey(), thisTier);
                        s.map.removeLast();
                    }
                }
            }
        }

        void clear() {
            for (Stripe s : this.stripes) {
                synchronized (s) {
                    s.map.clear();
                }
            }
        }
    }

    private final int maxLightProtoEntries;
    private final int maxHeavyProtoEntries;
    private final int maxFullEntries;
    private volatile int effectiveLightProtoCap;
    private volatile int effectiveHeavyProtoCap;
    private volatile int effectiveFullCap;
    private final TierTable lightProtoTable;
    private final TierTable heavyProtoTable;
    private final TierTable fullTable;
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

        void clearIfTier(long packedPos, int expectedTier) {
            int cx = ChunkPos.getX(packedPos);
            int cz = ChunkPos.getZ(packedPos);
            AtomicLongArray arr = region(cx >> 5, cz >> 5, false);
            if (arr == null) {
                return;
            }
            int idx = ((cz & 31) << 5) | (cx & 31);
            int wordIdx = idx >>> 5;
            int shift = (idx & 31) << 1;
            long clearMask = ~(3L << shift);
            while (true) {
                long cur = arr.get(wordIdx);
                if ((int) ((cur >>> shift) & 3L) != expectedTier) {
                    return;
                }
                if (arr.compareAndSet(wordIdx, cur, cur & clearMask)) {
                    return;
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
        boolean isClient = ModConfig.isClientEnvironment();
        int cpus = Runtime.getRuntime().availableProcessors();
        int baseStripes = isClient ? 1 : roundDownPow2(Math.max(4, Math.min(32, cpus / 2)));
        this.lightProtoTable = this.maxLightProtoEntries > 0
                ? new TierTable(this.maxLightProtoEntries, 1024, capStripes(baseStripes, this.maxLightProtoEntries))
                : null;
        this.heavyProtoTable = this.maxHeavyProtoEntries > 0
                ? new TierTable(this.maxHeavyProtoEntries, 256, capStripes(baseStripes, this.maxHeavyProtoEntries))
                : null;
        this.fullTable = this.maxFullEntries > 0
                ? new TierTable(this.maxFullEntries, 128, capStripes(baseStripes, this.maxFullEntries))
                : null;
    }

    private static int capStripes(int desired, int maxCap) {
        if (desired <= 1 || maxCap < 32) {
            return 1;
        }
        return roundDownPow2(Math.min(desired, Math.max(1, maxCap / 4)));
    }

    private static int roundDownPow2(int value) {
        return Integer.highestOneBit(Math.max(1, value));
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
            if (this.fullTable != null) {
                this.fullTable.trimToTotalCap(nextFull, this.tierHints, TIER_FULL);
            }
            if (this.heavyProtoTable != null) {
                this.heavyProtoTable.trimToTotalCap(nextHeavy, this.tierHints, TIER_HEAVY);
            }
            if (this.lightProtoTable != null) {
                this.lightProtoTable.trimToTotalCap(nextLight, this.tierHints, TIER_LIGHT);
            }
        }
    }

    private void checkMemoryPressure() {
        int[] tick = PRESSURE_TICK_TL.get();
        if ((++tick[0] & PRESSURE_CHECK_MASK) != 0) {
            return;
        }
        long now = System.nanoTime();
        if (now - this.lastPressureCheckNs < 250_000_000L) {
            return;
        }
        if (!this.checkingPressure.compareAndSet(false, true)) {
            return;
        }
        try {
            this.lastPressureCheckNs = now;
            boolean clientActive = ModConfig.CLIENT_FPS_OPTIMIZATIONS
                    && (ModConfig.isClientEnvironment() || FrameGuard.get().hasActiveClientFrames());
            updateEffectiveCaps(clientActive);

            MemoryPoolMXBean oldGen = OLD_GEN_POOL;
            if (oldGen != null) {
                MemoryUsage usage = oldGen.getUsage();
                if (usage != null) {
                    long max = usage.getMax();
                    if (max <= 0L) {
                        max = usage.getCommitted();
                    }
                    if (max > 0L) {
                        double ratio = (double) usage.getUsed() / (double) max;
                        double severeRatio = clientActive ? 0.68D : 0.80D;
                        double elevatedRatio = clientActive ? 0.56D : 0.70D;
                        double mildRatio = clientActive ? 0.48D : 0.60D;
                        if (ratio >= severeRatio) {
                            this.pressureLevel = 2;
                            if (now - this.lastEvictNs >= 1_000_000_000L) {
                                this.lastEvictNs = now;
                                if (this.fullTable != null) {
                                    this.fullTable.evictFraction(4, this.tierHints, TIER_FULL);
                                }
                                if (this.heavyProtoTable != null) {
                                    this.heavyProtoTable.evictFraction(4, this.tierHints, TIER_HEAVY);
                                }
                                if (this.lightProtoTable != null) {
                                    this.lightProtoTable.evictFraction(4, this.tierHints, TIER_LIGHT);
                                }
                            }
                        } else if (ratio >= elevatedRatio) {
                            this.pressureLevel = 1;
                            if (now - this.lastEvictNs >= 1_500_000_000L) {
                                this.lastEvictNs = now;
                                if (this.fullTable != null) {
                                    this.fullTable.evictFraction(4, this.tierHints, TIER_FULL);
                                }
                                if (this.heavyProtoTable != null) {
                                    this.heavyProtoTable.evictFraction(6, this.tierHints, TIER_HEAVY);
                                }
                            }
                        } else if (ratio >= mildRatio) {
                            this.pressureLevel = 0;
                            if (now - this.lastEvictNs >= 2_500_000_000L) {
                                this.lastEvictNs = now;
                                if (this.fullTable != null) {
                                    this.fullTable.evictFraction(6, this.tierHints, TIER_FULL);
                                }
                            }
                        } else {
                            this.pressureLevel = 0;
                        }
                        return;
                    }
                }
            }

            Runtime rt = Runtime.getRuntime();
            long maxHeap = rt.maxMemory();
            if (maxHeap > 0L && maxHeap != Long.MAX_VALUE) {
                long used = rt.totalMemory() - rt.freeMemory();
                double ratio = (double) used / (double) maxHeap;
                double severeRatio = clientActive ? 0.76D : 0.84D;
                double elevatedRatio = clientActive ? 0.66D : 0.76D;
                if (ratio >= severeRatio) {
                    this.pressureLevel = 2;
                    if (now - this.lastEvictNs >= 1_000_000_000L) {
                        this.lastEvictNs = now;
                        if (this.fullTable != null) {
                            this.fullTable.evictFraction(4, this.tierHints, TIER_FULL);
                        }
                        if (this.heavyProtoTable != null) {
                            this.heavyProtoTable.evictFraction(4, this.tierHints, TIER_HEAVY);
                        }
                        if (this.lightProtoTable != null) {
                            this.lightProtoTable.evictFraction(4, this.tierHints, TIER_LIGHT);
                        }
                    }
                } else if (ratio >= elevatedRatio) {
                    this.pressureLevel = 1;
                    if (now - this.lastEvictNs >= 1_500_000_000L) {
                        this.lastEvictNs = now;
                        if (this.fullTable != null) {
                            this.fullTable.evictFraction(4, this.tierHints, TIER_FULL);
                        }
                    }
                } else {
                    this.pressureLevel = 0;
                }
            }
        } finally {
            this.checkingPressure.set(false);
        }
    }

    private void removeFromTier(int tier, long packedPos) {
        switch (tier) {
            case TIER_LIGHT -> {
                if (this.lightProtoTable != null) {
                    this.lightProtoTable.remove(packedPos);
                }
            }
            case TIER_HEAVY -> {
                if (this.heavyProtoTable != null) {
                    this.heavyProtoTable.remove(packedPos);
                }
            }
            case TIER_FULL -> {
                if (this.fullTable != null) {
                    this.fullTable.remove(packedPos);
                }
            }
            default -> {}
        }
    }

    private TierTable tableForTier(int tier) {
        return switch (tier) {
            case TIER_LIGHT -> this.lightProtoTable;
            case TIER_HEAVY -> this.heavyProtoTable;
            case TIER_FULL -> this.fullTable;
            default -> null;
        };
    }

    public void put(long packedPos, SerializableChunkData data, CompletableFuture<Void> serializeDone) {
        if (data == null || serializeDone == null
                || (this.lightProtoTable == null && this.heavyProtoTable == null && this.fullTable == null)) {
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
        if (tableForTier(newTier) == null) {
            invalidate(packedPos);
            return;
        }
        Entry entry = new Entry(data, serializeDone);
        int prevHint = this.tierHints.get(packedPos);
        if (prevHint != TIER_NONE && prevHint != newTier) {
            removeFromTier(prevHint, packedPos);
        }
        if (newTier == TIER_FULL) {
            if (this.fullTable != null) {
                this.fullTable.put(packedPos, entry, this.effectiveFullCap, this.tierHints, TIER_FULL);
            }
        } else if (newTier == TIER_LIGHT) {
            if (this.lightProtoTable != null) {
                this.lightProtoTable.put(packedPos, entry, this.effectiveLightProtoCap, this.tierHints, TIER_LIGHT);
            }
        } else {
            if (this.heavyProtoTable != null) {
                this.heavyProtoTable.put(packedPos, entry, this.effectiveHeavyProtoCap, this.tierHints, TIER_HEAVY);
            }
        }
        int prevTier = this.tierHints.getAndSet(packedPos, newTier);
        if (prevTier != TIER_NONE && prevTier != newTier && prevTier != prevHint) {
            removeFromTier(prevTier, packedPos);
        }
    }

    // Returns 1 if cached as FULL, -1 if cached as partial ProtoChunk, 0 if absent.
    public int peekChunkType(long packedPos) {
        if (this.lightProtoTable == null && this.heavyProtoTable == null && this.fullTable == null) {
            return 0;
        }
        int hint = this.tierHints.get(packedPos);
        if (hint == TIER_NONE) {
            return 0;
        }
        TierTable hinted = tableForTier(hint);
        if (hinted != null && hinted.containsKey(packedPos)) {
            return hint == TIER_FULL ? 1 : -1;
        }
        return 0;
    }

    // Atomically moves a cached snapshot out on load (one-shot ownership).
    public LoadResult acquireForLoad(long packedPos) {
        if (this.lightProtoTable == null && this.heavyProtoTable == null && this.fullTable == null) {
            return null;
        }
        int hint = this.tierHints.get(packedPos);
        if (hint == TIER_NONE) {
            return null;
        }
        TierTable hinted = tableForTier(hint);
        if (hinted != null) {
            Entry hit = hinted.remove(packedPos);
            if (hit != null) {
                this.tierHints.clearIfTier(packedPos, hint);
                return new LoadResult(hit.data(), hit.serializeDone(), false);
            }
        }
        // Fallback if a concurrent put moved this chunk to another tier between hint read and remove.
        if (hint != TIER_FULL && this.fullTable != null) {
            Entry full = this.fullTable.remove(packedPos);
            if (full != null) {
                this.tierHints.clearIfTier(packedPos, TIER_FULL);
                return new LoadResult(full.data(), full.serializeDone(), false);
            }
        }
        if (hint != TIER_HEAVY && this.heavyProtoTable != null) {
            Entry proto = this.heavyProtoTable.remove(packedPos);
            if (proto != null) {
                this.tierHints.clearIfTier(packedPos, TIER_HEAVY);
                return new LoadResult(proto.data(), proto.serializeDone(), false);
            }
        }
        if (hint != TIER_LIGHT && this.lightProtoTable != null) {
            Entry proto = this.lightProtoTable.remove(packedPos);
            if (proto != null) {
                this.tierHints.clearIfTier(packedPos, TIER_LIGHT);
                return new LoadResult(proto.data(), proto.serializeDone(), false);
            }
        }
        this.tierHints.clearIfTier(packedPos, hint);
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
        if (this.lightProtoTable != null) {
            this.lightProtoTable.clear();
        }
        if (this.heavyProtoTable != null) {
            this.heavyProtoTable.clear();
        }
        if (this.fullTable != null) {
            this.fullTable.clear();
        }
    }
}
