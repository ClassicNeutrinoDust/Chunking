package com.chunking.engine.scheduler.mixin;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.ChunkEngine;
import com.chunking.engine.scheduler.LookAhead;
import com.chunking.engine.scheduler.MoveTracker;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongBidirectionalIterator;
import net.minecraft.server.level.ChunkTaskPriorityQueue;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

import java.util.List;

// Clamps priority indices for >32 view distances and pops the best velocity-cone chunk across buckets.
@Mixin(ChunkTaskPriorityQueue.class)
public abstract class PriorityQueueMixin {
    private static final int MAX_BUCKET_LOOKAHEAD = 24;
    private static final int MAX_PER_BUCKET_SCAN = 96;
    private static final int MAX_HALF_BUCKET_SCAN = 48;
    private static final int MAX_TOTAL_SCAN = 384;

    @Unique
    private double[] chunking$primaryParams;

    @Unique
    private int[] chunking$extraPcx;

    @Unique
    private int[] chunking$extraPcz;

    @Unique
    private double[] chunking$extraHx;

    @Unique
    private double[] chunking$extraHz;

    @Unique
    private double[] chunking$extraBias;

    @Shadow
    @Final
    private List<Long2ObjectLinkedOpenHashMap<List<Runnable>>> queuesPerPriority;

    @Shadow
    private volatile int topPriorityQueueIndex;

    @Shadow
    public abstract boolean hasWork();

    @ModifyVariable(method = "submit", at = @At("HEAD"), argsOnly = true, ordinal = 0)
    private int chunking$clampSubmitPriority(int priority) {
        int maxIdx = this.queuesPerPriority.size() - 1;
        return priority < 0 ? 0 : Math.min(maxIdx, priority);
    }

    @WrapMethod(method = "resortChunkTasks")
    private void chunking$clampResortChunkTasks(
            int oldPriority,
            ChunkPos pos,
            int newPriority,
            Operation<Void> original
    ) {
        int maxIdx = this.queuesPerPriority.size() - 1;
        if (maxIdx < 0) {
            return;
        }
        int clampedOld = oldPriority < 0 ? 0 : Math.min(maxIdx, oldPriority);
        int clampedNew = newPriority < 0 ? 0 : Math.min(maxIdx, newPriority);
        if (clampedOld == clampedNew) {
            return;
        }
        original.call(clampedOld, pos, clampedNew);
    }

    @WrapOperation(
            method = "release",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/List;clear()V"
            )
    )
    private void chunking$countClearedTasks(List<?> list, Operation<Void> original) {
        int sz = list.size();
        if (sz > 0) {
            com.chunking.engine.scheduler.TaskQueue.addReleaseRemoved(sz);
        }
        original.call(list);
    }

    @WrapMethod(method = "pop")
    private ChunkTaskPriorityQueue.TasksForChunk chunking$popNearestToPlayer(
            Operation<ChunkTaskPriorityQueue.TasksForChunk> original
    ) {
        if (!ModConfig.VELOCITY_CONE_SCHEDULER || !this.hasWork()) {
            return original.call();
        }
        long up = com.chunking.engine.scheduler.TaskQueue.urgentChunkPacked();
        boolean urgent = up != com.chunking.engine.scheduler.TaskQueue.NO_URGENT_CHUNK;
        int ux = urgent ? ChunkPos.getX(up) : 0;
        int uz = urgent ? ChunkPos.getZ(up) : 0;
        MoveTracker.PlayerMotion[] motions = ChunkEngine.get().velocityTracker().getAnyActiveMotions();
        boolean hasMotion = motions != null && motions.length > 0 && motions[0] != null;
        if (!urgent && !hasMotion) {
            return original.call();
        }
        int pcx = 0;
        int pcz = 0;
        double hx = 0.0D;
        double hz = 0.0D;
        double bias = 0.0D;

        int extraCount = 0;
        int[] extraPcx = null;
        int[] extraPcz = null;
        double[] extraHx = null;
        double[] extraHz = null;
        double[] extraBias = null;
        if (hasMotion) {
            MoveTracker.PlayerMotion primary = motions[0];
            pcx = ((int) Math.floor(primary.x)) >> 4;
            pcz = ((int) Math.floor(primary.z)) >> 4;

            double[] primaryParams = this.chunking$primaryParams;
            if (primaryParams == null) {
                primaryParams = new double[3];
                this.chunking$primaryParams = primaryParams;
            }
            LookAhead.computeHeadingParams(primary.vx, primary.vz, primary.lookX, primary.lookZ, primaryParams);
            hx = primaryParams[0];
            hz = primaryParams[1];
            bias = primaryParams[2];

            if (motions.length > 1) {
                int maxExtras = motions.length - 1;
                if (this.chunking$extraPcx == null || this.chunking$extraPcx.length < maxExtras) {
                    this.chunking$extraPcx = new int[maxExtras];
                    this.chunking$extraPcz = new int[maxExtras];
                    this.chunking$extraHx = new double[maxExtras];
                    this.chunking$extraHz = new double[maxExtras];
                    this.chunking$extraBias = new double[maxExtras];
                }
                extraPcx = this.chunking$extraPcx;
                extraPcz = this.chunking$extraPcz;
                extraHx = this.chunking$extraHx;
                extraHz = this.chunking$extraHz;
                extraBias = this.chunking$extraBias;
                for (int mi = 1; mi < motions.length; mi++) {
                    MoveTracker.PlayerMotion m = motions[mi];
                    if (m == null) {
                        continue;
                    }
                    extraPcx[extraCount] = ((int) Math.floor(m.x)) >> 4;
                    extraPcz[extraCount] = ((int) Math.floor(m.z)) >> 4;
                    LookAhead.computeHeadingParams(m.vx, m.vz, m.lookX, m.lookZ, primaryParams);
                    extraHx[extraCount] = primaryParams[0];
                    extraHz[extraCount] = primaryParams[1];
                    extraBias[extraCount] = primaryParams[2];
                    extraCount++;
                }
            }
        }

        int topIdx = this.topPriorityQueueIndex;
        int nLevels = this.queuesPerPriority.size();
        if (topIdx >= nLevels) {
            return original.call();
        }
        if (urgent) {
            long exactKey = ChunkPos.pack(ux, uz);
            for (int b = topIdx; b < nLevels; b++) {
                Long2ObjectLinkedOpenHashMap<List<Runnable>> map = this.queuesPerPriority.get(b);
                if (!map.isEmpty() && map.containsKey(exactKey)) {
                    List<Runnable> tasks = map.remove(exactKey);
                    if (tasks != null) {
                        while (this.hasWork() && this.queuesPerPriority.get(this.topPriorityQueueIndex).isEmpty()) {
                            this.topPriorityQueueIndex++;
                        }
                        return new ChunkTaskPriorityQueue.TasksForChunk(exactKey, tasks);
                    }
                }
            }
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dz == 0) {
                        continue;
                    }
                    long nKey = ChunkPos.pack(ux + dx, uz + dz);
                    for (int b = topIdx; b < nLevels; b++) {
                        Long2ObjectLinkedOpenHashMap<List<Runnable>> map = this.queuesPerPriority.get(b);
                        if (!map.isEmpty() && map.containsKey(nKey)) {
                            List<Runnable> tasks = map.remove(nKey);
                            if (tasks != null) {
                                while (this.hasWork() && this.queuesPerPriority.get(this.topPriorityQueueIndex).isEmpty()) {
                                    this.topPriorityQueueIndex++;
                                }
                                return new ChunkTaskPriorityQueue.TasksForChunk(nKey, tasks);
                            }
                        }
                    }
                }
            }
            for (int r = 2; r <= 3; r++) {
                for (int d = -r; d <= r; d++) {
                    for (int side = 0; side < 4; side++) {
                        int nx;
                        int nz;
                        if (side == 0) {
                            nx = ux - r;
                            nz = uz + d;
                        } else if (side == 1) {
                            nx = ux + r;
                            nz = uz + d;
                        } else if (side == 2) {
                            if (d == -r || d == r) {
                                continue;
                            }
                            nx = ux + d;
                            nz = uz - r;
                        } else {
                            if (d == -r || d == r) {
                                continue;
                            }
                            nx = ux + d;
                            nz = uz + r;
                        }
                        long nKey = ChunkPos.pack(nx, nz);
                        for (int b = topIdx; b < nLevels; b++) {
                            Long2ObjectLinkedOpenHashMap<List<Runnable>> map = this.queuesPerPriority.get(b);
                            if (!map.isEmpty() && map.containsKey(nKey)) {
                                List<Runnable> tasks = map.remove(nKey);
                                if (tasks != null) {
                                    while (this.hasWork() && this.queuesPerPriority.get(this.topPriorityQueueIndex).isEmpty()) {
                                        this.topPriorityQueueIndex++;
                                    }
                                    return new ChunkTaskPriorityQueue.TasksForChunk(nKey, tasks);
                                }
                            }
                        }
                    }
                }
            }
        }
        int maxBucket = urgent ? (nLevels - 1) : Math.min(nLevels - 1, topIdx + MAX_BUCKET_LOOKAHEAD);

        int bestBucket = -1;
        long bestKey = 0L;
        int bestScore = Integer.MAX_VALUE;
        int totalScanned = 0;

        int remainingNonEmpty = 0;
        for (int b = topIdx; b <= maxBucket; b++) {
            if (!this.queuesPerPriority.get(b).isEmpty()) {
                remainingNonEmpty++;
            }
        }
        for (int b = topIdx; b <= maxBucket && totalScanned < MAX_TOTAL_SCAN; b++) {
            Long2ObjectLinkedOpenHashMap<List<Runnable>> map = this.queuesPerPriority.get(b);
            if (map.isEmpty()) {
                continue;
            }
            int levelPenalty = (b - topIdx) * 4;
            if (!urgent && bestBucket >= 0 && levelPenalty >= bestScore) {
                break;
            }
            int remainingBudget = MAX_TOTAL_SCAN - totalScanned;
            // Reserve a minimum share per remaining non-empty bucket so outer dependency buckets
            // are not starved behind a single large bucket (e.g., bucket 33).
            int bucketQuota = Math.min(MAX_PER_BUCKET_SCAN, Math.max(16, remainingBudget / Math.max(1, remainingNonEmpty)));
            remainingNonEmpty--;
            int bucketScanned = 0;

            boolean splitHeadTail = map.size() > MAX_PER_BUCKET_SCAN;
            int headLimit = splitHeadTail ? Math.min(MAX_HALF_BUCKET_SCAN, bucketQuota / 2) : bucketQuota;
            LongIterator it = map.keySet().longIterator();
            while (it.hasNext() && bucketScanned < headLimit && totalScanned < MAX_TOTAL_SCAN) {
                long packed = it.nextLong();
                bucketScanned++;
                totalScanned++;
                int cx = ChunkPos.getX(packed);
                int cz = ChunkPos.getZ(packed);
                int coneScore;
                if (urgent) {
                    long chebL = Math.max(Math.abs((long) cx - (long) ux), Math.abs((long) cz - (long) uz));
                    int cheb = (int) Math.min(Integer.MAX_VALUE - 100_000, chebL);
                    coneScore = cheb <= 1 ? cheb : (cheb <= 8 ? 2 + cheb : 100_000 + cheb);
                } else {
                    coneScore = LookAhead.computeSendSortScoreWithHeading(
                            pcx, pcz, hx, hz, bias, cx, cz);
                    for (int mi = 0; mi < extraCount; mi++) {
                        int s = LookAhead.computeSendSortScoreWithHeading(
                                extraPcx[mi], extraPcz[mi], extraHx[mi], extraHz[mi], extraBias[mi], cx, cz);
                        if (s < coneScore) {
                            coneScore = s;
                        }
                    }
                }
                int score = urgent ? coneScore : (int) Math.min((long) Integer.MAX_VALUE, (long) coneScore + (long) levelPenalty);
                if (bestBucket < 0 || score < bestScore) {
                    bestScore = score;
                    bestKey = packed;
                    bestBucket = b;
                    if (score <= (urgent ? 1 : 4)) {
                        break;
                    }
                }
            }

            if (bestScore > (urgent ? 1 : 4) && splitHeadTail && totalScanned < MAX_TOTAL_SCAN) {
                int tailLimit = Math.min(MAX_HALF_BUCKET_SCAN, bucketQuota - bucketScanned);
                int tailScanned = 0;
                LongBidirectionalIterator tailIt = map.keySet().iterator(map.lastLongKey());
                while (tailIt.hasPrevious() && tailScanned < tailLimit && totalScanned < MAX_TOTAL_SCAN) {
                    long packed = tailIt.previousLong();
                    tailScanned++;
                    totalScanned++;
                    int cx = ChunkPos.getX(packed);
                    int cz = ChunkPos.getZ(packed);
                    int coneScore;
                    if (urgent) {
                        long chebL = Math.max(Math.abs((long) cx - (long) ux), Math.abs((long) cz - (long) uz));
                        int cheb = (int) Math.min(Integer.MAX_VALUE - 100_000, chebL);
                        coneScore = cheb <= 1 ? cheb : (cheb <= 8 ? 2 + cheb : 100_000 + cheb);
                    } else {
                        coneScore = LookAhead.computeSendSortScoreWithHeading(
                                pcx, pcz, hx, hz, bias, cx, cz);
                        for (int mi = 0; mi < extraCount; mi++) {
                            int s = LookAhead.computeSendSortScoreWithHeading(
                                    extraPcx[mi], extraPcz[mi], extraHx[mi], extraHz[mi], extraBias[mi], cx, cz);
                            if (s < coneScore) {
                                coneScore = s;
                            }
                        }
                    }
                    int score = urgent ? coneScore : (int) Math.min((long) Integer.MAX_VALUE, (long) coneScore + (long) levelPenalty);
                    if (bestBucket < 0 || score < bestScore) {
                        bestScore = score;
                        bestKey = packed;
                        bestBucket = b;
                        if (score <= (urgent ? 1 : 4)) {
                            break;
                        }
                    }
                }
            }
            if (bestScore <= (urgent ? 1 : 4)) {
                break;
            }
        }

        if (bestBucket < 0) {
            return original.call();
        }
        List<Runnable> tasks = this.queuesPerPriority.get(bestBucket).remove(bestKey);
        if (tasks == null) {
            return original.call();
        }
        while (this.hasWork() && this.queuesPerPriority.get(this.topPriorityQueueIndex).isEmpty()) {
            this.topPriorityQueueIndex++;
        }
        return new ChunkTaskPriorityQueue.TasksForChunk(bestKey, tasks);
    }
}
