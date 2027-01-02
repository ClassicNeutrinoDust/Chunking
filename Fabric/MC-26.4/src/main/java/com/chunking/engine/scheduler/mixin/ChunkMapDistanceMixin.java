package com.chunking.engine.scheduler.mixin;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.ChunkEngine;
import com.chunking.engine.io.DirectChunkEncoder;
import com.chunking.engine.io.EncodedCache;
import com.chunking.engine.io.RecentChunks;
import com.chunking.engine.io.RegionMask;
import com.chunking.engine.io.RegionKinds;
import com.chunking.engine.io.UnloadSaveCtx;
import com.chunking.engine.io.mixin.accessor.SimpleRegionStorageAccessor;
import com.chunking.engine.scheduler.FrameGuard;
import com.chunking.engine.scheduler.LoadPacer;
import com.chunking.engine.scheduler.TaskQueue;
import com.chunking.engine.scheduler.TickBudget;
import com.chunking.engine.scheduler.MoveTracker;
import com.chunking.engine.chunk.HolderTable;
import com.chunking.engine.io.access.RegionStorageAccess;
import com.chunking.engine.io.access.SectionStorageEvictAccess;
import com.chunking.engine.scheduler.access.DistanceCoalesceAccess;
import com.chunking.engine.scheduler.access.IdleAutosaveAccess;
import net.minecraft.server.level.ServerPlayer;
import com.chunking.engine.chunk.TrackedHolders;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.thread.BlockableEventLoop;
import net.minecraft.util.thread.ConsecutiveExecutor;
import net.minecraft.util.thread.TaskScheduler;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkType;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Queue;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

// ChunkMap light pool, lookup caches, unload cap
@Mixin(ChunkMap.class)
public abstract class ChunkMapDistanceMixin implements IdleAutosaveAccess, com.chunking.engine.scheduler.access.EmergencyUnloadAccess {
    @Unique
    private static final AtomicInteger CHUNKING$LIGHT_THREAD_IDS = new AtomicInteger(1);

    @Unique
    private static final AtomicInteger CHUNKING$SAVE_SERIALIZER_IDS = new AtomicInteger(1);

    @Unique
    private static final Object CHUNKING$CLIENT_SAVE_POOL_LOCK = new Object();

    @Unique
    private static volatile ExecutorService chunking$sharedClientSaveSerializer;

    @Unique
    private static final Object CHUNKING$SERVER_SAVE_POOL_LOCK = new Object();

    @Unique
    private static volatile ExecutorService chunking$sharedServerSaveSerializer;

    @Unique
    private static final Object CHUNKING$LIGHT_POOL_LOCK = new Object();

    @Unique
    private static volatile ExecutorService chunking$sharedLightPool;

    // single-thread save state, skips ThreadLocal
    @Unique
    private boolean chunking$hasSavingChunkPos;

    @Unique
    private long chunking$savingChunkPos;

    @Unique
    private SerializableChunkData chunking$savingChunkData;

    @Unique
    private boolean chunking$savingChunkHasAttachments;

    @Unique
    private CompletableFuture<CompoundTag> chunking$saveTagFuture;

    @Shadow
    @Final
    private ServerLevel level;

    @Shadow
    @Final
    private BlockableEventLoop<Runnable> mainThreadExecutor;

    @Shadow
    @Final
    private PoiManager poiManager;

    @Shadow
    protected abstract ChunkAccess handleChunkLoadFailure(Throwable throwable, ChunkPos pos);

    @Shadow
    protected abstract ChunkAccess createEmptyChunk(ChunkPos pos);

    @Shadow
    protected abstract void markPosition(ChunkPos pos, ChunkType chunkType);

    @Shadow
    protected abstract void markPositionReplaceable(ChunkPos pos);

    @Shadow
    @Final
    private Queue<Runnable> unloadQueue;

    @Shadow
    @Final
    private it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap<ChunkHolder> pendingUnloads;

    @Shadow
    @Final
    private it.unimi.dsi.fastutil.longs.LongSet toDrop;

    @Shadow
    @Final
    private AtomicInteger activeChunkWrites;

    @Shadow
    @Final
    private net.minecraft.server.level.ThreadedLevelLightEngine lightEngine;

    @Unique
    private boolean chunking$inProcessUnloads;

    @Unique
    private java.util.ArrayList<ChunkPos> chunking$deferredLightUnloads;

    @Unique
    private Operation<Void> chunking$deferredLightUpdateOp;

    @Unique
    private static final int CHUNKING$TYPE_RING_CAP = 8_192;

    @Shadow
    @Final
    @Mutable
    private it.unimi.dsi.fastutil.longs.Long2ByteMap chunkTypeCache;

    @Shadow
    @Final
    @Mutable
    private Long2ObjectLinkedOpenHashMap<ChunkHolder> updatingChunkMap;

    @Shadow
    private volatile Long2ObjectLinkedOpenHashMap<ChunkHolder> visibleChunkMap;

    @Shadow
    private boolean modified;

    @Shadow
    @Final
    private it.unimi.dsi.fastutil.longs.LongSet chunksToEagerlySave;

    @Shadow
    @Final
    private it.unimi.dsi.fastutil.longs.Long2LongMap nextChunkSaveTime;

    @Shadow
    protected abstract void saveChunksEagerly(BooleanSupplier hasTimeLeft);

    @Shadow
    protected abstract void processUnloads(BooleanSupplier hasTimeLeft);

    @Unique
    private boolean chunking$inEmergencyUnload;

    @Shadow
    private boolean saveChunkIfNeeded(ChunkHolder holder, long nowMs) {
        throw new AssertionError();
    }

    @Unique
    private TrackedHolders<ChunkHolder> chunking$trackedUpdatingMap;

    @Unique
    private HolderTable<ChunkHolder> chunking$visibleConcurrent;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void chunking$synchronizeChunkTypeCache(CallbackInfo ci) {
        this.chunkTypeCache = it.unimi.dsi.fastutil.longs.Long2ByteMaps.synchronize(this.chunkTypeCache);
        TrackedHolders<ChunkHolder> tracked = new TrackedHolders<>(256);
        if (this.updatingChunkMap != null && !this.updatingChunkMap.isEmpty()) {
            tracked.putAll(this.updatingChunkMap);
        }
        this.updatingChunkMap = tracked;
        this.chunking$trackedUpdatingMap = tracked;
        Long2ObjectLinkedOpenHashMap<ChunkHolder> vis = new Long2ObjectLinkedOpenHashMap<>(256);
        HolderTable<ChunkHolder> conc = new HolderTable<>(256);
        if (!tracked.isEmpty()) {
            tracked.flushTo(vis, conc);
        }
        this.visibleChunkMap = vis;
        this.chunking$visibleConcurrent = conc;
        com.chunking.engine.scheduler.TaskQueue.registerEmergencyChunkMap(this);
    }

    @Inject(method = "getVisibleChunkIfPresent", at = @At("HEAD"), cancellable = true)
    private void chunking$fastGetVisibleChunkIfPresent(long pos, CallbackInfoReturnable<ChunkHolder> cir) {
        HolderTable<ChunkHolder> conc = this.chunking$visibleConcurrent;
        if (conc != null) {
            cir.setReturnValue(conc.get(pos));
        }
    }

    @WrapMethod(method = "allChunksWithAtLeastStatus")
    private java.util.stream.Stream<ChunkHolder> chunking$threadSafeAllChunksWithAtLeastStatus(
            net.minecraft.world.level.chunk.status.ChunkStatus status,
            Operation<java.util.stream.Stream<ChunkHolder>> original
    ) {
        net.minecraft.server.MinecraftServer server = this.level != null ? this.level.getServer() : null;
        if (server != null && Thread.currentThread() == server.getRunningThread()) {
            return original.call(status);
        }
        HolderTable<ChunkHolder> conc = this.chunking$visibleConcurrent;
        if (conc != null) {
            int maxLevel = net.minecraft.server.level.ChunkLevel.byStatus(status);
            return conc.snapshotValues().stream().filter(h -> h.getTicketLevel() <= maxLevel);
        }
        return original.call(status);
    }

    @WrapMethod(method = "forEachReadyToSendChunk")
    private void chunking$threadSafeForEachReadyToSendChunk(
            java.util.function.Consumer<LevelChunk> consumer,
            Operation<Void> original
    ) {
        net.minecraft.server.MinecraftServer server = this.level != null ? this.level.getServer() : null;
        if (server != null && Thread.currentThread() == server.getRunningThread()) {
            original.call(consumer);
            return;
        }
        HolderTable<ChunkHolder> conc = this.chunking$visibleConcurrent;
        if (conc == null) {
            original.call(consumer);
            return;
        }
        for (ChunkHolder holder : conc.snapshotValues()) {
            LevelChunk chunk = holder.getChunkToSend();
            if (chunk != null) {
                consumer.accept(chunk);
            }
        }
    }

    @WrapOperation(
            method = "debugFuturesAndCreateReportedException",
            at = @At(
                    value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectLinkedOpenHashMap;values()Lit/unimi/dsi/fastutil/objects/ObjectCollection;"
            )
    )
    private it.unimi.dsi.fastutil.objects.ObjectCollection<ChunkHolder> chunking$threadSafeDebugFuturesValues(
            Long2ObjectLinkedOpenHashMap<ChunkHolder> instance,
            Operation<it.unimi.dsi.fastutil.objects.ObjectCollection<ChunkHolder>> original
    ) {
        HolderTable<ChunkHolder> conc = this.chunking$visibleConcurrent;
        if (instance == this.visibleChunkMap && conc != null) {
            return new it.unimi.dsi.fastutil.objects.ObjectArrayList<>(conc.snapshotValues());
        }
        return original.call(instance);
    }

    @WrapOperation(
            method = "dumpChunks",
            at = @At(
                    value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectSortedMap$FastSortedEntrySet;iterator()Lit/unimi/dsi/fastutil/objects/ObjectBidirectionalIterator;"
            )
    )
    private it.unimi.dsi.fastutil.objects.ObjectBidirectionalIterator<it.unimi.dsi.fastutil.longs.Long2ObjectMap.Entry<ChunkHolder>> chunking$threadSafeDumpChunksIterator(
            it.unimi.dsi.fastutil.longs.Long2ObjectSortedMap.FastSortedEntrySet<ChunkHolder> instance,
            Operation<it.unimi.dsi.fastutil.objects.ObjectBidirectionalIterator<it.unimi.dsi.fastutil.longs.Long2ObjectMap.Entry<ChunkHolder>>> original
    ) {
        HolderTable<ChunkHolder> conc = this.chunking$visibleConcurrent;
        if (conc == null) {
            return original.call(instance);
        }
        java.util.List<ChunkHolder> snap = conc.snapshotValues();
        it.unimi.dsi.fastutil.objects.ObjectArrayList<it.unimi.dsi.fastutil.longs.Long2ObjectMap.Entry<ChunkHolder>> entries =
                new it.unimi.dsi.fastutil.objects.ObjectArrayList<>(snap.size());
        for (int i = 0, n = snap.size(); i < n; i++) {
            ChunkHolder h = snap.get(i);
            if (h != null) {
                entries.add(new it.unimi.dsi.fastutil.longs.AbstractLong2ObjectMap.BasicEntry<>(h.getPos().pack(), h));
            }
        }
        return entries.iterator();
    }

    @Inject(method = "size", at = @At("HEAD"), cancellable = true)
    private void chunking$fastSize(CallbackInfoReturnable<Integer> cir) {
        HolderTable<ChunkHolder> conc = this.chunking$visibleConcurrent;
        if (conc != null) {
            cir.setReturnValue(Integer.valueOf(conc.size()));
        }
    }

    @Inject(method = "promoteChunkMap", at = @At("HEAD"), cancellable = true)
    private void chunking$deltaPromoteChunkMap(CallbackInfoReturnable<Boolean> cir) {
        if (!this.modified) {
            cir.setReturnValue(Boolean.FALSE);
            return;
        }
        TrackedHolders<ChunkHolder> tracked = this.chunking$trackedUpdatingMap;
        HolderTable<ChunkHolder> conc = this.chunking$visibleConcurrent;
        if (tracked != null && conc != null) {
            tracked.flushTo(this.visibleChunkMap, conc);
            this.modified = false;
            cir.setReturnValue(Boolean.TRUE);
        }
    }

    @Unique
    private ExecutorService chunking$dedicatedLightExecutor;

    @Unique
    private volatile ExecutorService chunking$saveSerializerExecutor;

    @Unique
    private volatile ConcurrentHashMap<Long, CompletableFuture<Void>> chunking$inFlightSaves;

    @Unique
    private volatile RecentChunks chunking$recentSavedData;

    @Unique
    private volatile RegionMask chunking$savedChunks;

    @Unique
    private volatile RegionKinds chunking$chunkTypeTable;

    @Unique
    private long[] chunking$typeRingKeys;

    @Unique
    private int chunking$typeRingHead;

    @Unique
    private boolean chunking$typeRingFull;

    @Unique
    private static long chunking$mix64(long z) {
        z += 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    @Unique
    private ConcurrentHashMap<Long, CompletableFuture<Void>> chunking$inFlightSavesMap() {
        ConcurrentHashMap<Long, CompletableFuture<Void>> m = this.chunking$inFlightSaves;
        if (m == null) {
            synchronized (this) {
                m = this.chunking$inFlightSaves;
                if (m == null) {
                    m = new ConcurrentHashMap<>(256);
                    this.chunking$inFlightSaves = m;
                }
            }
        }
        return m;
    }

    @Unique
    private RecentChunks chunking$recentCache() {
        RecentChunks c = this.chunking$recentSavedData;
        if (c == null) {
            synchronized (this) {
                c = this.chunking$recentSavedData;
                if (c == null) {
                    boolean isClient = ModConfig.isClientEnvironment();
                    c = new RecentChunks(
                            Integer.getInteger("chunking.recent_light_proto_cache", isClient ? 32 : 4_096),
                            Integer.getInteger("chunking.recent_proto_cache", isClient ? 16 : 768),
                            Integer.getInteger("chunking.recent_full_cache", isClient ? 0 : 256)
                    );
                    this.chunking$recentSavedData = c;
                }
            }
        }
        return c;
    }

    @Unique
    private RegionMask chunking$savedChunksSet() {
        RegionMask s = this.chunking$savedChunks;
        if (s == null) {
            synchronized (this) {
                s = this.chunking$savedChunks;
                if (s == null) {
                    s = new RegionMask(64);
                    this.chunking$savedChunks = s;
                }
            }
        }
        return s;
    }

    @Unique
    private RegionKinds chunking$typeTable() {
        RegionKinds t = this.chunking$chunkTypeTable;
        if (t == null) {
            synchronized (this) {
                t = this.chunking$chunkTypeTable;
                if (t == null) {
                    t = new RegionKinds(64);
                    this.chunking$chunkTypeTable = t;
                }
            }
        }
        return t;
    }

    @WrapOperation(
            method = "<init>",
            at = @At(
                    value = "NEW",
                    target = "(Ljava/util/concurrent/Executor;Ljava/lang/String;)Lnet/minecraft/util/thread/ConsecutiveExecutor;"
            )
    )
    private ConsecutiveExecutor chunking$useDedicatedLightThread(
            Executor executor,
            String name,
            Operation<ConsecutiveExecutor> original
    ) {
        if ("light".equals(name)) {
            if (com.chunking.engine.base.MixinPlugin.isScalableLuxLoaded()) {
                return original.call(executor, name);
            }
            ExecutorService shared = chunking$sharedLightPool;
            if (shared == null) {
                synchronized (CHUNKING$LIGHT_POOL_LOCK) {
                    shared = chunking$sharedLightPool;
                    if (shared == null) {
                        boolean isClient = ModConfig.isClientEnvironment();
                        int cpus = Math.max(1, Runtime.getRuntime().availableProcessors());
                        int threads = isClient
                                ? Math.max(1, Math.min(2, cpus / 8))
                                : Math.max(2, Math.min(8, cpus / 2));
                        int prio = isClient
                                ? com.chunking.engine.scheduler.WorkerPool.workerThreadPriority(true)
                                : Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 1);
                        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                                threads,
                                threads,
                                60L,
                                TimeUnit.SECONDS,
                                new LinkedBlockingQueue<>(),
                                r -> {
                                    Thread t = new Thread(() -> {
                                        if (isClient) {
                                            com.chunking.engine.base.core.ThreadHints.enableClientBackgroundEcoQos();
                                            com.chunking.engine.base.core.ThreadHints.preferBackgroundECoreCurrentThread();
                                        } else {
                                            com.chunking.engine.base.core.ThreadHints.preferHighPerformanceCurrentThread();
                                            com.chunking.engine.base.core.ThreadHints.preferPCoreCurrentThread();
                                        }
                                        r.run();
                                    }, "Chunking-Light-" + CHUNKING$LIGHT_THREAD_IDS.getAndIncrement());
                                    t.setDaemon(true);
                                    t.setPriority(prio);
                                    return t;
                                }
                        );
                        pool.allowCoreThreadTimeOut(true);
                        shared = pool;
                        chunking$sharedLightPool = pool;
                    }
                }
            }
            this.chunking$dedicatedLightExecutor = shared;
            return original.call(shared, name);
        }
        return original.call(executor, name);
    }

    @WrapOperation(
            method = "<init>",
            at = @At(
                    value = "NEW",
                    target = "(Lnet/minecraft/util/thread/TaskScheduler;Ljava/util/concurrent/Executor;)Lnet/minecraft/server/level/ChunkTaskDispatcher;"
            )
    )
    private ChunkTaskDispatcher chunking$useDedicatedLightDispatcherExecutor(
            TaskScheduler<Runnable> scheduler,
            Executor executor,
            Operation<ChunkTaskDispatcher> original
    ) {
        if ("light".equals(scheduler.name()) && this.chunking$dedicatedLightExecutor != null) {
            return original.call(scheduler, this.chunking$dedicatedLightExecutor);
        }
        return original.call(scheduler, executor);
    }

    @Unique
    private boolean chunking$inSaveAllFlush;

    @Unique
    private void chunking$drainInFlightSaves(long stepSeconds) {
        ConcurrentHashMap<Long, CompletableFuture<Void>> inFlight = this.chunking$inFlightSaves;
        if (inFlight == null || inFlight.isEmpty()) {
            return;
        }
        long stepNs = TimeUnit.SECONDS.toNanos(Math.max(1L, stepSeconds));
        long stallLimitNs = TimeUnit.SECONDS.toNanos(60L);
        int lastRemaining = inFlight.size();
        long lastProgressNs = System.nanoTime();
        while (!inFlight.isEmpty()) {
            CompletableFuture<?>[] pending = inFlight.values().toArray(CompletableFuture[]::new);
            if (pending.length == 0) {
                break;
            }
            try {
                CompletableFuture.allOf(pending).get(stepNs, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (java.util.concurrent.TimeoutException e) {
                int curRemaining = inFlight.size();
                long now = System.nanoTime();
                if (curRemaining < lastRemaining) {
                    lastRemaining = curRemaining;
                    lastProgressNs = now;
                }
                com.chunking.engine.ChunkingMod.LOGGER.info(
                        "Waiting for {} in-flight chunk save(s) to finish...", curRemaining);
                if (now - lastProgressNs >= stallLimitNs) {
                    com.chunking.engine.ChunkingMod.LOGGER.warn(
                            "Timed out waiting for {} stalled in-flight chunk save(s) after 60s", curRemaining);
                    break;
                }
            } catch (Throwable ignored) {
                // keep draining after a failed save
                for (CompletableFuture<?> f : pending) {
                    if (f != null && !f.isDone()) {
                        try {
                            f.get(stepNs, TimeUnit.NANOSECONDS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        } catch (Throwable ignoredEach) {
                        }
                    }
                }
                int curRemaining = inFlight.size();
                long now = System.nanoTime();
                if (curRemaining < lastRemaining) {
                    lastRemaining = curRemaining;
                    lastProgressNs = now;
                } else if (now - lastProgressNs >= stallLimitNs) {
                    break;
                }
            }
        }
    }

    @Unique
    private static boolean chunking$isEagerSaveCandidate(ChunkHolder holder, ChunkAccess chunk) {
        return holder != null
                && chunk != null
                && holder.wasAccessibleSinceLastSave()
                && chunk.isUnsaved()
                && (chunk instanceof LevelChunk || chunk instanceof net.minecraft.world.level.chunk.ImposterProtoChunk);
    }

    @WrapMethod(method = "saveAllChunks")
    private void chunking$flushInFlightSavesOnSaveAll(boolean flush, Operation<Void> original) {
        if (!flush) {
            if (ModConfig.CLIENT_FPS_OPTIMIZATIONS && LoadPacer.isLiveGameplay()
                    && FrameGuard.get().hasActiveClientFrames()) {
                this.nextChunkSaveTime.clear();
                long nowMs = net.minecraft.util.Util.getMillis();
                long deadlineNs = System.nanoTime() + 4_000_000L;
                int saved = 0;
                ConcurrentHashMap<Long, CompletableFuture<Void>> inFlight = this.chunking$inFlightSaves;
                java.util.Collection<ChunkHolder> holders = this.visibleChunkMap.values();
                for (ChunkHolder holder : holders) {
                    ChunkAccess chunk = holder.getLatestChunk();
                    if (!chunking$isEagerSaveCandidate(holder, chunk)) {
                        continue;
                    }
                    long pos = holder.getPos().pack();
                    if (saved < 12
                            && System.nanoTime() < deadlineNs
                            && this.activeChunkWrites.get() < 16
                            && (inFlight == null || inFlight.size() < 16)) {
                        if (this.saveChunkIfNeeded(holder, nowMs)) {
                            saved++;
                            this.chunksToEagerlySave.remove(pos);
                            continue;
                        }
                    }
                    this.chunksToEagerlySave.add(pos);
                }
                return;
            }
            original.call(false);
            return;
        }
        this.chunking$inSaveAllFlush = true;
        try {
            original.call(true);
        } finally {
            this.chunking$inSaveAllFlush = false;
        }
    }

    @Inject(
            method = "saveAllChunks",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap;synchronize(Z)Ljava/util/concurrent/CompletableFuture;"
            )
    )
    private void chunking$drainPendingSavesBeforeSynchronize(boolean flush, CallbackInfo ci) {
        if (flush) {
            chunking$drainInFlightSaves(10L);
        }
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void chunking$drainInFlightSavesBeforeClose(CallbackInfo ci) {
        chunking$drainInFlightSaves(10L);
    }

    @Inject(method = "close", at = @At("TAIL"))
    private void chunking$shutdownDedicatedLightThread(CallbackInfo ci) {
        if (this.chunking$dedicatedLightExecutor != null
                && this.chunking$dedicatedLightExecutor != chunking$sharedLightPool) {
            this.chunking$dedicatedLightExecutor.shutdown();
            try {
                this.chunking$dedicatedLightExecutor.awaitTermination(5L, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        if (this.chunking$saveSerializerExecutor != null
                && this.chunking$saveSerializerExecutor != chunking$sharedClientSaveSerializer
                && this.chunking$saveSerializerExecutor != chunking$sharedServerSaveSerializer) {
            this.chunking$saveSerializerExecutor.shutdown();
            try {
                this.chunking$saveSerializerExecutor.awaitTermination(5L, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        RecentChunks c = this.chunking$recentSavedData;
        if (c != null) {
            c.clear();
        }
        RegionMask s = this.chunking$savedChunks;
        if (s != null) {
            s.clear();
        }
        RegionKinds t = this.chunking$chunkTypeTable;
        if (t != null) {
            t.clear();
        }
        this.chunking$typeRingKeys = null;
        this.chunking$typeRingHead = 0;
        this.chunking$typeRingFull = false;
    }

    @Inject(method = "markPosition", at = @At("HEAD"))
    private void chunking$recordPositionType(ChunkPos pos, ChunkType chunkType, CallbackInfo ci) {
        if (chunkType == ChunkType.LEVELCHUNK) {
            this.chunking$typeTable().setFull(pos.pack());
        } else {
            this.chunking$typeTable().setProto(pos.pack());
        }
    }

    @Inject(method = "markPositionReplaceable", at = @At("HEAD"))
    private void chunking$recordPositionReplaceable(ChunkPos pos, CallbackInfo ci) {
        this.chunking$typeTable().setProto(pos.pack());
    }

    @WrapOperation(
            method = "lambda$scheduleUnload$0",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap;save(Lnet/minecraft/world/level/chunk/ChunkAccess;)Z"
            ),
            require = 0
    )
    private boolean chunking$zeroCopySectionsDuringUnloadSave(
            ChunkMap instance,
            ChunkAccess chunk,
            Operation<Boolean> original
    ) {
        UnloadSaveCtx.enter();
        try {
            return original.call(instance, chunk);
        } finally {
            UnloadSaveCtx.exit();
        }
    }

    @WrapOperation(
            method = "lambda$scheduleUnload$0",
            at = @At(
                    value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2LongMap;remove(J)J"
            ),
            require = 0
    )
    private long chunking$evictCachesOnChunkUnload(
            it.unimi.dsi.fastutil.longs.Long2LongMap instance,
            long posLong,
            Operation<Long> original
    ) {
        long res = original.call(instance, posLong);
        this.chunksToEagerlySave.remove(posLong);
        long[] ring = this.chunking$typeRingKeys;
        if (ring == null) {
            ring = new long[CHUNKING$TYPE_RING_CAP];
            this.chunking$typeRingKeys = ring;
        }
        int idx = this.chunking$typeRingHead;
        boolean wasFull = this.chunking$typeRingFull;
        long expired = ring[idx];
        ring[idx] = posLong;
        idx++;
        if (idx >= CHUNKING$TYPE_RING_CAP) {
            idx = 0;
            this.chunking$typeRingFull = true;
        }
        this.chunking$typeRingHead = idx;
        if (wasFull && expired != posLong) {
            this.chunkTypeCache.remove(expired);
        }
        if ((Object) this.poiManager instanceof SectionStorageEvictAccess evict) {
            evict.chunking$evictUnloadedChunk(posLong);
        }
        return res;
    }

    @ModifyConstant(method = "setServerViewDistance", constant = @Constant(intValue = 32))
    private int chunking$unlockMaxServerViewDistance(int vanillaMax) {
        return Math.max(vanillaMax, ModConfig.FULL_CHUNK_RADIUS);
    }

    @ModifyArg(
            method = "setServerViewDistance",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap$DistanceManager;updatePlayerTickets(I)V"
            ),
            index = 0
    )
    private int chunking$boundFullChunkTicketRadius(int viewDistance) {
        return ModConfig.effectiveFullChunkRadius(viewDistance);
    }

    // lower unload cap live, higher when headless
    @ModifyVariable(method = "processUnloads", at = @At("HEAD"), argsOnly = true)
    private BooleanSupplier chunking$budgetProcessUnloadsTime(BooleanSupplier hasTimeLeft) {
        if (this.chunking$inSaveAllFlush
                || (this.level != null && this.level.getServer() != null && !this.level.getServer().isRunning())) {
            return hasTimeLeft;
        }
        FrameGuard gov = FrameGuard.get();
        ConcurrentHashMap<Long, CompletableFuture<Void>> inFlight = this.chunking$inFlightSaves;
        int maxInFlightSaves = gov.hasActiveClientFrames()
                ? 512
                : Math.max(1024, ModConfig.WORLDGEN_WORKERS * 32);
        if (inFlight != null && inFlight.size() >= maxInFlightSaves) {
            return () -> false;
        }
        int pending = this.pendingUnloads.size() + this.toDrop.size();
        double liveFree = gov.hasActiveClientFrames() ? chunking$liveHeapFreeFraction() : 1.0D;
        double liveFreeThresh = FrameGuard.isConcurrentLowPauseGc() ? 0.10D : 0.25D;
        long budgetNs;
        if (gov.hasActiveClientFrames()) {
            if (pending > 2048) {
                budgetNs = gov.isServerTickPressured() ? 1_500_000L : 3_500_000L;
            } else if (pending > 512) {
                budgetNs = gov.isServerTickPressured() ? 1_100_000L : 2_500_000L;
            } else if (pending > 192) {
                budgetNs = gov.isServerTickPressured() ? 700_000L : 1_500_000L;
            } else if (gov.isServerTickPressured()) {
                budgetNs = 450_000L;
            } else {
                budgetNs = pending > 64 ? 1_000_000L : 750_000L;
            }
            if (liveFree < liveFreeThresh) {
                budgetNs = Math.max(budgetNs, 4_000_000L);
            }
        } else if (!this.level.players().isEmpty()) {
            double lastMs = TickBudget.lastRecordedTickMs();
            if (gov.level() == FrameGuard.Level.SEVERE || lastMs > 35.0D) {
                budgetNs = pending > 3072 ? 3_000_000L : 1_500_000L;
            } else if (gov.isServerTickPressured() || lastMs > 25.0D) {
                budgetNs = pending > 3072 ? 5_000_000L
                        : (pending > 1024 ? 3_000_000L : 1_500_000L);
            } else {
                budgetNs = pending > 3072 ? 10_000_000L
                        : (pending > 1536 ? 6_000_000L
                        : (pending > 384 ? 4_000_000L
                        : (pending > 96 ? 2_500_000L : 1_500_000L)));
            }
        } else {
            budgetNs = pending > 3072 ? 20_000_000L
                    : (pending > 1536 ? 14_000_000L
                    : (pending > 384 ? 8_000_000L
                    : (pending > 96 ? 3_500_000L : 1_500_000L)));
        }
        final long deadlineNs = System.nanoTime() + budgetNs;
        final int maxUnloadsPerTick = gov.hasActiveClientFrames()
                ? (liveFree < liveFreeThresh
                        ? (pending > 1024 ? 36 : 28)
                        : (pending > 2048 ? 36 : (pending > 1024 ? 28 : (pending > 512 ? 24 : (pending > 128 ? 16 : 10)))))
                : (!this.level.players().isEmpty()
                        ? (pending > 3072 ? 64 : 32)
                        : Math.max(64, ModConfig.WORLDGEN_WORKERS * 4));
        final int[] count = new int[1];
        return () -> {
            if (count[0]++ >= maxUnloadsPerTick) {
                return false;
            }
            return hasTimeLeft.getAsBoolean() && System.nanoTime() < deadlineNs;
        };
    }

    @WrapMethod(method = "save(Lnet/minecraft/world/level/chunk/ChunkAccess;)Z")
    private boolean chunking$wrapSaveWithCleanup(ChunkAccess chunk, Operation<Boolean> original) {
        boolean prevHasPos = this.chunking$hasSavingChunkPos;
        long prevPos = this.chunking$savingChunkPos;
        SerializableChunkData prevData = this.chunking$savingChunkData;
        boolean prevHasAtt = this.chunking$savingChunkHasAttachments;
        CompletableFuture<CompoundTag> prevFuture = this.chunking$saveTagFuture;
        this.chunking$hasSavingChunkPos = true;
        this.chunking$savingChunkPos = chunk.getPos().pack();
        this.chunking$savingChunkData = null;
        this.chunking$savingChunkHasAttachments = false;
        this.chunking$saveTagFuture = null;
        try {
            return original.call(chunk);
        } finally {
            this.chunking$hasSavingChunkPos = prevHasPos;
            this.chunking$savingChunkPos = prevPos;
            this.chunking$savingChunkData = prevData;
            this.chunking$savingChunkHasAttachments = prevHasAtt;
            this.chunking$saveTagFuture = prevFuture;
        }
    }

    @WrapOperation(
            method = "save(Lnet/minecraft/world/level/chunk/ChunkAccess;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/storage/SerializableChunkData;copyOf(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/ChunkAccess;)Lnet/minecraft/world/level/chunk/storage/SerializableChunkData;"
            ),
            require = 0
    )
    private SerializableChunkData chunking$captureSerializableChunkData(
            ServerLevel lvl,
            ChunkAccess chunk,
            Operation<SerializableChunkData> original
    ) {
        SerializableChunkData data = original.call(lvl, chunk);
        long packed = chunk.getPos().pack();
        this.chunking$savedChunksSet().add(packed);
        if (chunk.getPersistedStatus().getChunkType() == ChunkType.LEVELCHUNK) {
            this.chunking$typeTable().setFull(packed);
        } else {
            this.chunking$typeTable().setProto(packed);
        }
        this.chunking$savingChunkData = data;
        this.chunking$savingChunkHasAttachments = DirectChunkEncoder.hasChunkAttachments(chunk)
                || DirectChunkEncoder.hasSerializedAttachments(data);
        return data;
    }

    @Redirect(
            method = "save(Lnet/minecraft/world/level/chunk/ChunkAccess;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"
            ),
            require = 0
    )
    @SuppressWarnings("unchecked")
    private <T> CompletableFuture<T> chunking$boundAndDeferSaveSerialization(
            Supplier<T> supplier,
            Executor originalExecutor
    ) {
        final long packedPos = this.chunking$hasSavingChunkPos ? this.chunking$savingChunkPos : Long.MIN_VALUE;
        if (this.chunking$hasSavingChunkPos) {
            this.chunking$savedChunksSet().add(packedPos);
        }
        ExecutorService exec = this.chunking$saveSerializerExecutor;
        if (exec == null) {
            boolean isClient = ModConfig.isClientEnvironment()
                    || FrameGuard.get().hasActiveClientFrames();
            if (isClient) {
                exec = chunking$sharedClientSaveSerializer;
                if (exec == null) {
                    synchronized (CHUNKING$CLIENT_SAVE_POOL_LOCK) {
                        exec = chunking$sharedClientSaveSerializer;
                        if (exec == null) {
                            int prio = com.chunking.engine.scheduler.WorkerPool.workerThreadPriority(true);
                            int cpus = Math.max(1, Runtime.getRuntime().availableProcessors());
                            int saveThreads = Math.max(2, Math.min(3, cpus / 6));
                            ThreadPoolExecutor pool = new ThreadPoolExecutor(
                                    saveThreads,
                                    saveThreads,
                                    60L,
                                    TimeUnit.SECONDS,
                                    new java.util.concurrent.LinkedBlockingQueue<>(),
                                    r -> {
                                        Thread t = new Thread(() -> {
                                            com.chunking.engine.base.core.ThreadHints.preferBackgroundECoreCurrentThread();
                                            r.run();
                                        }, "Chunking-SaveSer-" + CHUNKING$SAVE_SERIALIZER_IDS.getAndIncrement());
                                        t.setDaemon(true);
                                        t.setPriority(prio);
                                        return t;
                                    }
                            );
                            pool.allowCoreThreadTimeOut(true);
                            exec = pool;
                            chunking$sharedClientSaveSerializer = exec;
                        }
                    }
                }
                this.chunking$saveSerializerExecutor = exec;
            } else {
                exec = chunking$sharedServerSaveSerializer;
                if (exec == null) {
                    synchronized (CHUNKING$SERVER_SAVE_POOL_LOCK) {
                        exec = chunking$sharedServerSaveSerializer;
                        if (exec == null) {
                            int workers = Math.max(1, ModConfig.WORLDGEN_WORKERS);
                            int threads = Math.max(2, Math.min(32, (workers + 2) / 3));
                            int prio = Thread.NORM_PRIORITY;
                            ThreadPoolExecutor pool = new ThreadPoolExecutor(
                                    threads,
                                    threads,
                                    60L,
                                    TimeUnit.SECONDS,
                                    new java.util.concurrent.LinkedBlockingQueue<>(),
                                    r -> {
                                        Thread t = new Thread(() -> {
                                            com.chunking.engine.base.core.ThreadHints.preferBackgroundECoreCurrentThread();
                                            r.run();
                                        }, "Chunking-SaveSer-" + CHUNKING$SAVE_SERIALIZER_IDS.getAndIncrement());
                                        t.setDaemon(true);
                                        t.setPriority(prio);
                                        return t;
                                    }
                            );
                            pool.allowCoreThreadTimeOut(true);
                            exec = pool;
                            chunking$sharedServerSaveSerializer = pool;
                        }
                    }
                }
                this.chunking$saveSerializerExecutor = exec;
            }
        }
        final SerializableChunkData savingData = this.chunking$savingChunkData;
        final boolean hasAttachments = this.chunking$savingChunkHasAttachments;
        CompletableFuture<T> future = CompletableFuture.supplyAsync(() -> {
            if (savingData != null && !hasAttachments && packedPos != Long.MIN_VALUE
                    && ModConfig.FAST_ASYNC_SAVING && ModConfig.FAST_CHUNK_ENCODER) {
                try {
                    byte[] directFrame = DirectChunkEncoder.tryEncodeDeflateFrame(savingData);
                    if (directFrame != null) {
                        return (T) EncodedCache.wrapPreEncodedFrame(directFrame);
                    }
                } catch (Throwable ignored) {
                }
            }
            T result = supplier.get();
            if (result instanceof CompoundTag tag && packedPos != Long.MIN_VALUE) {
                try {
                    byte[] frame = EncodedCache.encodeDeflateFrame(tag);
                    if (frame != null) {
                        return (T) EncodedCache.wrapPreEncodedFrame(frame);
                    }
                } catch (Throwable ignored) {
                }
            }
            return result;
        }, exec);
        CompletableFuture<CompoundTag> tagFuture = (CompletableFuture<CompoundTag>) future;
        this.chunking$saveTagFuture = tagFuture;
        if (savingData != null && packedPos != Long.MIN_VALUE) {
            CompletableFuture<Void> doneSignal = tagFuture.thenRun(() -> {});
            this.chunking$recentCache().put(packedPos, savingData, doneSignal);
        }
        return future;
    }

    @WrapOperation(
            method = "save(Lnet/minecraft/world/level/chunk/ChunkAccess;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap;write(Lnet/minecraft/world/level/ChunkPos;Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;"
            ),
            require = 0
    )
    private CompletableFuture<Void> chunking$nonBlockingWriteAfterSerialize(
            ChunkMap instance,
            ChunkPos pos,
            Supplier<CompoundTag> originalSupplier,
            Operation<CompletableFuture<Void>> original
    ) {
        CompletableFuture<CompoundTag> tagFuture = this.chunking$saveTagFuture;
        if (tagFuture != null) {
            this.chunking$saveTagFuture = null;
            Long key = Long.valueOf(chunking$mix64(pos.pack()));
            ConcurrentHashMap<Long, CompletableFuture<Void>> inFlight = this.chunking$inFlightSavesMap();
            CompletableFuture<Void> enqueuedSignal = new CompletableFuture<>();
            CompletableFuture<Void> prev = inFlight.put(key, enqueuedSignal);
            CompletableFuture<CompoundTag> orderedTag = (prev == null)
                    ? tagFuture
                    : prev.handle((v, e) -> null).thenCombine(tagFuture, (ignored, tag) -> tag);
            CompletableFuture<Void> writeFuture = orderedTag.thenCompose(tag -> {
                try {
                    return original.call(instance, pos, (Supplier<CompoundTag>) () -> tag);
                } finally {
                    enqueuedSignal.complete(null);
                    inFlight.remove(key, enqueuedSignal);
                }
            });
            writeFuture.whenComplete((v, err) -> {
                if (!enqueuedSignal.isDone()) {
                    enqueuedSignal.complete(null);
                    inFlight.remove(key, enqueuedSignal);
                }
            });
            return writeFuture;
        }
        return original.call(instance, pos, originalSupplier);
    }

    @Inject(method = "isExistingChunkFull", at = @At("HEAD"), cancellable = true)
    private void chunking$fastIsExistingChunkFull(ChunkPos pos, CallbackInfoReturnable<Boolean> cir) {
        long packed = pos.pack();
        int tableState = this.chunking$typeTable().get(packed);
        if (tableState == RegionKinds.STATE_FULL) {
            cir.setReturnValue(Boolean.TRUE);
            return;
        }
        if (tableState == RegionKinds.STATE_PROTO) {
            cir.setReturnValue(Boolean.FALSE);
            return;
        }
        byte cachedType = this.chunkTypeCache.get(packed);
        if (cachedType != 0) {
            boolean isFull = cachedType == 1;
            if (isFull) {
                this.chunking$typeTable().setFull(packed);
            } else {
                this.chunking$typeTable().setProto(packed);
            }
            cir.setReturnValue(Boolean.valueOf(isFull));
            return;
        }
        RecentChunks recent = this.chunking$recentSavedData;
        if (recent != null) {
            int typeFlag = recent.peekChunkType(packed);
            if (typeFlag == 1) {
                this.chunking$typeTable().setFull(packed);
                this.markPosition(pos, ChunkType.LEVELCHUNK);
                cir.setReturnValue(Boolean.TRUE);
                return;
            } else if (typeFlag == -1) {
                this.chunking$typeTable().setProto(packed);
                this.markPositionReplaceable(pos);
                cir.setReturnValue(Boolean.FALSE);
                return;
            }
        }
        RegionMask saved = this.chunking$savedChunks;
        if ((saved == null || !saved.contains(packed))
                && ((SimpleRegionStorageAccessor) (Object) this).chunking$getWorker()
                instanceof RegionStorageAccess access
                && !access.chunking$hasPreExistingRegionFile(pos.getRegionX(), pos.getRegionZ())) {
            this.chunking$typeTable().setProto(packed);
            this.markPositionReplaceable(pos);
            cir.setReturnValue(Boolean.FALSE);
        }
    }

    @WrapMethod(method = "scheduleChunkLoad(Lnet/minecraft/world/level/ChunkPos;)Ljava/util/concurrent/CompletableFuture;")
    private CompletableFuture<ChunkAccess> chunking$fastLoadFromRecentSavedData(
            ChunkPos pos,
            Operation<CompletableFuture<ChunkAccess>> original
    ) {
        long packedPos = pos.pack();
        RecentChunks.LoadResult res = this.chunking$recentCache().acquireForLoad(packedPos);
        if (res == null) {
            ConcurrentHashMap<Long, CompletableFuture<Void>> inFlight = this.chunking$inFlightSaves;
            CompletableFuture<Void> pendingSave = inFlight != null ? inFlight.get(Long.valueOf(chunking$mix64(packedPos))) : null;
            if (pendingSave != null && !pendingSave.isDone()) {
                return pendingSave.handle((v, e) -> null)
                        .thenComposeAsync(ignored -> original.call(pos), this.mainThreadExecutor);
            }
            RegionMask saved = this.chunking$savedChunks;
            if ((saved == null || !saved.contains(packedPos))
                    && ((SimpleRegionStorageAccessor) (Object) this).chunking$getWorker()
                    instanceof RegionStorageAccess access
                    && !access.chunking$hasPreExistingRegionFile(pos.getRegionX(), pos.getRegionZ())) {
                this.poiManager.prefetch(pos.x(), pos.z());
                return CompletableFuture.completedFuture(this.createEmptyChunk(pos));
            }
            return original.call(pos);
        }
        CompletableFuture<?> poiFuture = this.poiManager.prefetch(pos.x(), pos.z());
        if (poiFuture == null) {
            poiFuture = CompletableFuture.completedFuture(null);
        }
        return res.serializeDone()
                .handle((ignored, err) -> {
                    if (err != null) {
                        return null;
                    }
                    return res.data();
                })
                .thenCombineAsync(poiFuture, (data, ignored) -> {
                    if (data == null) {
                        return null;
                    }
                    net.minecraft.util.profiling.Profiler.get().incrementCounter("chunkLoad");
                    ChunkAccess chunk = data.read(
                            this.level,
                            this.poiManager,
                            ((SimpleRegionStorage) (Object) this).storageInfo(),
                            pos
                    );
                    this.markPosition(pos, chunk.getPersistedStatus().getChunkType());
                    return chunk;
                }, this.mainThreadExecutor)
                .thenCompose(chunk -> chunk != null ? CompletableFuture.completedFuture(chunk) : original.call(pos))
                .exceptionallyAsync(ex -> this.handleChunkLoadFailure(ex, pos), this.mainThreadExecutor);
    }

    // O(1) size instead of scanning queue
    @Redirect(
            method = "processUnloads",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/Queue;size()I"
            )
    )
    private int chunking$fastUnloadQueueSize(Queue<?> queue) {
        if (queue == this.unloadQueue) {
            if (this.chunking$inSaveAllFlush
                    || (this.level != null && this.level.getServer() != null && !this.level.getServer().isRunning())) {
                return this.pendingUnloads.size();
            }
            int sz = this.pendingUnloads.size();
            FrameGuard gov = FrameGuard.get();
            if (gov.hasActiveClientFrames()) {
                return (!gov.isServerTickPressured() && sz > 2048)
                        ? 2000 + Math.min(12, (sz - 2048) >> 6)
                        : 0;
            }
            if (!this.level.players().isEmpty()) {
                if (gov.isServerTickPressured() || TickBudget.lastRecordedTickMs() > 25.0D) {
                    return sz > 3072 ? 2000 + Math.min(8, ((sz - 3072) >> 6) + 1) : 0;
                }
                return sz > 1536 ? 2000 + Math.min(32, ((sz - 1536) >> 4) + 4) : 0;
            }
            return sz > 256 ? 2000 + Math.min(256, ((sz - 256) >> 3) + 24) : 0;
        }
        return queue.size();
    }

    @Redirect(
            method = "processUnloads",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap;saveChunksEagerly(Ljava/util/function/BooleanSupplier;)V"
            ),
            require = 0
    )
    private void chunking$skipMidTickEagerAutosaveDuringMotion(ChunkMap instance, BooleanSupplier hasTimeLeft) {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS && LoadPacer.isLiveGameplay()
                && FrameGuard.get().hasActiveClientFrames()) {
            int sz = this.chunksToEagerlySave.size();
            if (sz > 4096) {
                chunking$drainEagerChunksBounded(2);
            }
            // let MinecraftServerAutosaveMixin own stationary idle saves
            if (!ModConfig.IDLE_AUTOSAVE && sz > 0
                    && !FrameGuard.get().isServerTickPressured()
                    && TickBudget.lastRecordedTickMs() <= 16.0D
                    && TaskQueue.inFlightCount() == 0) {
                MoveTracker.PlayerMotion[] motions =
                        ChunkEngine.get().velocityTracker().getAnyActiveMotions();
                boolean moving = false;
                if (motions != null) {
                    for (int i = 0; i < motions.length; i++) {
                        MoveTracker.PlayerMotion m = motions[i];
                        if (m != null && m.speedXZ >= 0.15D) {
                            moving = true;
                            break;
                        }
                    }
                }
                if (!moving) {
                    chunking$drainEagerChunksBounded(1);
                }
            }
            return;
        }
        if (this.activeChunkWrites.get() > 16
                || this.pendingUnloads.size() > 32
                || TaskQueue.inFlightCount() > 4
                || FrameGuard.get().isServerTickPressured()
                || TickBudget.lastRecordedTickMs() > 25.0D) {
            return;
        }
        MoveTracker.PlayerMotion[] motions =
                ChunkEngine.get().velocityTracker().getAnyActiveMotions();
        if (motions != null) {
            for (int i = 0; i < motions.length; i++) {
                MoveTracker.PlayerMotion m = motions[i];
                if (m != null && m.speedXZ >= 0.15D) {
                    if (this.chunksToEagerlySave.size() > 64) {
                        chunking$drainEagerChunksBounded(2);
                    }
                    return;
                }
            }
        }
        this.saveChunksEagerly(hasTimeLeft);
    }

    @Unique
    private void chunking$drainEagerChunksBounded(int maxCount) {
        if (this.level.noSave() || this.chunksToEagerlySave.isEmpty() || maxCount <= 0) {
            return;
        }
        int writeCap = ModConfig.isClientEnvironment() ? 16 : 128;
        if (this.activeChunkWrites.get() >= writeCap) {
            return;
        }
        ConcurrentHashMap<Long, CompletableFuture<Void>> inFlight = this.chunking$inFlightSaves;
        if (inFlight != null && inFlight.size() >= writeCap) {
            return;
        }
        long nowMs = net.minecraft.util.Util.getMillis();
        it.unimi.dsi.fastutil.longs.LongIterator it = this.chunksToEagerlySave.iterator();
        int saved = 0;
        int scanned = 0;
        while (it.hasNext() && scanned++ < 64 && saved < maxCount) {
            long pos = it.nextLong();
            ChunkHolder holder = this.visibleChunkMap.get(pos);
            ChunkAccess chunk = holder != null ? holder.getLatestChunk() : null;
            if (!chunking$isEagerSaveCandidate(holder, chunk)) {
                it.remove();
                continue;
            }
            if (this.saveChunkIfNeeded(holder, nowMs)) {
                it.remove();
                saved++;
            }
        }
    }

    @WrapMethod(method = "processUnloads")
    private void chunking$deferLightEvictionDuringUnloadBatch(BooleanSupplier hasTimeLeft, Operation<Void> original) {
        boolean prev = this.chunking$inProcessUnloads;
        this.chunking$inProcessUnloads = true;
        try {
            original.call(hasTimeLeft);
        } finally {
            this.chunking$inProcessUnloads = prev;
            if (!prev && this.chunking$deferredLightUnloads != null && !this.chunking$deferredLightUnloads.isEmpty()) {
                java.util.ArrayList<ChunkPos> deferred = this.chunking$deferredLightUnloads;
                Operation<Void> op = this.chunking$deferredLightUpdateOp;
                if (op != null) {
                    int n = deferred.size();
                    for (int i = 0; i < n; i++) {
                        op.call(this.lightEngine, deferred.get(i));
                    }
                    this.lightEngine.tryScheduleUpdate();
                }
                deferred.clear();
                this.chunking$deferredLightUpdateOp = null;
            }
        }
    }

    @WrapOperation(
            method = "lambda$scheduleUnload$0",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ThreadedLevelLightEngine;updateChunkStatus(Lnet/minecraft/world/level/ChunkPos;)V"
            ),
            require = 0
    )
    private void chunking$deferUnloadLightStatus(
            net.minecraft.server.level.ThreadedLevelLightEngine engine,
            ChunkPos pos,
            Operation<Void> original
    ) {
        if (this.chunking$inProcessUnloads) {
            if (this.chunking$deferredLightUnloads == null) {
                this.chunking$deferredLightUnloads = new java.util.ArrayList<>(64);
            }
            this.chunking$deferredLightUpdateOp = original;
            this.chunking$deferredLightUnloads.add(pos);
            return;
        }
        original.call(engine, pos);
    }

    @WrapOperation(
            method = "lambda$scheduleUnload$0",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ThreadedLevelLightEngine;tryScheduleUpdate()V"
            ),
            require = 0
    )
    private void chunking$deferUnloadLightSchedule(
            net.minecraft.server.level.ThreadedLevelLightEngine engine,
            Operation<Void> original
    ) {
        if (this.chunking$inProcessUnloads) {
            return;
        }
        original.call(engine);
    }

    @WrapMethod(method = "move")
    private void chunking$wakeDistanceUpdatesOnChunkCrossing(ServerPlayer player, Operation<Void> original) {
        long oldChunk = player.getLastSectionPos().chunk().pack();
        original.call(player);
        if (player.chunkPosition().pack() != oldChunk
                && (Object) this.level.getChunkSource() instanceof DistanceCoalesceAccess acc) {
            acc.chunking$resetDistanceCoalesce();
        }
    }

    @Unique
    private static double chunking$liveHeapFreeFraction() {
        Runtime rt = Runtime.getRuntime();
        long max = rt.maxMemory();
        if (max <= 0L || max == Long.MAX_VALUE) {
            return 1.0D;
        }
        long used = Math.max(0L, rt.totalMemory() - rt.freeMemory());
        return Math.max(0.0D, Math.min(1.0D, (double) (max - used) / (double) max));
    }

    @Override
    public void chunking$emergencyRelieveMemory(long urgentPacked) {
        if (this.chunking$inProcessUnloads || this.chunking$inEmergencyUnload) {
            return;
        }
        double liveFree = Math.min(FrameGuard.get().heapFreeHeadroom(), chunking$liveHeapFreeFraction());
        double liveFreeThresh = FrameGuard.isConcurrentLowPauseGc() ? 0.10D : 0.25D;
        RecentChunks rc = this.chunking$recentSavedData;
        if (rc != null && liveFree < liveFreeThresh) {
            rc.clear();
        }
        if (this.pendingUnloads.size() <= 32 && liveFree >= liveFreeThresh) {
            return;
        }
        this.chunking$inEmergencyUnload = true;
        try {
            int maxEmergency = liveFree < (liveFreeThresh - 0.04D) ? 36 : 24;
            long deadlineNs = System.nanoTime() + (liveFree < (liveFreeThresh - 0.04D) ? 3_000_000L : 2_000_000L);
            int[] cnt = new int[1];
            this.processUnloads(() -> cnt[0]++ < maxEmergency && System.nanoTime() < deadlineNs);
        } catch (Throwable ignored) {
        } finally {
            this.chunking$inEmergencyUnload = false;
        }
    }

    @Override
    public boolean chunking$saveOneEagerChunkIfIdle() {
        if (this.level.noSave() || this.chunksToEagerlySave.isEmpty()) {
            return false;
        }
        int writeCap = ModConfig.isClientEnvironment() ? 16 : 128;
        if (this.activeChunkWrites.get() >= writeCap) {
            return false;
        }
        ConcurrentHashMap<Long, CompletableFuture<Void>> inFlight = this.chunking$inFlightSaves;
        if (inFlight != null && inFlight.size() >= writeCap) {
            return false;
        }
        long nowMs = net.minecraft.util.Util.getMillis();
        it.unimi.dsi.fastutil.longs.LongIterator it = this.chunksToEagerlySave.iterator();
        int scanned = 0;
        while (it.hasNext() && scanned++ < 256) {
            long pos = it.nextLong();
            ChunkHolder holder = this.visibleChunkMap.get(pos);
            ChunkAccess chunk = holder != null ? holder.getLatestChunk() : null;
            if (!chunking$isEagerSaveCandidate(holder, chunk)) {
                it.remove();
                continue;
            }
            if (this.saveChunkIfNeeded(holder, nowMs)) {
                it.remove();
                return true;
            }
        }
        return false;
    }
}
