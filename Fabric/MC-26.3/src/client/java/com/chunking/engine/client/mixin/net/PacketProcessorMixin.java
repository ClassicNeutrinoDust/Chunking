package com.chunking.engine.client.mixin.net;

import com.chunking.engine.client.ClientRuntime;
import com.chunking.engine.client.mixin.accessor.SectionBlocksUpdatePacketAccessor;
import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.scheduler.FrameGuard;
import com.chunking.engine.chunk.access.net.QueuedPacketAccess;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.PacketProcessor;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchStartPacket;
import net.minecraft.network.protocol.game.ClientboundChunksBiomesPacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetChunkCacheCenterPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayDeque;
import java.util.Queue;

// two lanes: chunks pace via deque, rest run right away
@Mixin(PacketProcessor.class)
public abstract class PacketProcessorMixin {
    @Unique
    private static final int AVAILABLE_PROCESSORS = Runtime.getRuntime().availableProcessors();

    @Shadow
    @Final
    private Thread runningThread;

    @Shadow
    @Final
    private Queue<Object> packetsToBeHandled;

    @Shadow
    private boolean closed;

    // no inline init on non-static @Unique (Mixin 0.8.7)
    @Unique
    private ArrayDeque<QueuedPacketAccess> chunking$deferredChunks;

    @Unique
    private Long2IntOpenHashMap chunking$deferredKeys;

    @Unique
    private Long2IntOpenHashMap chunking$tombstonedKeys;

    @Unique
    private static final int CHUNKING$MAX_TRAILING_PER_FRAME = 16;

    @Unique
    private Long2ObjectOpenHashMap<ArrayDeque<QueuedPacketAccess>> chunking$trailingByKey;

    @Unique
    private ArrayDeque<QueuedPacketAccess> chunking$trailingContinuation;

    @Unique
    private LongArrayFIFOQueue chunking$trailingContKeyQueue;

    @Unique
    private Long2IntOpenHashMap chunking$trailingContKeys;

    @Unique
    private Long2IntOpenHashMap chunking$trailingContTombstones;

    @Unique
    private Long2ObjectLinkedOpenHashMap<QueuedPacketAccess> chunking$pendingUnloads;

    @Unique
    private int chunking$deferredChunkCount;

    @Unique
    private Object chunking$lastLevel;

    @Unique
    private int chunking$lastTrailingCount;

    @Unique
    private boolean chunking$hasSidecarState() {
        return this.chunking$lastLevel != null
                || (this.chunking$deferredChunks != null && !this.chunking$deferredChunks.isEmpty())
                || (this.chunking$pendingUnloads != null && !this.chunking$pendingUnloads.isEmpty())
                || (this.chunking$trailingContinuation != null && !this.chunking$trailingContinuation.isEmpty())
                || (this.chunking$trailingByKey != null && !this.chunking$trailingByKey.isEmpty());
    }

    @Unique
    private void chunking$clearSidecar(boolean flushBatchControl) {
        if (flushBatchControl && this.chunking$deferredChunks != null && !this.chunking$deferredChunks.isEmpty()) {
            while (!this.closed && !this.chunking$deferredChunks.isEmpty()) {
                QueuedPacketAccess item = this.chunking$deferredChunks.pollFirst();
                if (item == null) {
                    continue;
                }
                Packet<?> pkt = item.chunking$packet();
                if (pkt instanceof ClientboundChunkBatchStartPacket
                        || pkt instanceof ClientboundChunkBatchFinishedPacket) {
                    item.chunking$handle();
                }
            }
        }
        if (this.chunking$deferredChunks != null) {
            for (QueuedPacketAccess item : this.chunking$deferredChunks) {
                if (item != null && item.chunking$packet() instanceof ClientboundLevelChunkWithLightPacket cp) {
                    com.chunking.engine.chunk.net.LocalChunkTransfer.releaseLocalChunkPacket(cp);
                }
            }
            this.chunking$deferredChunks.clear();
        }
        if (this.chunking$deferredKeys != null) {
            this.chunking$deferredKeys.clear();
        }
        if (this.chunking$tombstonedKeys != null) {
            this.chunking$tombstonedKeys.clear();
        }
        if (this.chunking$trailingByKey != null) {
            this.chunking$trailingByKey.clear();
        }
        if (this.chunking$trailingContinuation != null) {
            this.chunking$trailingContinuation.clear();
        }
        if (this.chunking$trailingContKeyQueue != null) {
            this.chunking$trailingContKeyQueue.clear();
        }
        if (this.chunking$trailingContKeys != null) {
            this.chunking$trailingContKeys.clear();
        }
        if (this.chunking$trailingContTombstones != null) {
            this.chunking$trailingContTombstones.clear();
        }
        if (this.chunking$pendingUnloads != null) {
            this.chunking$pendingUnloads.clear();
        }
        this.chunking$deferredChunkCount = 0;
        this.chunking$lastLevel = null;
        ClientRuntime.recordClientPacketQueueSize(0);
    }

    @Unique
    private void chunking$enqueueDeferred(QueuedPacketAccess item, long chunkKey, boolean isChunk) {
        if (isChunk && chunking$isKeyDeferred(chunkKey)) {
            // drop older queued chunk and its stale updates
            chunking$tombstoneDeferredKey(chunkKey);
        }
        ArrayDeque<QueuedPacketAccess> q = this.chunking$deferredChunks;
        if (q == null) {
            q = new ArrayDeque<>(64);
            this.chunking$deferredChunks = q;
        }
        q.addLast(item);
        if (isChunk) {
            this.chunking$deferredChunkCount++;
            Long2IntOpenHashMap keys = this.chunking$deferredKeys;
            if (keys == null) {
                keys = new Long2IntOpenHashMap(64);
                this.chunking$deferredKeys = keys;
            }
            keys.addTo(chunkKey, 1);
        }
    }

    @Unique
    private void chunking$enqueueTrailing(long chunkKey, QueuedPacketAccess item) {
        Long2ObjectOpenHashMap<ArrayDeque<QueuedPacketAccess>> map = this.chunking$trailingByKey;
        if (map == null) {
            map = new Long2ObjectOpenHashMap<>(32);
            this.chunking$trailingByKey = map;
        }
        ArrayDeque<QueuedPacketAccess> list = map.get(chunkKey);
        if (list == null) {
            list = new ArrayDeque<>(4);
            map.put(chunkKey, list);
        }
        list.addLast(item);
    }

    @Unique
    private long chunking$drainTrailing(long chunkKey, long budgetRemainingNs, int maxItems) {
        this.chunking$lastTrailingCount = 0;
        Long2ObjectOpenHashMap<ArrayDeque<QueuedPacketAccess>> map = this.chunking$trailingByKey;
        if (map == null || map.isEmpty()) {
            return 0L;
        }
        ArrayDeque<QueuedPacketAccess> list = map.remove(chunkKey);
        if (list == null || list.isEmpty()) {
            return 0L;
        }
        long t0 = System.nanoTime();
        long spent = 0L;
        int handled = 0;
        while (!this.closed && !list.isEmpty()) {
            if (handled >= maxItems || (handled > 0 && spent >= budgetRemainingNs)) {
                while (!list.isEmpty()) {
                    QueuedPacketAccess rem = list.pollFirst();
                    if (rem != null) {
                        chunking$enqueueTrailingContinuation(chunkKey, rem);
                    }
                }
                break;
            }
            QueuedPacketAccess dep = list.pollFirst();
            if (dep != null) {
                dep.chunking$handle();
                handled++;
                spent = Math.max(0L, System.nanoTime() - t0);
            }
        }
        this.chunking$lastTrailingCount = handled;
        return spent;
    }

    @Unique
    private void chunking$enqueueTrailingContinuation(long chunkKey, QueuedPacketAccess item) {
        ArrayDeque<QueuedPacketAccess> cont = this.chunking$trailingContinuation;
        if (cont == null) {
            cont = new ArrayDeque<>(16);
            this.chunking$trailingContinuation = cont;
        }
        LongArrayFIFOQueue keyQ = this.chunking$trailingContKeyQueue;
        if (keyQ == null) {
            keyQ = new LongArrayFIFOQueue(16);
            this.chunking$trailingContKeyQueue = keyQ;
        }
        Long2IntOpenHashMap keyCounts = this.chunking$trailingContKeys;
        if (keyCounts == null) {
            keyCounts = new Long2IntOpenHashMap(16);
            this.chunking$trailingContKeys = keyCounts;
        }
        cont.addLast(item);
        keyQ.enqueue(chunkKey);
        keyCounts.addTo(chunkKey, 1);
    }

    @Unique
    private void chunking$decrementTrailingContKey(long chunkKey) {
        Long2IntOpenHashMap keyCounts = this.chunking$trailingContKeys;
        if (keyCounts != null) {
            int prev = keyCounts.addTo(chunkKey, -1);
            if (prev <= 1) {
                keyCounts.remove(chunkKey);
            }
        }
    }

    @Unique
    private boolean chunking$isKeyInTrailingCont(long chunkKey) {
        Long2IntOpenHashMap keyCounts = this.chunking$trailingContKeys;
        return keyCounts != null && keyCounts.containsKey(chunkKey);
    }

    @Unique
    private void chunking$tombstoneTrailingContKey(long chunkKey) {
        Long2IntOpenHashMap keyCounts = this.chunking$trailingContKeys;
        if (keyCounts == null || keyCounts.isEmpty()) {
            return;
        }
        int live = keyCounts.remove(chunkKey);
        if (live <= 0) {
            return;
        }
        Long2IntOpenHashMap tombs = this.chunking$trailingContTombstones;
        if (tombs == null) {
            tombs = new Long2IntOpenHashMap(16);
            this.chunking$trailingContTombstones = tombs;
        }
        tombs.addTo(chunkKey, live);
    }

    @Unique
    private boolean chunking$consumeTrailingContTombstone(long chunkKey) {
        Long2IntOpenHashMap tombs = this.chunking$trailingContTombstones;
        if (tombs == null || tombs.isEmpty()) {
            return false;
        }
        int prev = tombs.addTo(chunkKey, -1);
        if (prev <= 1) {
            tombs.remove(chunkKey);
        }
        return prev > 0;
    }

    @Unique
    private void chunking$drainDeferredUntilKeyHandled(long targetKey) {
        ArrayDeque<QueuedPacketAccess> sidecar = this.chunking$deferredChunks;
        if (sidecar == null || sidecar.isEmpty() || !chunking$isKeyDeferred(targetKey)) {
            return;
        }
        long startNs = System.nanoTime();
        QueuedPacketAccess newest = null;
        java.util.Iterator<QueuedPacketAccess> it = sidecar.iterator();
        while (it.hasNext()) {
            QueuedPacketAccess item = it.next();
            if (item == null) {
                continue;
            }
            Packet<?> p = item.chunking$packet();
            if (p instanceof ClientboundLevelChunkWithLightPacket cp) {
                long key = ChunkPos.pack(
                        com.chunking.engine.version.McCompat.chunkX(cp),
                        com.chunking.engine.version.McCompat.chunkZ(cp));
                if (key == targetKey) {
                    it.remove();
                    if (newest != null && newest.chunking$packet() instanceof ClientboundLevelChunkWithLightPacket prevCp) {
                        com.chunking.engine.chunk.net.LocalChunkTransfer.releaseLocalChunkPacket(prevCp);
                    }
                    newest = item;
                }
            }
        }
        Long2IntOpenHashMap tombs = this.chunking$tombstonedKeys;
        if (tombs != null) {
            tombs.remove(targetKey);
        }
        Long2IntOpenHashMap keys = this.chunking$deferredKeys;
        if (keys != null) {
            int removed = keys.remove(targetKey);
            if (removed > 0) {
                this.chunking$deferredChunkCount = Math.max(0, this.chunking$deferredChunkCount - removed);
            }
        }
        if (newest != null) {
            chunking$tombstoneTrailingContKey(targetKey);
            newest.chunking$handle();
            chunking$drainTrailing(targetKey, 500_000L, CHUNKING$MAX_TRAILING_PER_FRAME);
        }
        long elapsed = System.nanoTime() - startNs;
        if (elapsed > 0L) {
            ClientRuntime.consumeStreamingBudget(elapsed);
        }
    }

    @Unique
    private void chunking$cancelPendingUnload(long chunkKey) {
        Long2ObjectLinkedOpenHashMap<QueuedPacketAccess> map = this.chunking$pendingUnloads;
        if (map != null && !map.isEmpty()) {
            map.remove(chunkKey);
        }
    }

    @Unique
    private void chunking$enqueuePendingUnload(long chunkKey, QueuedPacketAccess item) {
        Long2ObjectLinkedOpenHashMap<QueuedPacketAccess> map = this.chunking$pendingUnloads;
        if (map == null) {
            map = new Long2ObjectLinkedOpenHashMap<>(32);
            this.chunking$pendingUnloads = map;
        }
        map.putAndMoveToLast(chunkKey, item);
    }

    @Unique
    private void chunking$drainPendingUnloads(int maxCount, long budgetNs) {
        Long2ObjectLinkedOpenHashMap<QueuedPacketAccess> map = this.chunking$pendingUnloads;
        if (map == null || map.isEmpty() || maxCount <= 0) {
            return;
        }
        long t0 = System.nanoTime();
        int handled = 0;
        while (!this.closed && !map.isEmpty() && handled < maxCount) {
            QueuedPacketAccess item = map.removeFirst();
            if (item == null) {
                continue;
            }
            item.chunking$handle();
            handled++;
            if (System.nanoTime() - t0 >= budgetNs) {
                break;
            }
        }
        if (handled > 0) {
            long elapsed = System.nanoTime() - t0;
            if (elapsed > 0L) {
                ClientRuntime.consumeStreamingBudget(elapsed);
            }
        }
    }

    @Unique
    private void chunking$decrementDeferredKey(long chunkKey) {
        Long2IntOpenHashMap keys = this.chunking$deferredKeys;
        if (keys != null) {
            int prev = keys.addTo(chunkKey, -1);
            if (prev <= 1) {
                keys.remove(chunkKey);
            }
        }
    }

    @Unique
    private boolean chunking$isKeyDeferred(long chunkKey) {
        Long2IntOpenHashMap keys = this.chunking$deferredKeys;
        return keys != null && keys.containsKey(chunkKey);
    }

    @Unique
    private boolean chunking$tombstoneDeferredKey(long chunkKey) {
        chunking$tombstoneTrailingContKey(chunkKey);
        if (this.chunking$trailingByKey != null) {
            this.chunking$trailingByKey.remove(chunkKey);
        }
        Long2IntOpenHashMap keys = this.chunking$deferredKeys;
        if (keys == null) {
            return false;
        }
        int live = keys.remove(chunkKey);
        if (live <= 0) {
            return false;
        }
        this.chunking$deferredChunkCount = Math.max(0, this.chunking$deferredChunkCount - live);
        Long2IntOpenHashMap tombs = this.chunking$tombstonedKeys;
        if (tombs == null) {
            tombs = new Long2IntOpenHashMap(32);
            this.chunking$tombstonedKeys = tombs;
        }
        tombs.addTo(chunkKey, live);
        return true;
    }

    @Unique
    private boolean chunking$consumeTombstone(long chunkKey) {
        Long2IntOpenHashMap tombs = this.chunking$tombstonedKeys;
        if (tombs == null || tombs.isEmpty()) {
            return false;
        }
        int prev = tombs.addTo(chunkKey, -1);
        if (prev <= 1) {
            tombs.remove(chunkKey);
        }
        return prev > 0;
    }

    @Unique
    private long chunking$dependentChunkKey(Packet<?> pkt) {
        if (pkt instanceof ClientboundLightUpdatePacket lightPkt) {
            return ChunkPos.pack(
                    com.chunking.engine.version.McCompat.lightX(lightPkt),
                    com.chunking.engine.version.McCompat.lightZ(lightPkt));
        }
        if (pkt instanceof ClientboundBlockUpdatePacket blockPkt) {
            BlockPos bp = blockPkt.getPos();
            return ChunkPos.pack(bp.getX() >> 4, bp.getZ() >> 4);
        }
        if (pkt instanceof ClientboundBlockEntityDataPacket bePkt) {
            BlockPos bp = bePkt.getPos();
            return ChunkPos.pack(bp.getX() >> 4, bp.getZ() >> 4);
        }
        if (pkt instanceof ClientboundBlockEventPacket evPkt) {
            BlockPos bp = evPkt.getPos();
            return ChunkPos.pack(bp.getX() >> 4, bp.getZ() >> 4);
        }
        if (pkt instanceof ClientboundSectionBlocksUpdatePacket) {
            SectionPos sp = ((SectionBlocksUpdatePacketAccessor) (Object) pkt).chunking$sectionPos();
            if (sp != null) {
                return ChunkPos.pack(sp.x(), sp.z());
            }
        }
        return Long.MIN_VALUE;
    }

    @Inject(method = "processQueuedPackets", at = @At("HEAD"), cancellable = true)
    private void chunking$budgetClientChunkPacketsFifo(CallbackInfo ci) {
        if (this.closed || Thread.currentThread() != this.runningThread) {
            if (this.closed && chunking$hasSidecarState()) {
                chunking$clearSidecar(false);
            }
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.packetProcessor() != (Object) this) {
            return;
        }
        if (mc.level == null) {
            if (chunking$hasSidecarState()) {
                chunking$clearSidecar(false);
            }
            return;
        }
        if (this.chunking$lastLevel != null && this.chunking$lastLevel != mc.level) {
            chunking$clearSidecar(true);
        }
        this.chunking$lastLevel = mc.level;
        boolean hasDeferred = this.chunking$deferredChunks != null && !this.chunking$deferredChunks.isEmpty();
        boolean hasTrailingCont = this.chunking$trailingContinuation != null && !this.chunking$trailingContinuation.isEmpty();
        boolean hasPendingUnloads = this.chunking$pendingUnloads != null && !this.chunking$pendingUnloads.isEmpty();
        Object head = this.packetsToBeHandled.peek();
        if (head == null && !hasDeferred && !hasTrailingCont && !hasPendingUnloads) {
            if (ClientRuntime.clientPacketQueueSize() != 0) {
                ClientRuntime.recordClientPacketQueueSize(0);
            }
            ci.cancel();
            return;
        }
        if (head != null && !(head instanceof QueuedPacketAccess)) {
            return;
        }
        // Fast path: when no chunk/unload backlog exists and head is a non-chunk packet,
        // drain non-chunk packets directly without computing chunk-streaming budgets.
        if (!hasDeferred && !hasTrailingCont && !hasPendingUnloads) {
            while (!this.closed) {
                Object peeked = this.packetsToBeHandled.peek();
                if (peeked == null) {
                    if (ClientRuntime.clientPacketQueueSize() != 0) {
                        ClientRuntime.recordClientPacketQueueSize(0);
                    }
                    ci.cancel();
                    return;
                }
                if (!(peeked instanceof QueuedPacketAccess qa)) {
                    return;
                }
                Packet<?> pk = qa.chunking$packet();
                if (pk instanceof ClientboundLevelChunkWithLightPacket
                        || pk instanceof ClientboundForgetLevelChunkPacket
                        || pk instanceof ClientboundChunkBatchStartPacket
                        || pk instanceof ClientboundChunkBatchFinishedPacket) {
                    break;
                }
                this.packetsToBeHandled.poll();
                qa.chunking$handle();
                if (mc.level != this.chunking$lastLevel) {
                    chunking$clearSidecar(mc.level != null && this.chunking$lastLevel != null);
                    this.chunking$lastLevel = mc.level;
                    if (mc.level == null) {
                        ci.cancel();
                        return;
                    }
                }
            }
        }

        boolean guiTransition = ClientRuntime.isInGuiTransition();
        int chunkBacklog = this.chunking$deferredChunkCount;
        FrameGuard gov = FrameGuard.get();
        long budgetNs = gov.packetBudgetNs();
        int minChunks = gov.minChunkPacketsPerFrame();
        int maxChunks = gov.maxChunkPacketsPerFrame();
        boolean frameHitch = gov.isInFrameHitch() || ClientRuntime.isInLocalFrameSpike();
        boolean movingFast = ClientRuntime.get().isMovingFast();
        boolean turningFast = ClientRuntime.get().isTurningFast();
        double baseMs = Math.max(2.2D, gov.frameBaselineMs());

        if (guiTransition || frameHitch) {
            budgetNs = 500_000L;
            minChunks = chunkBacklog < 32 ? 0 : 1;
            maxChunks = 2;
        } else if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            double pct = movingFast ? 150_000.0D : 115_000.0D;
            long scaledNs = (long) (baseMs * pct);
            if (turningFast || gov.level() == FrameGuard.Level.SEVERE) {
                budgetNs = Math.max(260_000L, Math.min(2_000_000L, scaledNs));
                maxChunks = Math.max(2, Math.min(5, (int) Math.round(baseMs / 4.5D)));
            } else {
                budgetNs = Math.max(360_000L, Math.min(2_600_000L, scaledNs));
                maxChunks = movingFast
                        ? Math.max(2, Math.min(8, (int) Math.round(baseMs / 2.8D)))
                        : Math.max(2, Math.min(5, (int) Math.round(baseMs / 4.5D)));
            }
            if (gov.isColdStartShieldWindow()) {
                budgetNs = Math.min(budgetNs, 450_000L);
                maxChunks = 2;
            } else if (gov.isInitialWorldLoadWindow()) {
                budgetNs = Math.min(budgetNs, Math.max(320_000L, (long) (baseMs * 115_000.0D)));
                maxChunks = Math.min(maxChunks, 3);
            }
            minChunks = 1;
        } else if (!gov.isInitialWorldLoadWindow()) {
            int cpus = AVAILABLE_PROCESSORS;
            if (turningFast && !movingFast) {
                budgetNs = Math.min(Math.max(budgetNs, 1_000_000L), 1_400_000L);
                maxChunks = Math.min(maxChunks, cpus <= 4 ? 4 : 8);
            } else if (movingFast) {
                budgetNs = Math.max(budgetNs, cpus <= 4 ? 1_800_000L : (cpus <= 8 ? 2_200_000L : 2_800_000L));
                maxChunks = Math.max(maxChunks, cpus <= 4 ? 10 : (cpus <= 8 ? 16 : 24));
            } else {
                budgetNs = Math.max(budgetNs, cpus <= 4 ? 1_500_000L : 2_000_000L);
                maxChunks = Math.max(maxChunks, cpus <= 4 ? 8 : (cpus <= 8 ? 12 : 16));
            }
        }
        // ramp up if deferred backlog grows so heap stays lean
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS
                && !guiTransition
                && !frameHitch
                && !gov.isInitialWorldLoadWindow()
                && !turningFast
                && chunkBacklog > 12) {
            double ramp = Math.min(1.0D, (chunkBacklog - 12) / 32.0D);
            long capRamp = Math.min(2_800_000L, Math.max(400_000L, (long) (baseMs * 185_000.0D)));
            budgetNs = Math.max(budgetNs, Math.round(budgetNs + ramp * (capRamp - budgetNs)));
            maxChunks = maxChunks + (int) Math.round(ramp * (movingFast ? 4.0D : 2.0D));
        }
        // remote catch-up (batch ACK runs on Netty thread)
        if (!guiTransition && !frameHitch && !gov.isInitialWorldLoadWindow() && chunkBacklog > 96) {
            int extra = Math.min(8, (chunkBacklog - 96) / 24 + 2);
            maxChunks = Math.max(maxChunks, maxChunks + extra);
            long catchupBudget = Math.max(600_000L, Math.min(2_000_000L, (long) (baseMs * 250_000.0D)));
            budgetNs = Math.max(budgetNs, catchupBudget);
            if (chunkBacklog > 384) {
                int minCap = baseMs < 3.0D ? 3 : 6;
                minChunks = Math.max(minChunks, Math.min(minCap, (chunkBacklog - 384) / 64 + 2));
            }
        }
        // shared across runTick calls in one frame
        budgetNs = ClientRuntime.remainingStreamingBudgetNs(budgetNs);
        if ((turningFast || ClientRuntime.isStreamingBudgetExhausted()) && chunkBacklog < 32) {
            minChunks = 0;
        }
        minChunks = Math.max(0, minChunks);
        maxChunks = Math.max(minChunks, maxChunks);

        int chunksHandled = 0;
        long chunkSpentNs = 0L;
        long prevChunkEndNs = 0L;
        int trailingHandled = 0;
        int forgetsHandled = 0;
        long forgetSpentNs = 0L;

        // lane 0: finish leftover trailing packets first
        ArrayDeque<QueuedPacketAccess> trailingCont = this.chunking$trailingContinuation;
        LongArrayFIFOQueue trailingContKeyQ = this.chunking$trailingContKeyQueue;
        if (trailingCont != null && !trailingCont.isEmpty()) {
            long tcStart = System.nanoTime();
            while (!this.closed && !trailingCont.isEmpty()) {
                if (trailingHandled >= CHUNKING$MAX_TRAILING_PER_FRAME
                        || (trailingHandled > 0 && chunkSpentNs >= budgetNs)) {
                    break;
                }
                QueuedPacketAccess dep = trailingCont.pollFirst();
                long depKey = (trailingContKeyQ != null && !trailingContKeyQ.isEmpty())
                        ? trailingContKeyQ.dequeueLong()
                        : Long.MIN_VALUE;
                if (depKey != Long.MIN_VALUE) {
                    if (chunking$consumeTrailingContTombstone(depKey)) {
                        continue;
                    }
                    chunking$decrementTrailingContKey(depKey);
                }
                if (dep != null) {
                    dep.chunking$handle();
                    trailingHandled++;
                    chunkSpentNs = Math.max(0L, System.nanoTime() - tcStart);
                }
            }
        }

        // Drain pending chunk unloads BEFORE deferred chunks so Sodium frees arena slots first
        boolean sodiumLoaded = com.chunking.engine.base.MixinPlugin.isSodiumLoaded();
        boolean drainedUnloadsBeforeLane1 = false;
        if (hasPendingUnloads && sodiumLoaded) {
            long ut0 = System.nanoTime();
            chunking$drainPendingUnloads(16, 450_000L);
            long uElapsed = Math.max(0L, System.nanoTime() - ut0);
            forgetSpentNs += uElapsed;
            chunkSpentNs += uElapsed;
            drainedUnloadsBeforeLane1 = true;
        }

        // Lane 1: drain deferred chunks within budget
        ArrayDeque<QueuedPacketAccess> sidecar = this.chunking$deferredChunks;
        while (!this.closed && sidecar != null && !sidecar.isEmpty()) {
            QueuedPacketAccess nextDeferred = sidecar.peekFirst();
            Packet<?> p = nextDeferred.chunking$packet();
            if (p instanceof ClientboundLevelChunkWithLightPacket cp) {
                long key = ChunkPos.pack(
                        com.chunking.engine.version.McCompat.chunkX(cp),
                        com.chunking.engine.version.McCompat.chunkZ(cp));
                if (chunking$consumeTombstone(key)) {
                    sidecar.pollFirst();
                    com.chunking.engine.chunk.net.LocalChunkTransfer.releaseLocalChunkPacket(cp);
                    continue;
                }
                if (chunksHandled >= minChunks && (chunksHandled >= maxChunks || chunkSpentNs >= budgetNs)) {
                    break;
                }
                sidecar.pollFirst();
                if (this.chunking$deferredChunkCount > 0) {
                    this.chunking$deferredChunkCount--;
                }
                chunking$decrementDeferredKey(key);
                chunking$cancelPendingUnload(key);
                long t0 = prevChunkEndNs != 0L ? prevChunkEndNs : System.nanoTime();
                chunking$tombstoneTrailingContKey(key);
                nextDeferred.chunking$handle();
                long t1 = System.nanoTime();
                chunkSpentNs += Math.max(0L, t1 - t0);
                if (!chunking$isKeyDeferred(key)) {
                    int trailCap = Math.max(0, CHUNKING$MAX_TRAILING_PER_FRAME - trailingHandled);
                    long remNs = Math.max(0L, budgetNs - chunkSpentNs);
                    if (trailCap > 0 && remNs > 0L) {
                        chunkSpentNs += chunking$drainTrailing(key, remNs, trailCap);
                        trailingHandled += this.chunking$lastTrailingCount;
                    } else {
                        chunking$drainTrailing(key, 0L, 0);
                    }
                    prevChunkEndNs = 0L;
                } else {
                    prevChunkEndNs = t1;
                }
                chunksHandled++;
            } else {
                // fire batch-done right after its chunks drain
                sidecar.pollFirst();
                prevChunkEndNs = 0L;
                nextDeferred.chunking$handle();
            }
        }

        // lane 2: non-chunk packets never wait on chunks
        while (!this.closed) {
            Object next = this.packetsToBeHandled.peek();
            if (next == null) {
                break;
            }
            if (!(next instanceof QueuedPacketAccess)) {
                return;
            }
            QueuedPacketAccess acc = (QueuedPacketAccess) this.packetsToBeHandled.poll();
            if (acc == null) {
                break;
            }
            Packet<?> pkt = acc.chunking$packet();
            if (pkt instanceof ClientboundLevelChunkWithLightPacket cp) {
                long key = ChunkPos.pack(
                        com.chunking.engine.version.McCompat.chunkX(cp),
                        com.chunking.engine.version.McCompat.chunkZ(cp));
                chunking$cancelPendingUnload(key);
                boolean sidecarNonEmpty = this.chunking$deferredChunks != null && !this.chunking$deferredChunks.isEmpty();
                if (sidecarNonEmpty || (chunksHandled >= minChunks && (chunksHandled >= maxChunks || chunkSpentNs >= budgetNs))) {
                    chunking$enqueueDeferred(acc, key, true);
                } else {
                    long t0 = prevChunkEndNs != 0L ? prevChunkEndNs : System.nanoTime();
                    chunking$tombstoneTrailingContKey(key);
                    if (this.chunking$trailingByKey != null) {
                        this.chunking$trailingByKey.remove(key);
                    }
                    acc.chunking$handle();
                    long t1 = System.nanoTime();
                    chunkSpentNs += Math.max(0L, t1 - t0);
                    prevChunkEndNs = t1;
                    chunksHandled++;
                }
            } else if (pkt instanceof ClientboundChunkBatchStartPacket
                    || pkt instanceof ClientboundChunkBatchFinishedPacket) {
                if (this.chunking$deferredChunks != null && !this.chunking$deferredChunks.isEmpty()) {
                    chunking$enqueueDeferred(acc, 0L, false);
                } else {
                    prevChunkEndNs = 0L;
                    acc.chunking$handle();
                }
            } else if (pkt instanceof ClientboundForgetLevelChunkPacket forgetPkt) {
                prevChunkEndNs = 0L;
                int fx = forgetPkt.pos().x();
                int fz = forgetPkt.pos().z();
                long key = forgetPkt.pos().pack();
                boolean tombstoned = chunking$tombstoneDeferredKey(key);
                boolean currentlyLoaded = mc.level != null
                        && mc.level.getChunkSource().getChunk(fx, fz, false) != null;
                if (!tombstoned || currentlyLoaded) {
                    int forgetCap = sodiumLoaded
                            ? 16
                            : ((turningFast || frameHitch || guiTransition || gov.isInitialWorldLoadWindow()) ? 2 : 4);
                    long forgetBudgetNs = sodiumLoaded ? 450_000L : 250_000L;
                    if (forgetsHandled < forgetCap
                            && forgetSpentNs < forgetBudgetNs
                            && (this.chunking$pendingUnloads == null || this.chunking$pendingUnloads.isEmpty())) {
                        long ft0 = System.nanoTime();
                        acc.chunking$handle();
                        long fElapsed = Math.max(0L, System.nanoTime() - ft0);
                        forgetSpentNs += fElapsed;
                        chunkSpentNs += fElapsed;
                        forgetsHandled++;
                    } else {
                        chunking$enqueuePendingUnload(key, acc);
                    }
                }
            } else {
                if (pkt instanceof ClientboundSetChunkCacheCenterPacket
                        && this.chunking$pendingUnloads != null && !this.chunking$pendingUnloads.isEmpty()) {
                    // Drain pending unloads BEFORE shifting viewCenter so ClientChunkCache.drop() never skips them
                    long ut0 = System.nanoTime();
                    chunking$drainPendingUnloads(Integer.MAX_VALUE, Long.MAX_VALUE);
                    long uElapsed = Math.max(0L, System.nanoTime() - ut0);
                    forgetSpentNs += uElapsed;
                    chunkSpentNs += uElapsed;
                }
                if (pkt instanceof ClientboundChunksBiomesPacket biomesPkt && this.chunking$deferredChunkCount > 0) {
                    for (ClientboundChunksBiomesPacket.ChunkBiomeData entry : biomesPkt.chunkBiomeData()) {
                        long k = entry.pos().pack();
                        if (chunking$isKeyDeferred(k)) {
                            chunking$drainDeferredUntilKeyHandled(k);
                        }
                    }
                }
                if (pkt instanceof ClientboundBlockChangedAckPacket) {
                    boolean hasTrailing = this.chunking$trailingByKey != null && !this.chunking$trailingByKey.isEmpty();
                    boolean hasCont = this.chunking$trailingContinuation != null && !this.chunking$trailingContinuation.isEmpty();
                    if (hasCont) {
                        ArrayDeque<QueuedPacketAccess> tc = this.chunking$trailingContinuation;
                        LongArrayFIFOQueue tcKeys = this.chunking$trailingContKeyQueue;
                        long ackStart = System.nanoTime();
                        int ackCount = 0;
                        while (!this.closed && !tc.isEmpty() && ackCount < 64) {
                            if (ackCount > 0 && (System.nanoTime() - ackStart) >= 500_000L) {
                                break;
                            }
                            QueuedPacketAccess dep = tc.pollFirst();
                            long dk = (tcKeys != null && !tcKeys.isEmpty()) ? tcKeys.dequeueLong() : Long.MIN_VALUE;
                            if (dk != Long.MIN_VALUE) {
                                if (chunking$consumeTrailingContTombstone(dk)) {
                                    continue;
                                }
                                chunking$decrementTrailingContKey(dk);
                            }
                            if (dep != null) {
                                dep.chunking$handle();
                                ackCount++;
                            }
                        }
                    }
                    if (hasTrailing && this.chunking$trailingByKey != null) {
                        var it = this.chunking$trailingByKey.long2ObjectEntrySet().fastIterator();
                        while (!this.closed && it.hasNext()) {
                            var e = it.next();
                            if (!chunking$isKeyDeferred(e.getLongKey())) {
                                ArrayDeque<QueuedPacketAccess> list = e.getValue();
                                it.remove();
                                if (list != null) {
                                    while (!this.closed && !list.isEmpty()) {
                                        QueuedPacketAccess dep = list.pollFirst();
                                        if (dep != null) {
                                            dep.chunking$handle();
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (pkt instanceof ClientboundBundlePacket bundlePkt
                        && (this.chunking$deferredChunkCount > 0
                        || (this.chunking$trailingContKeys != null && !this.chunking$trailingContKeys.isEmpty()))) {
                    for (Packet<?> sub : bundlePkt.subPackets()) {
                        long sk = chunking$dependentChunkKey(sub);
                        if (sk != Long.MIN_VALUE && chunking$isKeyDeferred(sk)) {
                            chunking$drainDeferredUntilKeyHandled(sk);
                        }
                    }
                }
                if (pkt instanceof ClientboundPlayerPositionPacket posPkt && this.chunking$deferredChunkCount > 0) {
                    Vec3 targetPos = mc.player != null
                            ? PositionMoveRotation.calculateAbsolute(
                                    PositionMoveRotation.of(mc.player),
                                    posPkt.change(),
                                    posPkt.relatives()
                            ).position()
                            : posPkt.change().position();
                    long targetKey = ChunkPos.pack(Mth.floor(targetPos.x()) >> 4, Mth.floor(targetPos.z()) >> 4);
                    if (chunking$isKeyDeferred(targetKey)) {
                        chunking$drainDeferredUntilKeyHandled(targetKey);
                    }
                }
                boolean hasContKeys = this.chunking$trailingContKeys != null && !this.chunking$trailingContKeys.isEmpty();
                long depKey = (this.chunking$deferredChunkCount > 0 || hasContKeys)
                        ? chunking$dependentChunkKey(pkt)
                        : Long.MIN_VALUE;
                if (depKey != Long.MIN_VALUE) {
                    if (chunking$isKeyDeferred(depKey)) {
                        chunking$enqueueTrailing(depKey, acc);
                        continue;
                    }
                    if (chunking$isKeyInTrailingCont(depKey)) {
                        chunking$enqueueTrailingContinuation(depKey, acc);
                        continue;
                    }
                }
                prevChunkEndNs = 0L;
                acc.chunking$handle();
                if (mc.level != this.chunking$lastLevel) {
                    chunking$clearSidecar(mc.level != null && this.chunking$lastLevel != null);
                    this.chunking$lastLevel = mc.level;
                }
            }
        }

        if (!drainedUnloadsBeforeLane1 && chunkSpentNs < budgetNs) {
            if (turningFast || frameHitch || guiTransition || gov.isInitialWorldLoadWindow()) {
                long ut0 = System.nanoTime();
                chunking$drainPendingUnloads(2, 150_000L);
                chunkSpentNs += Math.max(0L, System.nanoTime() - ut0);
            } else {
                int unloadSize = this.chunking$pendingUnloads != null ? this.chunking$pendingUnloads.size() : 0;
                long ut0 = System.nanoTime();
                if (baseMs < 2.5D) {
                    int cap = unloadSize > 128 ? 8 : (unloadSize > 48 ? 4 : 2);
                    long uBudget = unloadSize > 128 ? 350_000L : 180_000L;
                    chunking$drainPendingUnloads(cap, uBudget);
                } else {
                    int cap = unloadSize > 128 ? 16 : (unloadSize > 48 ? 8 : 4);
                    long uBudget = unloadSize > 128 ? 600_000L : 300_000L;
                    chunking$drainPendingUnloads(cap, uBudget);
                }
                chunkSpentNs += Math.max(0L, System.nanoTime() - ut0);
            }
        }
        ClientRuntime.recordClientPacketQueueSize(this.chunking$deferredChunkCount);
        if (chunkSpentNs > 0L) {
            ClientRuntime.consumeStreamingBudget(chunkSpentNs);
            ClientRuntime.addPktChunkNs(chunkSpentNs);
        }
        ci.cancel();
    }
}
