package com.chunking.engine.scheduler.mixin;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.chunk.net.LocalChunkTransfer;
import com.chunking.engine.scheduler.FrameGuard;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import com.chunking.engine.scheduler.TickBudget;
import com.chunking.engine.scheduler.LookAhead;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.List;

// token-bucket chunk sender tuned to server MSPT
@Mixin(PlayerChunkSender.class)
public abstract class PlayerChunkSenderMixin {
    private static final float MAX_HEALTHY_CHUNKS_PER_TICK = TickBudget.LIVE_REMOTE_BATCH_CAP;
    private static final float MAX_LOCAL_CHUNKS_PER_TICK = TickBudget.LIVE_LOCAL_BATCH_CAP;
    private static final int MAX_HEALTHY_UNACK_BATCHES = 8;
    private static final int MAX_LOCAL_UNACK_BATCHES = 64;

    @Shadow
    @Final
    private LongSet pendingChunks;

    @Shadow
    @Final
    private boolean memoryConnection;

    @Shadow
    private float desiredChunksPerTick;

    @Shadow
    private float batchQuota;

    @Shadow
    private int unacknowledgedBatches;

    @Shadow
    private int maxUnacknowledgedBatches;

    @Unique
    private boolean chunking$hasPrevPos;

    @Unique
    private double chunking$prevX;

    @Unique
    private double chunking$prevZ;

    @Unique
    private double chunking$vx;

    @Unique
    private double chunking$vz;

    @Unique
    private double chunking$lookX;

    @Unique
    private double chunking$lookZ;

    @Unique
    private long chunking$lastSendNs;

    @Unique
    private long[] chunking$heapPacked;

    @Unique
    private int[] chunking$heapScore;

    @Unique
    private LevelChunk[] chunking$heapChunks;

    @Unique
    private int chunking$lastVelocityTick;

    @Unique
    private Object chunking$lastLevel;

    @Unique
    private double[] chunking$headingParams;

    @Unique
    private long chunking$lastEmptySendNs;

    @Unique
    private int chunking$lastEmptyPendingSize;

    @WrapOperation(
            method = "sendNextChunks",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/network/PlayerChunkSender;sendChunk(Lnet/minecraft/server/network/ServerGamePacketListenerImpl;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/LevelChunk;)V"
            )
    )
    private void chunking$markLocalChunkSend(
            ServerGamePacketListenerImpl listener,
            ServerLevel level,
            LevelChunk chunk,
            Operation<Void> original
    ) {
        if (this.memoryConnection && ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            LocalChunkTransfer.setBuildingLocal(true);
            try {
                original.call(listener, level, chunk);
            } finally {
                LocalChunkTransfer.setBuildingLocal(false);
            }
        } else {
            original.call(listener, level, chunk);
        }
    }

    @Inject(method = "sendNextChunks", at = @At("HEAD"))
    private void chunking$uncapAndTrackPlayerVelocity(ServerPlayer player, CallbackInfo ci) {
        double px = player.getX();
        double pz = player.getZ();
        Vec3 vel = player.getDeltaMovement();
        Vec3 look = player.getLookAngle();
        int playerTick = player.tickCount;
        Object curLevel = player.level();
        if (!this.chunking$hasPrevPos || curLevel != this.chunking$lastLevel) {
            this.chunking$vx = vel.x;
            this.chunking$vz = vel.z;
            this.chunking$hasPrevPos = true;
            this.chunking$lastVelocityTick = playerTick;
            this.chunking$lastLevel = curLevel;
            this.chunking$prevX = px;
            this.chunking$prevZ = pz;
        } else if (playerTick != this.chunking$lastVelocityTick) {
            double dt = Math.max(1.0D, (double) (playerTick - this.chunking$lastVelocityTick));
            this.chunking$lastVelocityTick = playerTick;
            double dx = (px - this.chunking$prevX) / dt;
            double dz = (pz - this.chunking$prevZ) / dt;
            if (dx * dx + dz * dz <= 25_600.0D) {
                this.chunking$vx = dx * 0.65D + this.chunking$vx * 0.35D;
                this.chunking$vz = dz * 0.65D + this.chunking$vz * 0.35D;
            } else {
                this.chunking$vx = vel.x;
                this.chunking$vz = vel.z;
            }
            if (vel.x * vel.x + vel.z * vel.z > this.chunking$vx * this.chunking$vx + this.chunking$vz * this.chunking$vz) {
                this.chunking$vx = vel.x;
                this.chunking$vz = vel.z;
            }
            this.chunking$prevX = px;
            this.chunking$prevZ = pz;
        }
        double lookLenSq = look.x * look.x + look.z * look.z;
        if (lookLenSq > 1e-10D) {
            double invLook = 1.0D / Math.sqrt(lookLenSq);
            this.chunking$lookX = look.x * invLook;
            this.chunking$lookZ = look.z * invLook;
        } else {
            this.chunking$lookX = 0.0D;
            this.chunking$lookZ = 1.0D;
        }

        if (!ModConfig.VELOCITY_CONE_SCHEDULER || this.pendingChunks.isEmpty()) {
            return;
        }
        FrameGuard gov = FrameGuard.get();
        boolean clientActive = gov.isClientJoiningOrActive();
        double lastTickMs = TickBudget.lastRecordedTickMs();
        if (clientActive && this.memoryConnection && ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            gov.recordClientWorldSections(player.level().getSectionsCount());
            double speedSq = this.chunking$vx * this.chunking$vx + this.chunking$vz * this.chunking$vz;
            float maxRate = chunking$clientMaxRate(gov, lastTickMs, speedSq);
            int sendPct = ModConfig.CHUNK_SEND_SPEED;
            if (sendPct != 100) {
                maxRate = Math.clamp(maxRate * (sendPct / 100.0F), 1.0F, MAX_LOCAL_CHUNKS_PER_TICK);
            }
            float minRate = Math.min(maxRate, speedSq >= 16.0D ? 4.0F : (speedSq >= 0.64D ? 2.0F : 1.0F));
            long now = System.nanoTime();
            long prev = this.chunking$lastSendNs;
            int nextMaxUnack = chunking$clientMaxUnack(gov, lastTickMs, speedSq);
            if (this.unacknowledgedBatches < this.maxUnacknowledgedBatches) {
                this.chunking$lastSendNs = now;
            }
            double elapsedTicks = prev == 0L
                    ? 1.0D
                    : Math.max(0.10D, Math.min(1.0D, (now - prev) / 50_000_000.0D));
            float scaledRate = (float) Math.max(minRate, Math.min(maxRate, Math.ceil(maxRate * elapsedTicks)));
            this.desiredChunksPerTick = Math.clamp(scaledRate, minRate, maxRate);
            this.batchQuota = Math.min(this.batchQuota, maxRate);
            this.maxUnacknowledgedBatches = nextMaxUnack;
            return;
        }
        float cap = this.memoryConnection ? MAX_LOCAL_CHUNKS_PER_TICK : MAX_HEALTHY_CHUNKS_PER_TICK;
        float adaptiveRate = Math.min(cap, chunking$computeAdaptiveChunksPerTick(player, this.memoryConnection));
        boolean severeTick = gov.level() == FrameGuard.Level.SEVERE || lastTickMs > 35.0D;
        boolean mildTick = !severeTick
                && (gov.isServerTickPressured() || gov.level() == FrameGuard.Level.MILD || lastTickMs > 25.0D);

        if (this.memoryConnection && !clientActive && !severeTick && !mildTick
                && (player.level().getServer() == null || player.level().getServer().isDedicatedServer())) {
            adaptiveRate = Math.max(24.0F, adaptiveRate);
            this.unacknowledgedBatches = 0;
        }
        long now = System.nanoTime();
        long prev = this.chunking$lastSendNs;
        this.chunking$lastSendNs = now;
        double elapsedTicks = prev == 0L
                ? 1.0D
                : Math.max(clientActive ? 0.10D : 0.22D, Math.min(1.0D, (now - prev) / 50_000_000.0D));
        float minFloor = clientActive ? 1.0F : (severeTick ? 1.0F : (mildTick ? 2.0F : 6.0F));
        float scaledQuota = Math.max(minFloor, Math.min(cap, (float) Math.ceil(adaptiveRate * elapsedTicks)));

        if (clientActive) {
            gov.recordClientWorldSections(player.level().getSectionsCount());
            // server MSPT only, client paces on render
            if (lastTickMs > 35.0D) {
                scaledQuota = Math.min(scaledQuota, 6.0F);
                adaptiveRate = Math.min(adaptiveRate, 12.0F);
            } else if (gov.isInitialWorldLoadWindow()) {
                scaledQuota = Math.min(scaledQuota, 12.0F);
                adaptiveRate = Math.min(adaptiveRate, 18.0F);
            } else if (gov.isServerTickPressured() || lastTickMs > 28.0D) {
                scaledQuota = Math.min(scaledQuota, 16.0F);
                adaptiveRate = Math.min(adaptiveRate, 24.0F);
            } else if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
                boolean movingFast = (this.chunking$vx * this.chunking$vx + this.chunking$vz * this.chunking$vz) >= 0.64D;
                float smoothQuota = this.pendingChunks.size() >= 16
                        ? (movingFast ? 12.0F : (lastTickMs <= 20.0D ? 10.0F : 6.0F))
                        : (movingFast ? 8.0F : 4.0F);
                scaledQuota = Math.min(Math.max(scaledQuota, smoothQuota), MAX_LOCAL_CHUNKS_PER_TICK);
                adaptiveRate = Math.max(adaptiveRate, movingFast ? 24.0F : 16.0F);
            } else {
                scaledQuota = Math.max(scaledQuota, 28.0F);
                scaledQuota = Math.min(scaledQuota, MAX_LOCAL_CHUNKS_PER_TICK);
                adaptiveRate = Math.max(adaptiveRate, 32.0F);
            }
        } else if (severeTick) {
            scaledQuota = Math.min(scaledQuota, 3.0F);
            adaptiveRate = Math.min(adaptiveRate, 6.0F);
        } else if (mildTick) {
            scaledQuota = Math.min(scaledQuota, 8.0F);
            adaptiveRate = Math.min(adaptiveRate, 16.0F);
        }

        int sendPct = ModConfig.CHUNK_SEND_SPEED;
        if (sendPct != 100) {
            float mul = sendPct / 100.0F;
            scaledQuota = Math.clamp(scaledQuota * mul, 1.0F, cap);
            adaptiveRate = Math.clamp(adaptiveRate * mul, 1.0F, cap);
        }

        this.desiredChunksPerTick = scaledQuota;
        this.batchQuota = 0.0F;
        if (clientActive && this.memoryConnection) {
            this.maxUnacknowledgedBatches = (lastTickMs > 35.0D) ? 2 : 10;
        } else if (severeTick) {
            this.maxUnacknowledgedBatches = 2;
        } else if (mildTick) {
            this.maxUnacknowledgedBatches = 4;
        } else {
            this.maxUnacknowledgedBatches = this.memoryConnection ? MAX_LOCAL_UNACK_BATCHES : MAX_HEALTHY_UNACK_BATCHES;
        }
    }

    @Unique
    private static float chunking$clientMaxRate(FrameGuard gov, double tickMs, double speedSq) {
        boolean movingFast = speedSq >= 0.64D;
        boolean veryFast = speedSq >= 2.25D;
        boolean ultraFast = speedSq >= 16.0D;
        boolean igpu = gov.isIntegratedGpu();
        float rate;
        if (gov.isColdStartShieldWindow()) {
            rate = igpu ? 3.5F : 6.0F;
        } else if (gov.isInitialWorldLoadWindow()) {
            rate = igpu ? (movingFast ? 4.0F : 2.5F) : (movingFast ? 7.0F : 5.0F);
        } else if (gov.level() == FrameGuard.Level.SEVERE || tickMs > 40.0D) {
            rate = ultraFast ? 18.0F : (movingFast ? 10.0F : 6.0F);
        } else if (gov.level() == FrameGuard.Level.MILD || gov.isServerTickPressured() || tickMs > 28.0D) {
            rate = ultraFast ? 30.0F : (veryFast ? 18.0F : (movingFast ? 11.5F : 8.0F));
        } else {
            float calmRate = igpu
                    ? (ultraFast ? 14.0F : (veryFast ? 10.0F : (movingFast ? 7.0F : 4.5F)))
                    : (ultraFast ? 40.0F : (veryFast ? 24.0F : (movingFast ? 15.0F : 7.0F)));
            float busyRate = igpu
                    ? (ultraFast ? 9.0F : (veryFast ? 6.5F : (movingFast ? 4.5F : 2.5F)))
                    : (ultraFast ? 28.0F : (veryFast ? 16.0F : (movingFast ? 10.0F : 3.5F)));
            float t = Math.max(0.0F, Math.min(1.0F, (gov.clientRenderLoad() - 0.25F) / 0.60F));
            rate = calmRate + t * (busyRate - calmRate);
            rate = gov.isClientRenderPipelineBusy() ? Math.min(rate, busyRate) : rate;
        }
        // apply backpressure last so tiers can't override
        if (gov.isHeapHeadroomSevere()) {
            rate = Math.min(rate, 2.0F);
        } else if (gov.isHeapHeadroomPressured()) {
            rate = Math.min(rate, 5.0F);
        }
        int pktQ = gov.clientPacketQueueSize();
        int lightQ = gov.clientLightQueueSize();
        if (pktQ >= 160 || lightQ >= 1024) {
            float floor = ultraFast ? 4.0F : 2.0F;
            rate = Math.min(rate, Math.max(floor, rate * 0.50F));
        } else if (pktQ >= 80 || lightQ >= 512) {
            float qPressure = Math.max((pktQ - 80) / 80.0F, (lightQ - 512) / 512.0F);
            float qFactor = Math.max(0.50F, 1.0F - 0.50F * Math.min(1.0F, qPressure));
            rate = Math.max(ultraFast ? 4.0F : 2.0F, rate * qFactor);
        }
        return rate;
    }

    @Unique
    private static int chunking$clientMaxUnack(FrameGuard gov, double tickMs, double speedSq) {
        boolean ultraFast = speedSq >= 16.0D;
        if (gov.clientPacketQueueSize() >= 128 || gov.clientLightQueueSize() >= 768) {
            return ultraFast ? 2 : 1;
        }
        if (gov.isIntegratedGpu()) {
            return 2;
        }
        if (gov.isColdStartShieldWindow()) {
            return 2;
        }
        if (gov.isInitialWorldLoadWindow()) {
            return 3;
        }
        if (gov.level() != FrameGuard.Level.CALM || gov.isServerTickPressured() || tickMs > 28.0D) {
            return ultraFast ? 3 : 2;
        }
        return ultraFast ? 6 : (speedSq >= 2.25D ? 3 : 2);
    }

    @Unique
    private static float chunking$computeAdaptiveChunksPerTick(ServerPlayer player, boolean localMemory) {
        if (player == null || player.level() == null) {
            return 32.0F;
        }
        var server = player.level().getServer();
        if (server == null) {
            return 32.0F;
        }
        double effectiveMs = TickBudget.measureEffectiveTickMs(server);
        return TickBudget.computeChunkSendRate(localMemory, effectiveMs);
    }

    @Inject(method = "onChunkBatchReceivedByClient", at = @At("TAIL"))
    private void chunking$preventBatchAckThrottling(float desiredChunksPerTick, CallbackInfo ci) {
        if (!ModConfig.VELOCITY_CONE_SCHEDULER || this.pendingChunks.isEmpty()) {
            return;
        }
        FrameGuard gov = FrameGuard.get();
        if (gov.isClientJoiningOrActive() && this.memoryConnection) {
            double tickMs = TickBudget.lastRecordedTickMs();
            double speedSq = this.chunking$vx * this.chunking$vx + this.chunking$vz * this.chunking$vz;
            boolean movingFast = speedSq >= 0.64D;
            if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
                float mult = speedSq >= 16.0D ? 3.0F : (speedSq >= 2.25D ? 2.5F : (speedSq >= 0.64D ? 2.0F : 1.4F));
                float maxRate = chunking$clientMaxRate(gov, tickMs, speedSq);
                float minRate = Math.min(maxRate, speedSq >= 16.0D ? 4.0F : (speedSq >= 0.64D ? 2.0F : 1.0F));
                this.desiredChunksPerTick = Math.clamp(desiredChunksPerTick * mult, minRate, maxRate);
                this.maxUnacknowledgedBatches = chunking$clientMaxUnack(gov, tickMs, speedSq);
                return;
            }
            boolean calmFast = movingFast
                    && !gov.isInitialWorldLoadWindow()
                    && !gov.isServerTickPressured()
                    && tickMs <= 28.0D;
            float floor = calmFast ? 24.0F : 16.0F;
            if (this.desiredChunksPerTick < floor) {
                this.desiredChunksPerTick = floor;
            } else if (this.desiredChunksPerTick > MAX_LOCAL_CHUNKS_PER_TICK) {
                this.desiredChunksPerTick = MAX_LOCAL_CHUNKS_PER_TICK;
            }
            this.maxUnacknowledgedBatches = tickMs > 35.0D ? 2 : (calmFast ? 10 : 6);
            return;
        }
        double lastTickMs = TickBudget.lastRecordedTickMs();
        boolean severeTick = gov.level() == FrameGuard.Level.SEVERE || lastTickMs > 35.0D;
        boolean mildTick = !severeTick
                && (gov.isServerTickPressured() || gov.level() == FrameGuard.Level.MILD || lastTickMs > 25.0D);

        float cap = this.memoryConnection ? MAX_LOCAL_CHUNKS_PER_TICK : MAX_HEALTHY_CHUNKS_PER_TICK;
        float floorRate;
        if (severeTick) {
            cap = Math.min(cap, 6.0F);
            floorRate = 3.0F;
        } else if (mildTick) {
            cap = Math.min(cap, 16.0F);
            floorRate = 8.0F;
        } else {
            floorRate = this.memoryConnection ? 24.0F : 16.0F;
        }
        if (this.desiredChunksPerTick < floorRate) {
            this.desiredChunksPerTick = floorRate;
        } else if (this.desiredChunksPerTick > cap) {
            this.desiredChunksPerTick = cap;
        }
        if (this.memoryConnection && !ModConfig.isClientEnvironment() && !severeTick && !mildTick) {
            this.unacknowledgedBatches = 0;
        }
        if (severeTick) {
            this.maxUnacknowledgedBatches = 2;
        } else if (mildTick) {
            this.maxUnacknowledgedBatches = 4;
        } else {
            this.maxUnacknowledgedBatches = this.memoryConnection ? MAX_LOCAL_UNACK_BATCHES : MAX_HEALTHY_UNACK_BATCHES;
        }
    }

    @Unique
    private static void chunking$siftDownMax(int[] scores, long[] packed, LevelChunk[] chunks, int size, int idx) {
        int s = scores[idx];
        long p = packed[idx];
        LevelChunk c = chunks[idx];
        int half = size >>> 1;
        while (idx < half) {
            int child = (idx << 1) + 1;
            int cScore = scores[child];
            int right = child + 1;
            if (right < size && scores[right] > cScore) {
                child = right;
                cScore = scores[right];
            }
            if (s >= cScore) {
                break;
            }
            scores[idx] = cScore;
            packed[idx] = packed[child];
            chunks[idx] = chunks[child];
            idx = child;
        }
        scores[idx] = s;
        packed[idx] = p;
        chunks[idx] = c;
    }

    @Inject(method = "collectChunksToSend", at = @At("HEAD"), cancellable = true)
    private void chunking$collectVelocitySortedChunks(
            ChunkMap chunkMap,
            ChunkPos playerPos,
            CallbackInfoReturnable<List<LevelChunk>> cir
    ) {
        if (!ModConfig.VELOCITY_CONE_SCHEDULER || this.pendingChunks.isEmpty()) {
            return;
        }

        int limit = Mth.floor(this.batchQuota);
        int pendingCount = this.pendingChunks.size();
        int takeLimit = Math.min(limit, pendingCount);
        if (takeLimit <= 0) {
            cir.setReturnValue(List.of());
            return;
        }

        int cap = takeLimit;
        if (this.chunking$heapPacked == null || this.chunking$heapPacked.length < cap) {
            int curLen = this.chunking$heapPacked == null ? 128 : this.chunking$heapPacked.length;
            int newCap = Math.max(cap, curLen << 1);
            this.chunking$heapPacked = new long[newCap];
            this.chunking$heapScore = new int[newCap];
            this.chunking$heapChunks = new LevelChunk[newCap];
        }
        long[] hPacked = this.chunking$heapPacked;
        int[] hScore = this.chunking$heapScore;
        LevelChunk[] hChunks = this.chunking$heapChunks;

        int pcx = playerPos.x();
        int pcz = playerPos.z();
        double vx = this.chunking$vx;
        double vz = this.chunking$vz;
        double lx = this.chunking$lookX;
        double lz = this.chunking$lookZ;

        double[] headingParams = this.chunking$headingParams;
        if (headingParams == null) {
            headingParams = new double[3];
            this.chunking$headingParams = headingParams;
        }
        LookAhead.computeHeadingParams(vx, vz, lx, lz, headingParams);
        double hx = headingParams[0];
        double hz = headingParams[1];
        double bias = headingParams[2];

        if (this.chunking$lastEmptySendNs != 0L
                && this.pendingChunks.size() == this.chunking$lastEmptyPendingSize
                && (System.nanoTime() - this.chunking$lastEmptySendNs) < 8_000_000L) {
            cir.setReturnValue(List.of());
            return;
        }
        LongIterator it = this.pendingChunks.iterator();
        int filled = 0;
        while (it.hasNext()) {
            long packed = it.nextLong();
            int cx = ChunkPos.getX(packed);
            int cz = ChunkPos.getZ(packed);
            int score = LookAhead.computeSendSortScoreWithHeading(pcx, pcz, hx, hz, bias, cx, cz);
            if (filled == cap && score >= hScore[0]) {
                continue;
            }
            LevelChunk chunk = chunkMap.getChunkToSend(packed);
            if (chunk == null) {
                continue;
            }
            if (filled < cap) {
                hPacked[filled] = packed;
                hScore[filled] = score;
                hChunks[filled] = chunk;
                filled++;
                if (filled == cap) {
                    for (int i = (filled >>> 1) - 1; i >= 0; i--) {
                        chunking$siftDownMax(hScore, hPacked, hChunks, filled, i);
                    }
                }
            } else {
                hScore[0] = score;
                hPacked[0] = packed;
                hChunks[0] = chunk;
                chunking$siftDownMax(hScore, hPacked, hChunks, filled, 0);
            }
        }

        if (filled == 0) {
            this.chunking$lastEmptySendNs = System.nanoTime();
            this.chunking$lastEmptyPendingSize = this.pendingChunks.size();
            cir.setReturnValue(List.of());
            return;
        }
        this.chunking$lastEmptySendNs = 0L;
        if (filled < cap) {
            for (int i = (filled >>> 1) - 1; i >= 0; i--) {
                chunking$siftDownMax(hScore, hPacked, hChunks, filled, i);
            }
        }
        for (int end = filled - 1; end > 0; end--) {
            int maxS = hScore[0];
            long maxP = hPacked[0];
            LevelChunk maxC = hChunks[0];
            hScore[0] = hScore[end];
            hPacked[0] = hPacked[end];
            hChunks[0] = hChunks[end];
            hScore[end] = maxS;
            hPacked[end] = maxP;
            hChunks[end] = maxC;
            chunking$siftDownMax(hScore, hPacked, hChunks, end, 0);
        }

        List<LevelChunk> ready = new ArrayList<>(filled);
        for (int i = 0; i < filled; i++) {
            LevelChunk chunk = hChunks[i];
            hChunks[i] = null;
            if (chunk != null) {
                ready.add(chunk);
                this.pendingChunks.remove(hPacked[i]);
            }
        }
        if (!ready.isEmpty()) {
            com.chunking.engine.base.core.LiveStats.get().recordChunksSent(ready.size());
        }
        cir.setReturnValue(ready);
    }
}
