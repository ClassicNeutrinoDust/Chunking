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

// Two-lane Render-thread packet drain: gameplay, entity, sound, keepalive, unload, and light packets
// drain immediately with zero head-of-line blocking, while ClientboundLevelChunkWithLightPacket (and
// trailing batch-finish ACKs) pace through a bounded sidecar ArrayDeque with per-key tombstoning on
// Forget and per-key trailing queues for dependent light/block/block-entity updates.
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

    // Non-static @Unique fields must have no inline initializers (JEP 513 / Mixin 0.8.7).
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
            // Supersede any older queued chunk and its stale trailing updates for this coordinate.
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
        long startNs = System.nanoTime();
        ArrayDeque<QueuedPacketAccess> sidecar = this.chunking$deferredChunks;
        while (!this.closed && sidecar != null && !sidecar.isEmpty() && chunking$isKeyDeferred(targetKey)) {
            QueuedPacketAccess nextDeferred = sidecar.pollFirst();
            if (nextDeferred == null) {
                continue;
            }
            Packet<?> p = nextDeferred.chunking$packet();
            if (p instanceof ClientboundLevelChunkWithLightPacket cp) {
                long key = ChunkPos.pack(cp.getX(), cp.getZ());
                if (chunking$consumeTombstone(key)) {
                    continue;
                }
                if (this.chunking$deferredChunkCount > 0) {
                    this.chunking$deferredChunkCount--;
                }
                chunking$decrementDeferredKey(key);
                chunking$tombstoneTrailingContKey(key);
                nextDeferred.chunking$handle();
                if (!chunking$isKeyDeferred(key)) {
                    chunking$drainTrailing(key, 500_000L, CHUNKING$MAX_TRAILING_PER_FRAME);
                }
            } else {
                nextDeferred.chunking$handle();
            }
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
            return ChunkPos.pack(lightPkt.getX(), lightPkt.getZ());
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
            ClientRuntime.recordClientPacketQueueSize(0);
            ci.cancel();
            return;
        }
        if (head != null && !(head instanceof QueuedPacketAccess)) {
            return;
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
        double baseMs = Math.max(4.0D, gov.frameBaselineMs());

        if (guiTransition || frameHitch) {
            budgetNs = 500_000L;
            minChunks = chunkBacklog < 32 ? 0 : 1;
            maxChunks = 2;
        } else if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            double pct = movingFast ? 150_000.0D : 115_000.0D;
            long scaledNs = (long) (baseMs * pct);
            if (turningFast || gov.level() == FrameGuard.Level.SEVERE) {
                budgetNs = Math.max(550_000L, Math.min(2_000_000L, scaledNs));
                maxChunks = Math.max(2, Math.min(5, (int) Math.round(baseMs / 4.5D)));
            } else {
                budgetNs = Math.max(700_000L, Math.min(2_600_000L, scaledNs));
                maxChunks = movingFast
                        ? Math.max(3, Math.min(8, (int) Math.round(baseMs / 3.2D)))
                        : Math.max(2, Math.min(5, (int) Math.round(baseMs / 4.5D)));
            }
            if (gov.isInitialWorldLoadWindow()) {
                budgetNs = Math.min(budgetNs, Math.max(650_000L, (long) (baseMs * 110_000.0D)));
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
        // Smooth proportional catch-up if deferred chunk backlog grows, keeping heap lean without bursts.
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS
                && !guiTransition
                && !frameHitch
                && !gov.isInitialWorldLoadWindow()
                && !turningFast
                && chunkBacklog > 12) {
            double ramp = Math.min(1.0D, (chunkBacklog - 12) / 32.0D);
            long capRamp = Math.min(2_800_000L, Math.max(1_100_000L, (long) (baseMs * 185_000.0D)));
            budgetNs = Math.max(budgetNs, Math.round(budgetNs + ramp * (capRamp - budgetNs)));
            maxChunks = maxChunks + (int) Math.round(ramp * (movingFast ? 4.0D : 2.0D));
        }
        // High-water catch-up for remote servers whose chunk batch ACK runs on the Netty thread.
        if (chunkBacklog > 96) {
            int extra = Math.min(24, (chunkBacklog - 96) / 8 + 4);
            maxChunks = Math.max(maxChunks, maxChunks + extra);
            budgetNs = Math.max(budgetNs, 4_000_000L);
            if (chunkBacklog > 256) {
                minChunks = Math.max(minChunks, Math.min(32, chunkBacklog - 128));
            }
        }
        // Share ONE streaming budget across multiple runTick iterations within the same frame.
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

        // Lane 0: Drain leftover trailing packets from the previous frame before new chunks
        // so strict per-chunk packet ordering is preserved across frames.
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

        // Lane 1: Drain previously deferred chunks (and trailing batch-finish ACKs) within budget.
        ArrayDeque<QueuedPacketAccess> sidecar = this.chunking$deferredChunks;
        while (!this.closed && sidecar != null && !sidecar.isEmpty()) {
            QueuedPacketAccess nextDeferred = sidecar.peekFirst();
            Packet<?> p = nextDeferred.chunking$packet();
            if (p instanceof ClientboundLevelChunkWithLightPacket cp) {
                long key = ChunkPos.pack(cp.getX(), cp.getZ());
                if (chunking$consumeTombstone(key)) {
                    sidecar.pollFirst();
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
                // Trailing ClientboundChunkBatchFinishedPacket — emit immediately once preceding chunks drained.
                sidecar.pollFirst();
                prevChunkEndNs = 0L;
                nextDeferred.chunking$handle();
            }
        }

        // Lane 2: Drain the main incoming queue completely so gameplay, entity, sound, keepalive,
        // unload, and light packets NEVER suffer head-of-line blocking behind chunks.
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
                long key = ChunkPos.pack(cp.getX(), cp.getZ());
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
                    // Execute Forget immediately so drop/unload/CHUNK_UNLOAD/light removal always fire
                    // in strict order relative to SetChunkCacheCenter, SetChunkCacheRadius, and reloads.
                    acc.chunking$handle();
                }
            } else {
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
                        while (!this.closed && !tc.isEmpty()) {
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

        if (turningFast || frameHitch || guiTransition || gov.isInitialWorldLoadWindow()) {
            chunking$drainPendingUnloads(2, 150_000L);
        } else {
            int unloadSize = this.chunking$pendingUnloads != null ? this.chunking$pendingUnloads.size() : 0;
            chunking$drainPendingUnloads(unloadSize > 64 ? 12 : 8, 350_000L);
        }
        ClientRuntime.recordClientPacketQueueSize(this.chunking$deferredChunkCount);
        if (chunkSpentNs > 0L) {
            ClientRuntime.consumeStreamingBudget(chunkSpentNs);
            ClientRuntime.addPktChunkNs(chunkSpentNs);
        }
        ci.cancel();
    }
}
