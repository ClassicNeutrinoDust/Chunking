package com.chunking.engine.scheduler.mixin;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.ChunkEngine;
import com.chunking.engine.scheduler.mixin.accessor.ChunkMapAccessor;
import com.chunking.engine.scheduler.FrameGuard;
import com.chunking.engine.scheduler.MoveTracker;
import com.chunking.engine.scheduler.PostLoadGuard;
import com.chunking.engine.scheduler.TaskQueue;
import com.chunking.engine.scheduler.TickBudget;
import com.chunking.engine.lighting.access.ChunkHolderLightAccess;
import com.chunking.engine.scheduler.access.DistanceCoalesceAccess;
import com.chunking.engine.scheduler.access.SyncWaitDepthAccess;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.SectionPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

// batches light updates, caps pollTask, sub-tick sends
@Mixin(value = ServerChunkCache.class, priority = 1100)
public abstract class ServerChunkCacheMixin implements SyncWaitDepthAccess, DistanceCoalesceAccess {
    private static final long HOLDER_MAP_UPDATE_INTERVAL_NS = 50_000_000L;
    private static final long BG_DISTANCE_UPDATE_INTERVAL_NS = 12_000_000L;
    private static final long SUB_TICK_STREAM_INTERVAL_NS = 12_500_000L;
    private static final long SUB_TICK_STREAM_BUDGET_NS = 3_000_000L;
    private static final long CLIENT_SUB_TICK_STREAM_INTERVAL_NS = 16_000_000L;
    private static final long CLIENT_SUB_TICK_STREAM_BUDGET_NS = 1_500_000L;
    private static final long TICK_WALL_YIELD_NS = 35_000_000L;

    @Shadow
    @Final
    private ServerLevel level;

    @Shadow
    @Final
    private Thread mainThread;

    @Shadow
    @Final
    public ChunkMap chunkMap;

    @Shadow
    @Final
    private Set<ChunkHolder> chunkHoldersToBroadcast;

    @Shadow
    @Nullable
    protected abstract ChunkHolder getVisibleChunkIfPresent(long chunkPos);

    @Shadow
    protected abstract boolean runDistanceManagerUpdates();

    @Unique
    private long chunking$lastHolderUpdateNs;

    @Unique
    private long chunking$lastDistanceUpdateNs;

    @Unique
    private long chunking$lastSubTickStreamNs;

    @Unique
    private boolean chunking$inServerTick;

    @Unique
    private boolean chunking$boostedThreadPriority;

    @Unique
    private int chunking$inPollTaskDepth;

    @Unique
    private int chunking$syncChunkWaitDepth;

    @Unique
    private long chunking$tickStartNs;

    @Unique
    private long chunking$pollDrainNsThisTick;

    @Unique
    private int chunking$pollTasksThisTick;

    @Unique
    private int chunking$subTickPlayerCursor;

    @ModifyArg(
            method = "<init>",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap;<init>(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;Lcom/mojang/datafixers/DataFixer;Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplateManager;Ljava/util/concurrent/Executor;Lnet/minecraft/util/thread/BlockableEventLoop;Lnet/minecraft/world/level/chunk/LightChunkGetter;Lnet/minecraft/world/level/chunk/ChunkGenerator;Lnet/minecraft/world/level/entity/ChunkStatusUpdateListener;Ljava/util/function/Supplier;Lnet/minecraft/world/level/TicketStorage;IZ)V"
            ),
            index = 4
    )
    private Executor chunking$replaceWorldgenExecutor(Executor originalExecutor) {
        return ChunkEngine.get().workerPool().executor();
    }

    @Inject(method = "onLightUpdate", at = @At("HEAD"), cancellable = true)
    private void chunking$coalesceLightUpdate(LightLayer type, SectionPos pos, CallbackInfo ci) {
        ci.cancel();
        ChunkHolder chunkHolder = this.getVisibleChunkIfPresent(pos.chunk().pack());
        if (chunkHolder == null || chunkHolder.getLatestChunk() == null) {
            return;
        }
        ChunkHolderLightAccess access = (ChunkHolderLightAccess) chunkHolder;
        access.chunking$queueLightSectionDirty(type, pos.y());
        if (access.chunking$shouldScheduleUndirty()) {
            ((ChunkMapAccessor) this.chunkMap).chunking$getMainThreadExecutor().execute(() -> {
                if (access.chunking$undirtyLight()) {
                    this.chunkHoldersToBroadcast.add(chunkHolder);
                }
            });
        }
    }

    @Override
    public void chunking$enterSyncWait() {
        this.chunking$syncChunkWaitDepth++;
    }

    @Override
    public void chunking$exitSyncWait() {
        if (this.chunking$syncChunkWaitDepth > 0) {
            this.chunking$syncChunkWaitDepth--;
        }
    }

    @Override
    public void chunking$resetDistanceCoalesce() {
        this.chunking$lastDistanceUpdateNs = 0L;
    }

    @Unique
    private int chunking$inSyncGetChunkDepth;

    @WrapMethod(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;")
    private ChunkAccess chunking$wrapGetChunkUrgent(
            int chunkX,
            int chunkZ,
            ChunkStatus leastStatus,
            boolean create,
            Operation<ChunkAccess> original
    ) {
        if (PostLoadGuard.isAnyActive()) {
            LevelChunk active = PostLoadGuard.getActive(this.level, chunkX, chunkZ);
            if (active != null) {
                return active;
            }
        }
        if (!create || Thread.currentThread() != this.mainThread) {
            return original.call(chunkX, chunkZ, leastStatus, create);
        }
        ChunkHolder h = this.getVisibleChunkIfPresent(ChunkPos.pack(chunkX, chunkZ));
        boolean mightBlock = (h == null || h.getChunkIfPresentUnchecked(leastStatus) == null);
        if (!mightBlock) {
            return original.call(chunkX, chunkZ, leastStatus, create);
        }
        this.chunking$inSyncGetChunkDepth++;
        TaskQueue.recordSyncChunkCandidate(chunkX, chunkZ);
        try {
            return original.call(chunkX, chunkZ, leastStatus, create);
        } finally {
            if (this.chunking$inSyncGetChunkDepth > 0) {
                this.chunking$inSyncGetChunkDepth--;
            }
            TaskQueue.clearPendingSyncChunkCandidate();
        }
    }

    @Redirect(
            method = "getChunkFutureMainThread",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerChunkCache;runDistanceManagerUpdates()Z"
            )
    )
    private boolean chunking$neverThrottleGetChunkFutureUpdates(ServerChunkCache instance) {
        this.chunking$syncChunkWaitDepth++;
        try {
            return ((ServerChunkCacheMixin) (Object) instance).runDistanceManagerUpdates();
        } finally {
            if (this.chunking$syncChunkWaitDepth > 0) {
                this.chunking$syncChunkWaitDepth--;
            }
        }
    }

    @Inject(method = "getChunkFutureMainThread", at = @At("RETURN"))
    private void chunking$registerUrgentBlockedChunk(
            int chunkX,
            int chunkZ,
            net.minecraft.world.level.chunk.status.ChunkStatus targetStatus,
            boolean create,
            CallbackInfoReturnable<java.util.concurrent.CompletableFuture<net.minecraft.server.level.ChunkResult<ChunkAccess>>> cir
    ) {
        if (Thread.currentThread() != this.mainThread || this.chunking$inSyncGetChunkDepth <= 0) {
            return;
        }
        java.util.concurrent.CompletableFuture<?> future = cir.getReturnValue();
        if (future != null && !future.isDone()) {
            com.chunking.engine.scheduler.TaskQueue.updateTopSyncChunkCandidate(chunkX, chunkZ);
        }
    }

    @Inject(method = "addTicket", at = @At("HEAD"), require = 0)
    private void chunking$resetCoalesceOnDirectAddTicket(Ticket ticket, ChunkPos pos, CallbackInfo ci) {
        this.chunking$lastDistanceUpdateNs = 0L;
        this.chunking$lastHolderUpdateNs = 0L;
        if (ticket != null && ticket.getType() == TicketType.UNKNOWN
                && Thread.currentThread() == this.mainThread && this.chunking$inSyncGetChunkDepth > 0) {
            TaskQueue.updateTopSyncChunkCandidate(pos.x(), pos.z());
        }
    }

    @Inject(method = "addTicketWithRadius", at = @At("HEAD"), require = 0)
    private void chunking$resetCoalesceOnAddTicket(TicketType ticketType, ChunkPos pos, int radius, CallbackInfo ci) {
        this.chunking$lastDistanceUpdateNs = 0L;
        this.chunking$lastHolderUpdateNs = 0L;
    }

    @Inject(method = "removeTicketWithRadius", at = @At("HEAD"), require = 0)
    private void chunking$resetCoalesceOnRemoveTicket(TicketType ticketType, ChunkPos pos, int radius, CallbackInfo ci) {
        this.chunking$lastDistanceUpdateNs = 0L;
        this.chunking$lastHolderUpdateNs = 0L;
    }

    @WrapMethod(method = "pollTask")
    private boolean chunking$wrapPollTask(Operation<Boolean> original) {
        boolean topLevelBetweenTicks = this.chunking$inPollTaskDepth == 0
                && !this.chunking$inServerTick
                && this.chunking$syncChunkWaitDepth <= 0
                && !TickBudget.isInManagedBlock();
        FrameGuard gov = FrameGuard.get();
        boolean clientActive = gov.hasActiveClientFrames();
        List<ServerPlayer> players = this.level.players();
        boolean playersOrClient = clientActive || !players.isEmpty();

        if (topLevelBetweenTicks && playersOrClient) {
            double effectiveMs = TickBudget.lastRecordedTickMs();
            long drainBudgetNs = TickBudget.computePollDrainBudgetNs(
                    true, effectiveMs, gov.isServerTickPressured(), gov.level());
            long tickStart = this.chunking$tickStartNs;
            long tickElapsedNs = tickStart != 0L ? (System.nanoTime() - tickStart) : 0L;
            int minTasks = (effectiveMs >= 42.0D || gov.level() == FrameGuard.Level.SEVERE)
                    ? 1
                    : (effectiveMs >= 30.0D || gov.isServerTickPressured() ? 2 : 6);
            boolean overWall = tickElapsedNs >= TICK_WALL_YIELD_NS
                    && (tickElapsedNs >= 46_000_000L || this.chunking$pollDrainNsThisTick >= 2_500_000L);
            if (overWall) {
                minTasks = 1;
            }
            if (tickStart != 0L
                    && this.chunking$pollTasksThisTick >= minTasks
                    && (this.chunking$pollDrainNsThisTick >= drainBudgetNs || overWall)) {
                return false;
            }
        }

        long callStartNs = (topLevelBetweenTicks && playersOrClient) ? System.nanoTime() : 0L;
        this.chunking$inPollTaskDepth++;
        boolean ran = false;
        try {
            ran = original.call();
            return ran;
        } finally {
            if (this.chunking$inPollTaskDepth > 0) {
                this.chunking$inPollTaskDepth--;
            }
            if (topLevelBetweenTicks) {
                long now = System.nanoTime();
                if (ran && playersOrClient) {
                    this.chunking$pollDrainNsThisTick += Math.max(0L, now - callStartNs);
                    this.chunking$pollTasksThisTick++;
                }
                if (!players.isEmpty()) {
                    long tickStart = this.chunking$tickStartNs;
                    long tickElapsedNs = tickStart != 0L ? (now - tickStart) : 0L;
                    boolean tickHealthy = !gov.isServerTickPressured()
                            && TickBudget.lastRecordedTickMs() <= 28.0D
                            && (tickStart == 0L || tickElapsedNs < 32_000_000L || tickElapsedNs >= 250_000_000L);
                    boolean shouldStream = false;
                    long streamBudgetNs = SUB_TICK_STREAM_BUDGET_NS;
                    if (tickHealthy && !clientActive && now - this.chunking$lastSubTickStreamNs >= SUB_TICK_STREAM_INTERVAL_NS) {
                        this.chunking$lastSubTickStreamNs = now;
                        shouldStream = true;
                    } else if (clientActive
                            && gov.level() != FrameGuard.Level.SEVERE
                            && !gov.isInFrameHitch()
                            && !gov.isInitialWorldLoadWindow()
                            && TickBudget.lastRecordedTickMs() <= 26.0D
                            && now - this.chunking$lastSubTickStreamNs >= CLIENT_SUB_TICK_STREAM_INTERVAL_NS
                            && chunking$hasFastMovingPlayer()) {
                        this.chunking$lastSubTickStreamNs = now;
                        shouldStream = true;
                        streamBudgetNs = CLIENT_SUB_TICK_STREAM_BUDGET_NS;
                    }
                    if (shouldStream) {
                        int n = players.size();
                        int startIdx = n > 1 ? (this.chunking$subTickPlayerCursor++ % n) : 0;
                        if (startIdx < 0) {
                            startIdx = 0;
                            this.chunking$subTickPlayerCursor = 1;
                        }
                        long streamDeadlineNs = now + streamBudgetNs;
                        for (int i = 0; i < n; i++) {
                            if (i > 0 && System.nanoTime() >= streamDeadlineNs) {
                                break;
                            }
                            if (i >= players.size()) {
                                break;
                            }
                            ServerPlayer player = players.get((startIdx + i) % players.size());
                            if (player == null || player.connection == null
                                    || player.connection.chunkSender == null
                                    || player.hasDisconnected() || player.isRemoved()) {
                                continue;
                            }
                            player.connection.suspendFlushing();
                            try {
                                player.connection.chunkSender.sendNextChunks(player);
                            } finally {
                                player.connection.resumeFlushing();
                            }
                        }
                    }
                }
            }
        }
    }

    // batch distance updates in pollTask
    @WrapMethod(method = "runDistanceManagerUpdates")
    private boolean chunking$coalesceBackgroundDistanceUpdates(Operation<Boolean> original) {
        if (this.chunking$inPollTaskDepth > 0
                && !this.chunking$inServerTick
                && this.chunking$syncChunkWaitDepth <= 0
                && !TickBudget.isInManagedBlock()) {
            long now = System.nanoTime();
            if (now - this.chunking$lastDistanceUpdateNs < BG_DISTANCE_UPDATE_INTERVAL_NS) {
                return false;
            }
            this.chunking$lastDistanceUpdateNs = now;
        }
        return original.call();
    }

    @Redirect(
            method = "runDistanceManagerUpdates",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap;promoteChunkMap()Z"
            )
    )
    private boolean chunking$throttlePromoteChunkMapOnTask(ChunkMap instance) {
        long now = System.nanoTime();
        if (this.chunking$inPollTaskDepth <= 0
                || this.chunking$inServerTick
                || this.chunking$syncChunkWaitDepth > 0
                || TickBudget.isInManagedBlock()
                || now - this.chunking$lastHolderUpdateNs >= HOLDER_MAP_UPDATE_INTERVAL_NS) {
            this.chunking$lastHolderUpdateNs = now;
            return ((ChunkMapAccessor) instance).chunking$invokePromoteChunkMap();
        }
        return false;
    }

    @Unique
    private String chunking$dimKey;

    @Unique
    private MoveTracker.PlayerMotion[] chunking$singleMotionScratch;

    @Unique
    private String chunking$getDimKey() {
        String key = this.chunking$dimKey;
        if (key == null) {
            key = this.level.dimension().identifier().toString();
            this.chunking$dimKey = key;
        }
        return key;
    }

    @Unique
    private boolean chunking$hasFastMovingPlayer() {
        MoveTracker.PlayerMotion[] motions =
                ChunkEngine.get().velocityTracker().getMotions(chunking$getDimKey());
        if (motions == null) {
            return false;
        }
        for (int i = 0; i < motions.length; i++) {
            MoveTracker.PlayerMotion m = motions[i];
            if (m != null && m.speedXZ >= 0.8D) {
                return true;
            }
        }
        return false;
    }

    @Inject(method = "tick(Ljava/util/function/BooleanSupplier;Z)V", at = @At("HEAD"))
    private void chunking$onBeginServerChunkTick(BooleanSupplier hasTimeLeft, boolean tickChunks, CallbackInfo ci) {
        this.chunking$inServerTick = true;
        this.chunking$tickStartNs = System.nanoTime();
        this.chunking$pollDrainNsThisTick = 0L;
        this.chunking$pollTasksThisTick = 0;
        MinecraftServer server = this.level.getServer();
        if (server != null) {
            TickBudget.recordOnlinePlayers(server.getPlayerList().getPlayerCount());
        }
        if (!this.chunking$boostedThreadPriority) {
            this.chunking$boostedThreadPriority = true;
            try {
                boolean isClient = ModConfig.isClientEnvironment();
                boolean renderBoost = Boolean.parseBoolean(System.getProperty("chunking.client_render_boost", "false"));
                int targetPrio = isClient
                        ? (renderBoost ? Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 1) : Thread.NORM_PRIORITY)
                        : Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 2);
                Thread.currentThread().setPriority(targetPrio);
                com.chunking.engine.base.core.ThreadHints.preferHighPerformanceCurrentThread();
                if (!isClient || renderBoost) {
                    com.chunking.engine.base.core.ThreadHints.preferPCoreCurrentThread();
                }
            } catch (Throwable ignored) {
            }
        }
        MoveTracker tracker = ChunkEngine.get().velocityTracker();
        List<ServerPlayer> players = this.level.players();
        if (players.isEmpty()) {
            if (tracker.getAnyActiveMotions().length != 0) {
                tracker.updateDimension(chunking$getDimKey(), MoveTracker.EMPTY_MOTIONS);
            }
            return;
        }
        int pCount = players.size();
        MoveTracker.PlayerMotion[] motions;
        if (pCount == 1) {
            motions = this.chunking$singleMotionScratch;
            if (motions == null) {
                motions = new MoveTracker.PlayerMotion[1];
                this.chunking$singleMotionScratch = motions;
            }
        } else {
            motions = new MoveTracker.PlayerMotion[pCount];
        }
        long gameTime = this.level.getGameTime();
        int dimHash = System.identityHashCode(this.level);
        for (int i = 0; i < pCount; i++) {
            ServerPlayer p = players.get(i);
            Vec3 pos = p.position();
            Vec3 vel = p.getDeltaMovement();
            Vec3 look = p.getLookAngle();
            motions[i] = tracker.recordPlayerTick(
                    p.getId(), dimHash, pos.x, pos.y, pos.z, vel.x, vel.z, look.x, look.z, gameTime);
        }
        tracker.updateDimension(chunking$getDimKey(), motions);
        if (ModConfig.VELOCITY_CONE_SCHEDULER) {
            TaskQueue.onPlayerMotionsUpdated(motions);
        }
    }

    // promote visibleChunkMap once per tick
    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;Z)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerChunkCache;runDistanceManagerUpdates()Z",
                    shift = At.Shift.AFTER
            )
    )
    private void chunking$promoteHolderMapOncePerTick(BooleanSupplier hasTimeLeft, boolean tickChunks, CallbackInfo ci) {
        long now = System.nanoTime();
        if (now - this.chunking$lastHolderUpdateNs >= 1_000_000L) {
            this.chunking$lastHolderUpdateNs = now;
            ((ChunkMapAccessor) this.chunkMap).chunking$invokePromoteChunkMap();
        }
    }

    @Inject(method = "tick(Ljava/util/function/BooleanSupplier;Z)V", at = @At("TAIL"))
    private void chunking$onEndServerChunkTick(BooleanSupplier hasTimeLeft, boolean tickChunks, CallbackInfo ci) {
        this.chunking$inServerTick = false;
        long now = System.nanoTime();
        this.chunking$lastSubTickStreamNs = now;
        double tickMs = (now - this.chunking$tickStartNs) / 1_000_000.0D;
        MinecraftServer server = this.level.getServer();
        if (server != null) {
            int tickCount = server.getTickCount();
            TickBudget.recordDimensionTickMs(tickCount, tickMs);
            if (tickMs > 25.0D) {
                FrameGuard.get().onServerTickSpikeCheck(tickCount, tickMs);
            }
        } else {
            TickBudget.recordLastTickMs(tickMs);
            if (tickMs > 25.0D) {
                FrameGuard.get().onServerTickSpikeCheck(tickMs);
            }
        }
    }
}
