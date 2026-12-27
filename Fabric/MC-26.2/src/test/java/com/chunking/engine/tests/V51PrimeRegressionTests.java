package com.chunking.engine.tests;

import com.chunking.engine.io.RecentChunks;
import com.chunking.engine.scheduler.FrameGuard;
import com.chunking.engine.scheduler.FrameGuardProbe;
import com.chunking.engine.scheduler.LoadPacer;
import com.chunking.engine.scheduler.TaskQueue;
import com.chunking.engine.scheduler.TickBudget;
import it.unimi.dsi.fastutil.shorts.ShortList;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Targeted regression tests for Chunking-v51-prime pure bug & safety fixes.
 */
public final class V51PrimeRegressionTests {
    private V51PrimeRegressionTests() {}

    public static void runAll() {
        testTaskQueueNestedUrgentStack();
        testRecentChunksAcquireClearIfTierRace();
        testLoadPacerManagedBlockNeverDeadlocksWithoutUrgentChunk();
        testFrameGuardAtomicElasticCapSafety();
        testManagedBlockWaitUnthrottlesWithoutUrgentChunk();
        testFrameGuardInitialLoadLoadingScreenFullSpeedAndGentleInGame();
        testAreaLockSingleCellExcludesOverlappingFeatures();
        testFrameGuardResetClearsActiveClientFrames();
        testStageTimerResetClearsCounters();
        testLoadPacerResetClearsStoppingFlag();
        testDirectChunkEncoderScalableLuxWhitelist();
        System.out.println("[PASS] V51PrimeRegressionTests (11/11)");
    }

    private static void testTaskQueueNestedUrgentStack() {
        long a = ChunkPos.pack(10, 20);
        long b = ChunkPos.pack(30, 40);
        TaskQueue.recordSyncChunkCandidate(10, 20);
        TaskQueue.enterUrgentManagedBlock();
        if (TaskQueue.urgentChunkPacked() != a) {
            throw new AssertionError("Expected urgent chunk A, got=" + TaskQueue.urgentChunkPacked());
        }
        TaskQueue.recordSyncChunkCandidate(30, 40);
        TaskQueue.enterUrgentManagedBlock();
        if (TaskQueue.urgentChunkPacked() != b) {
            throw new AssertionError("Expected urgent chunk B on nested push, got=" + TaskQueue.urgentChunkPacked());
        }
        TaskQueue.exitUrgentManagedBlock();
        if (TaskQueue.urgentChunkPacked() != a) {
            throw new AssertionError("Expected urgent chunk A restored after nested pop, got=" + TaskQueue.urgentChunkPacked());
        }
        TaskQueue.exitUrgentManagedBlock();
    }

    private static void testRecentChunksAcquireClearIfTierRace() {
        RecentChunks rc = new RecentChunks(128, 64, 64);
        long p = ChunkPos.pack(5, 6);
        SerializableChunkData dummy = new SerializableChunkData(
                null, new ChunkPos(5, 6), -4, 0L, 0L,
                ChunkStatus.FULL,
                null, null, UpgradeData.EMPTY,
                new long[0], Map.of(),
                new ChunkAccess.PackedTicks(List.of(), List.of()),
                new ShortList[0], true,
                List.of(), List.of(), List.of(),
                new CompoundTag()
        );
        rc.put(p, dummy, CompletableFuture.completedFuture(null));
        RecentChunks.LoadResult got = rc.acquireForLoad(p);
        if (got == null || got.data() != dummy) {
            throw new AssertionError("Expected cached entry from RecentChunks.acquireForLoad");
        }
        if (rc.acquireForLoad(p) != null) {
            throw new AssertionError("Expected entry to be consumed once");
        }
    }

    private static void testLoadPacerManagedBlockNeverDeadlocksWithoutUrgentChunk() {
        LoadPacer.resetForTest();
        Executor exec = Runnable::run;
        AtomicInteger ran = new AtomicInteger();
        LoadPacer.enqueue("minecraft:overworld", 100, 100, () -> { ran.incrementAndGet(); return 1; }, exec);
        LoadPacer.enqueue("minecraft:overworld", 101, 101, () -> { ran.incrementAndGet(); return 2; }, exec);
        while (TaskQueue.urgentChunkPacked() != TaskQueue.NO_URGENT_CHUNK) {
            TaskQueue.exitUrgentManagedBlock();
        }
        TickBudget.enterManagedBlock();
        try {
            if (!LoadPacer.pollOne(exec) || !LoadPacer.pollOne(exec)) {
                throw new AssertionError("LoadPacer.pollOne refused to drain during managedBlock without urgent chunk");
            }
        } finally {
            TickBudget.exitManagedBlock();
            LoadPacer.resetForTest();
        }
        if (ran.get() != 2) {
            throw new AssertionError("Expected both promotions drained during managedBlock, ran=" + ran.get());
        }
    }

    private static void testFrameGuardAtomicElasticCapSafety() {
        FrameGuard gov = FrameGuard.get();
        gov.resetSession();
        int cap = gov.inFlightCap(6);
        if (cap <= 0) {
            throw new AssertionError("Expected positive inFlightCap after reset, got=" + cap);
        }
    }

    private static void testManagedBlockWaitUnthrottlesWithoutUrgentChunk() {
        if (TaskQueue.isServerBlockedOnChunks()) {
            throw new AssertionError("Expected isServerBlockedOnChunks=false initially");
        }
        TaskQueue.enterManagedBlockWait();
        try {
            if (!TaskQueue.isServerBlockedOnChunks()) {
                throw new AssertionError("Expected isServerBlockedOnChunks=true after enterManagedBlockWait");
            }
            TaskQueue.enterManagedBlockWait();
            TaskQueue.exitManagedBlockWait();
            if (!TaskQueue.isServerBlockedOnChunks()) {
                throw new AssertionError("Expected isServerBlockedOnChunks=true on nested wait");
            }
        } finally {
            TaskQueue.exitManagedBlockWait();
        }
        if (TaskQueue.isServerBlockedOnChunks()) {
            throw new AssertionError("Expected isServerBlockedOnChunks=false after balanced exit");
        }
    }

    private static void testFrameGuardInitialLoadLoadingScreenFullSpeedAndGentleInGame() {
        FrameGuard gov = FrameGuard.get();
        boolean prev = com.chunking.engine.base.config.ModConfig.CLIENT_FPS_OPTIMIZATIONS;
        try {
            com.chunking.engine.base.config.ModConfig.CLIENT_FPS_OPTIMIZATIONS = true;
            FrameGuardProbe.init(6);
            gov.setIntegratedGpu(false);
            gov.notifyWorldLoadStart();
            int loadingScreenCap = gov.inFlightCap(6);
            if (loadingScreenCap < 6) {
                throw new AssertionError("Expected loading screen inFlightCap(6) >= 6, got=" + loadingScreenCap);
            }
            FrameGuardProbe.feedFrame(16.6D);
            int inGameInitCap = gov.inFlightCap(6);
            if (inGameInitCap < 2 || inGameInitCap > 3) {
                throw new AssertionError("Expected in-game initial load inFlightCap(6) in 2..3, got=" + inGameInitCap);
            }
        } finally {
            com.chunking.engine.base.config.ModConfig.CLIENT_FPS_OPTIMIZATIONS = prev;
            gov.stop();
        }
    }

    private static void testAreaLockSingleCellExcludesOverlappingFeatures() {
        com.chunking.engine.scheduler.AreaLock lock = new com.chunking.engine.scheduler.AreaLock();
        CompletableFuture<Void> lightStarted = new CompletableFuture<>();
        CompletableFuture<Void> releaseLight = new CompletableFuture<>();
        AtomicInteger overlapViolations = new AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean lightActive = new java.util.concurrent.atomic.AtomicBoolean();

        CompletableFuture<String> lightF = lock.executeSingleCellAsyncFuture(10, 10, () -> {
            lightActive.set(true);
            lightStarted.complete(null);
            return releaseLight.thenApply(ignored -> {
                lightActive.set(false);
                return "light-done";
            });
        });
        lightStarted.join();

        CompletableFuture<String> featureF = lock.executeAsync(11, 10, 1, () -> {
            if (lightActive.get()) {
                overlapViolations.incrementAndGet();
            }
            return "feature-done";
        }, Runnable::run);

        if (featureF.isDone()) {
            throw new AssertionError("Overlapping radius-1 FEATURES ran while radius-0 INITIALIZE_LIGHT held (10,10)");
        }
        releaseLight.complete(null);
        if (!"light-done".equals(lightF.join()) || !"feature-done".equals(featureF.join())) {
            throw new AssertionError("Expected both light and feature futures to complete cleanly");
        }
        if (overlapViolations.get() != 0) {
            throw new AssertionError("Detected overlap between INITIALIZE_LIGHT and neighbor FEATURES: " + overlapViolations.get());
        }
    }

    private static void testFrameGuardResetClearsActiveClientFrames() {
        FrameGuard gov = FrameGuard.get();
        FrameGuardProbe.init(6);
        try {
            FrameGuardProbe.feedFrame(16.6D);
            if (!gov.hasActiveClientFrames()) {
                throw new AssertionError("Expected hasActiveClientFrames=true after feedFrame");
            }
            gov.resetSession();
            if (gov.hasActiveClientFrames()) {
                throw new AssertionError("Expected hasActiveClientFrames=false after resetSession()");
            }
        } finally {
            gov.stop();
        }
    }

    private static void testStageTimerResetClearsCounters() {
        com.chunking.engine.base.core.StageTimer timer = new com.chunking.engine.base.core.StageTimer();
        timer.record(com.chunking.engine.base.core.StageTimer.Stage.NOISE, 5_000_000L);
        if (timer.totalOps(com.chunking.engine.base.core.StageTimer.Stage.NOISE) != 1L) {
            throw new AssertionError("Expected 1 recorded op before reset");
        }
        timer.reset();
        if (timer.totalOps(com.chunking.engine.base.core.StageTimer.Stage.NOISE) != 0L) {
            throw new AssertionError("Expected 0 ops after StageTimer.reset()");
        }
    }

    private static void testLoadPacerResetClearsStoppingFlag() {
        LoadPacer.resetForTest();
        Executor exec = Runnable::run;
        AtomicInteger ran = new AtomicInteger();
        LoadPacer.enqueue("minecraft:overworld", 200, 200, () -> { ran.incrementAndGet(); return 1; }, exec);
        LoadPacer.resetSession();
        if (ran.get() != 1) {
            throw new AssertionError("Expected LoadPacer.resetSession() to flush queued promotions before clearing");
        }
        LoadPacer.enqueue("minecraft:overworld", 201, 201, () -> { ran.incrementAndGet(); return 2; }, exec);
        TickBudget.enterManagedBlock();
        try {
            if (!LoadPacer.pollOne(exec) || ran.get() != 2) {
                throw new AssertionError("Expected LoadPacer to accept and drain work after resetSession(), ran=" + ran.get());
            }
        } finally {
            TickBudget.exitManagedBlock();
            LoadPacer.resetForTest();
        }
    }

    private static void testDirectChunkEncoderScalableLuxWhitelist() {
        if (!com.chunking.engine.io.DirectChunkEncoder.isKnownCompatibleField("scalablelux$blocklight")
                || !com.chunking.engine.io.DirectChunkEncoder.isKnownCompatibleField("scalablelux$skylight")
                || !com.chunking.engine.io.DirectChunkEncoder.isKnownCompatibleField("scalablelux$actuallyCorrect")) {
            throw new AssertionError("Expected ScalableLux SerializableChunkData fields to be whitelisted");
        }
        if (com.chunking.engine.io.DirectChunkEncoder.isKnownCompatibleField("otherMod$customField")) {
            throw new AssertionError("Expected unknown field to be rejected by DirectChunkEncoder");
        }
        if (com.chunking.engine.io.DirectChunkEncoder.isForeignSerializerMixin(
                "ca.spottedleaf.starlight.mixin.common.world.SerializableChunkDataMixin")) {
            throw new AssertionError("Expected ScalableLux SerializableChunkDataMixin to be whitelisted");
        }
        if (!com.chunking.engine.io.DirectChunkEncoder.isForeignSerializerMixin(
                "com.example.OtherSerializerMixin")) {
            throw new AssertionError("Expected unknown serializer mixin to be rejected");
        }
        if (com.chunking.engine.io.DirectChunkEncoder.isForeignMixinMethodName("mixinextras$bridge$store$64")) {
            throw new AssertionError("Expected MixinExtras synthetic bridge method to be ignored");
        }
        if (!com.chunking.engine.io.DirectChunkEncoder.isForeignMixinMethodName("handler$zzz000$foreignWrite")) {
            throw new AssertionError("Expected unannotated foreign mixin handler method to be rejected");
        }
    }
}
