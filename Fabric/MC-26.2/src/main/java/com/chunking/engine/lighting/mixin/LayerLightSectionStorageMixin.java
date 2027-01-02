package com.chunking.engine.lighting.mixin;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.lighting.mixin.accessor.DataLayerStorageMapAccessor;
import com.chunking.engine.lighting.mixin.accessor.SkyDataLayerStorageMapAccessor;
import com.chunking.engine.lighting.access.DataLayerCowAccess;
import com.chunking.engine.lighting.access.LightUpdatingAccess;
import com.chunking.engine.lighting.access.LightVisibleLockAccess;
import com.chunking.engine.lighting.LightMaps;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import net.minecraft.world.level.lighting.LightEngine;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.locks.StampedLock;

// incremental swapSectionMap + StampedLock reads
@Mixin(LayerLightSectionStorage.class)
public abstract class LayerLightSectionStorageMixin<M extends DataLayerStorageMap<M>>
        implements LightVisibleLockAccess, LightUpdatingAccess {

    @Shadow
    @Final
    private LightLayer layer;

    @Shadow
    @Final
    protected LightChunkGetter chunkSource;

    @Shadow
    protected volatile M visibleSectionData;

    @Shadow
    @Final
    protected M updatingSectionData;

    @Shadow
    @Final
    protected LongSet changedSections;

    @Shadow
    @Final
    protected LongSet sectionsAffectedByLightUpdates;

    @Shadow
    @Final
    protected Long2ObjectMap<DataLayer> queuedSections;

    @Shadow
    @Final
    private LongSet columnsToRetainQueuedDataFor;

    @Shadow
    @Final
    private LongSet toRemove;

    @Shadow
    protected volatile boolean hasInconsistencies;

    @Shadow
    protected abstract DataLayer getDataLayer(M map, long sectionPos);

    @Shadow
    protected abstract void onNodeRemoved(long sectionPos);

    @Unique
    private volatile int chunking$queuedSize;

    @Unique
    private StampedLock chunking$visibleLock;

    @Unique
    private volatile LightMaps.ObjTable chunking$visObjTable;

    @Unique
    private volatile LightMaps.IntTable chunking$visTopTable;

    @Unique
    private volatile int chunking$visLowestY;

    @Unique
    private long chunking$lastWrittenSecPos;

    @Unique
    private DataLayer chunking$lastWrittenLayer;

    @Unique
    private long chunking$lastReadSecPos;

    @Unique
    private DataLayer chunking$lastReadLayer;

    @Unique
    private LongOpenHashSet chunking$dirtySkyCols;

    @Unique
    private Long2ObjectOpenHashMap<DataLayer> chunking$rawQueuedSections;

    @Unique
    private LongOpenHashSet chunking$queuedPendingCheck;

    @WrapOperation(
            method = "<init>",
            at = @At(
                    value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectMaps;synchronize(Lit/unimi/dsi/fastutil/longs/Long2ObjectMap;)Lit/unimi/dsi/fastutil/longs/Long2ObjectMap;"
            )
    )
    @SuppressWarnings("unchecked")
    private Long2ObjectMap<DataLayer> chunking$captureRawQueuedMap(
            Long2ObjectMap<DataLayer> raw,
            Operation<Long2ObjectMap<DataLayer>> original
    ) {
        if (raw instanceof Long2ObjectOpenHashMap<DataLayer> open) {
            this.chunking$rawQueuedSections = open;
        }
        return original.call(raw);
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void chunking$initOptimisticTables(CallbackInfo ci) {
        this.chunking$visibleLock = new StampedLock();
        this.chunking$visObjTable = new LightMaps.ObjTable(ModConfig.isClientEnvironment() ? 16384 : 4096);
        this.chunking$visLowestY = Integer.MAX_VALUE;
        this.chunking$lastWrittenSecPos = Long.MAX_VALUE;
        this.chunking$lastReadSecPos = Long.MAX_VALUE;
        this.chunking$queuedPendingCheck = new LongOpenHashSet(256);
        if ((Object) this.visibleSectionData instanceof SkyDataLayerStorageMapAccessor visSky) {
            int lowestY = visSky.chunking$getCurrentLowestY();
            this.chunking$visLowestY = lowestY;
            this.chunking$visTopTable = new LightMaps.IntTable(512, lowestY);
        }
    }

    @Inject(method = "getDataLayerData(J)Lnet/minecraft/world/level/chunk/DataLayer;", at = @At("HEAD"), cancellable = true)
    private void chunking$fastEmptyQueuedDataLayer(long sectionPos, CallbackInfoReturnable<DataLayer> cir) {
        if (this.chunking$queuedSize == 0) {
            cir.setReturnValue(this.getDataLayer(sectionPos, false));
        }
    }

    @Inject(
            method = "getDataLayer(Lnet/minecraft/world/level/lighting/DataLayerStorageMap;J)Lnet/minecraft/world/level/chunk/DataLayer;",
            at = @At("HEAD"),
            cancellable = true
    )
    private void chunking$readVisibleLayerSafely(M map, long sectionPos, CallbackInfoReturnable<DataLayer> cir) {
        if (map != this.visibleSectionData) {
            return;
        }
        long stamp = this.chunking$visibleLock.tryOptimisticRead();
        if (stamp != 0L) {
            LightMaps.ObjTable tbl = this.chunking$visObjTable;
            DataLayer dl = tbl != null ? tbl.getOptimistic(sectionPos) : null;
            if (this.chunking$visibleLock.validate(stamp)) {
                cir.setReturnValue(dl);
                return;
            }
        }
        long rs = this.chunking$visibleLock.readLock();
        DataLayer dl;
        try {
            LightMaps.ObjTable tbl = this.chunking$visObjTable;
            dl = tbl != null ? tbl.getOptimistic(sectionPos) : null;
        } finally {
            this.chunking$visibleLock.unlockRead(rs);
        }
        cir.setReturnValue(dl);
    }

    @Override
    public StampedLock chunking$visibleLock() {
        return this.chunking$visibleLock;
    }

    @Override
    public LightMaps.ObjTable chunking$getVisObjTable() {
        return this.chunking$visObjTable;
    }

    @Override
    public LightMaps.IntTable chunking$getVisTopTable() {
        return this.chunking$visTopTable;
    }

    @Override
    public int chunking$getVisLowestY() {
        return this.chunking$visLowestY;
    }

    @Override
    public void chunking$recordDirtySkyColumn(long colZeroNode) {
        LongOpenHashSet cols = this.chunking$dirtySkyCols;
        if (cols == null) {
            cols = new LongOpenHashSet(32);
            this.chunking$dirtySkyCols = cols;
        }
        cols.add(colZeroNode);
    }

    /**
     * @author Chunking
     * @reason Direct lock-free updatingSectionData lookup.
     */
    @Overwrite
    protected boolean storingLightForSection(long sectionPos) {
        return this.updatingSectionData.getLayer(sectionPos) != null;
    }

    @Override
    public DataLayer chunking$getUpdatingLayer(long secPos) {
        if (secPos == this.chunking$lastWrittenSecPos && this.chunking$lastWrittenLayer != null) {
            return this.chunking$lastWrittenLayer;
        }
        if (secPos == this.chunking$lastReadSecPos) {
            return this.chunking$lastReadLayer;
        }
        DataLayer dl = this.updatingSectionData.getLayer(secPos);
        this.chunking$lastReadSecPos = secPos;
        this.chunking$lastReadLayer = dl;
        return dl;
    }

    @Override
    public DataLayer chunking$getOrCopyWritableLayer(long secPos) {
        if (secPos == this.chunking$lastWrittenSecPos && this.chunking$lastWrittenLayer != null
                && !((Object) this.chunking$lastWrittenLayer instanceof DataLayerCowAccess cow && cow.chunking$isCowShared())) {
            return this.chunking$lastWrittenLayer;
        }
        DataLayer dataLayer;
        if (this.changedSections.add(secPos)) {
            dataLayer = this.updatingSectionData.copyDataLayer(secPos);
        } else {
            dataLayer = this.updatingSectionData.getLayer(secPos);
            if ((Object) dataLayer instanceof DataLayerCowAccess cow && cow.chunking$isCowShared()) {
                dataLayer = this.updatingSectionData.copyDataLayer(secPos);
            }
        }
        this.chunking$lastWrittenSecPos = secPos;
        this.chunking$lastWrittenLayer = dataLayer;
        this.chunking$lastReadSecPos = secPos;
        this.chunking$lastReadLayer = dataLayer;
        this.sectionsAffectedByLightUpdates.add(secPos);
        return dataLayer;
    }

    @Override
    public int chunking$getStoredLevelFast(long blockPos) {
        long secPos = SectionPos.blockToSection(blockPos);
        DataLayer dl = chunking$getUpdatingLayer(secPos);
        if (dl == null) {
            return 0;
        }
        return dl.get(
                SectionPos.sectionRelative(BlockPos.getX(blockPos)),
                SectionPos.sectionRelative(BlockPos.getY(blockPos)),
                SectionPos.sectionRelative(BlockPos.getZ(blockPos))
        );
    }

    @Override
    public void chunking$setStoredLevelFast(long blockPos, int level) {
        this.setStoredLevel(blockPos, level);
    }

    @Override
    public int chunking$getUpdatingTopSectionY(long zeroNode) {
        return (Object) this.updatingSectionData instanceof SkyDataLayerStorageMapAccessor sky
                ? sky.chunking$getTopSections().get(zeroNode)
                : 0;
    }

    @Override
    public int chunking$getUpdatingBottomSectionY() {
        return (Object) this.updatingSectionData instanceof SkyDataLayerStorageMapAccessor sky
                ? sky.chunking$getCurrentLowestY()
                : 0;
    }

    @Override
    public void chunking$markBorderAffected(int bx, int by, int bz) {
        chunking$markNeighborBorders(bx, by, bz);
    }

    @Unique
    private void chunking$markNeighborBorders(int bx, int by, int bz) {
        int lx = bx & 15;
        int ly = by & 15;
        int lz = bz & 15;
        int ox = lx == 0 ? -1 : (lx == 15 ? 1 : 0);
        int oy = ly == 0 ? -1 : (ly == 15 ? 1 : 0);
        int oz = lz == 0 ? -1 : (lz == 15 ? 1 : 0);
        int sx = bx >> 4;
        int sy = by >> 4;
        int sz = bz >> 4;
        LongSet affected = this.sectionsAffectedByLightUpdates;
        if (oy == 0 && oz == 0) {
            if (ox != 0) {
                affected.add(SectionPos.asLong(sx + ox, sy, sz));
            }
            return;
        }
        if (ox == 0 && oz == 0) {
            if (oy != 0) {
                affected.add(SectionPos.asLong(sx, sy + oy, sz));
            }
            return;
        }
        if (ox == 0 && oy == 0) {
            if (oz != 0) {
                affected.add(SectionPos.asLong(sx, sy, sz + oz));
            }
            return;
        }
        int minSx = ox < 0 ? sx - 1 : sx;
        int maxSx = ox > 0 ? sx + 1 : sx;
        int minSy = oy < 0 ? sy - 1 : sy;
        int maxSy = oy > 0 ? sy + 1 : sy;
        int minSz = oz < 0 ? sz - 1 : sz;
        int maxSz = oz > 0 ? sz + 1 : sz;
        for (int x = minSx; x <= maxSx; x++) {
            for (int y = minSy; y <= maxSy; y++) {
                for (int z = minSz; z <= maxSz; z++) {
                    affected.add(SectionPos.asLong(x, y, z));
                }
            }
        }
    }

    /**
     * @author Chunking
     * @reason Lock-free updating reads and optimistic visible reads.
     */
    @Overwrite
    protected DataLayer getDataLayer(long sectionPos, boolean cached) {
        if (cached) {
            return chunking$getUpdatingLayer(sectionPos);
        }
        StampedLock sl = this.chunking$visibleLock;
        long stamp = sl.tryOptimisticRead();
        DataLayer dl = stamp != 0L ? this.chunking$visObjTable.getOptimistic(sectionPos) : null;
        if (!sl.validate(stamp)) {
            long rs = sl.readLock();
            try {
                dl = this.chunking$visObjTable.getOptimistic(sectionPos);
            } finally {
                sl.unlockRead(rs);
            }
        }
        return dl;
    }

    /**
     * @author Chunking
     * @reason Last-written layer cache and inline border notify.
     */
    @Overwrite
    protected void setStoredLevel(long blockPos, int level) {
        long secPos = SectionPos.blockToSection(blockPos);
        int bx = BlockPos.getX(blockPos);
        int by = BlockPos.getY(blockPos);
        int bz = BlockPos.getZ(blockPos);
        int lx = SectionPos.sectionRelative(bx);
        int ly = SectionPos.sectionRelative(by);
        int lz = SectionPos.sectionRelative(bz);
        boolean interior = lx > 0 && lx < 15 && ly > 0 && ly < 15 && lz > 0 && lz < 15;

        DataLayer dataLayer;
        if (secPos == this.chunking$lastWrittenSecPos && this.chunking$lastWrittenLayer != null
                && !((Object) this.chunking$lastWrittenLayer instanceof DataLayerCowAccess cow && cow.chunking$isCowShared())) {
            dataLayer = this.chunking$lastWrittenLayer;
            dataLayer.set(lx, ly, lz, level);
            if (interior) {
                return;
            }
        } else {
            if (this.changedSections.add(secPos)) {
                dataLayer = this.updatingSectionData.copyDataLayer(secPos);
            } else {
                dataLayer = this.updatingSectionData.getLayer(secPos);
                if ((Object) dataLayer instanceof DataLayerCowAccess cow && cow.chunking$isCowShared()) {
                    dataLayer = this.updatingSectionData.copyDataLayer(secPos);
                }
            }
            this.chunking$lastWrittenSecPos = secPos;
            this.chunking$lastWrittenLayer = dataLayer;
            this.chunking$lastReadSecPos = secPos;
            this.chunking$lastReadLayer = dataLayer;
            dataLayer.set(lx, ly, lz, level);
            this.sectionsAffectedByLightUpdates.add(secPos);
            if (interior) {
                return;
            }
        }

        chunking$markNeighborBorders(bx, by, bz);
    }

    /**
     * @author Chunking
     * @reason Track dirty queued sections instead of full map scans.
     */
    @Overwrite
    protected void queueSectionData(long sectionPos, DataLayer data) {
        Long2ObjectOpenHashMap<DataLayer> raw = this.chunking$rawQueuedSections;
        if (raw != null) {
            synchronized (this.queuedSections) {
                if (data != null) {
                    raw.put(sectionPos, data);
                    this.chunking$queuedPendingCheck.add(sectionPos);
                    this.hasInconsistencies = true;
                } else {
                    raw.remove(sectionPos);
                    this.chunking$queuedPendingCheck.remove(sectionPos);
                }
                this.chunking$queuedSize = raw.size();
            }
            return;
        }
        if (data != null) {
            this.queuedSections.put(sectionPos, data);
            this.hasInconsistencies = true;
        } else {
            this.queuedSections.remove(sectionPos);
        }
        this.chunking$queuedSize = this.queuedSections.size();
    }

    @Unique
    private void chunking$clearSectionCaches() {
        this.chunking$lastWrittenSecPos = Long.MAX_VALUE;
        this.chunking$lastWrittenLayer = null;
        this.chunking$lastReadSecPos = Long.MAX_VALUE;
        this.chunking$lastReadLayer = null;
    }

    @Inject(method = "getDataLayerToWrite", at = @At("RETURN"))
    private void chunking$invalidateReadCacheOnWriteCopy(long sectionPos, CallbackInfoReturnable<DataLayer> cir) {
        chunking$clearSectionCaches();
    }

    @Inject(method = "initializeSection", at = @At("TAIL"))
    private void chunking$trackInitializedQueuedSection(long sectionPos, CallbackInfo ci) {
        chunking$clearSectionCaches();
        Long2ObjectOpenHashMap<DataLayer> raw = this.chunking$rawQueuedSections;
        if (raw != null) {
            synchronized (this.queuedSections) {
                if (!raw.isEmpty() && raw.containsKey(sectionPos)) {
                    this.chunking$queuedPendingCheck.add(sectionPos);
                    this.hasInconsistencies = true;
                }
            }
        }
    }

    /**
     * @author Chunking
     * @reason Scan only changed sections instead of all queued ones.
     */
    @Overwrite
    protected void markNewInconsistencies(LightEngine<M, ?> lightEngine) {
        if (!this.hasInconsistencies) {
            return;
        }
        chunking$clearSectionCaches();
        this.hasInconsistencies = false;
        if (!this.toRemove.isEmpty()) {
            Long2ObjectOpenHashMap<DataLayer> rawRem = this.chunking$rawQueuedSections;
            synchronized (this.queuedSections) {
                LongIterator toRemIt = this.toRemove.iterator();
                while (toRemIt.hasNext()) {
                    long pos = toRemIt.nextLong();
                    DataLayer queued = rawRem != null ? rawRem.remove(pos) : this.queuedSections.remove(pos);
                    DataLayer existing = this.updatingSectionData.removeLayer(pos);
                    if (this.columnsToRetainQueuedDataFor.contains(SectionPos.getZeroNode(pos))) {
                        if (queued != null) {
                            if (rawRem != null) {
                                rawRem.put(pos, queued);
                            } else {
                                this.queuedSections.put(pos, queued);
                            }
                            this.chunking$queuedPendingCheck.add(pos);
                        } else if (existing != null) {
                            if (rawRem != null) {
                                rawRem.put(pos, existing);
                            } else {
                                this.queuedSections.put(pos, existing);
                            }
                            this.chunking$queuedPendingCheck.add(pos);
                        }
                    }
                }
                this.chunking$queuedSize = rawRem != null ? rawRem.size() : this.queuedSections.size();
            }
            this.updatingSectionData.clearCache();
            LongIterator remIt2 = this.toRemove.iterator();
            while (remIt2.hasNext()) {
                long pos = remIt2.nextLong();
                this.onNodeRemoved(pos);
                this.changedSections.add(pos);
            }
            this.toRemove.clear();
        }

        Long2ObjectOpenHashMap<DataLayer> raw = this.chunking$rawQueuedSections;
        if (raw != null) {
            synchronized (this.queuedSections) {
                if (!this.chunking$queuedPendingCheck.isEmpty()) {
                    LongIterator pendingIt = this.chunking$queuedPendingCheck.iterator();
                    while (pendingIt.hasNext()) {
                        long pos = pendingIt.nextLong();
                        if (this.updatingSectionData.getLayer(pos) == null) {
                            continue;
                        }
                        DataLayer dl = raw.remove(pos);
                        if (dl != null && this.updatingSectionData.getLayer(pos) != dl) {
                            this.updatingSectionData.setLayer(pos, dl);
                            this.changedSections.add(pos);
                        }
                    }
                    this.chunking$queuedPendingCheck.clear();
                }
                this.chunking$queuedSize = raw.size();
            }
        } else {
            ObjectIterator<Long2ObjectMap.Entry<DataLayer>> it = Long2ObjectMaps.fastIterator(this.queuedSections);
            while (it.hasNext()) {
                Long2ObjectMap.Entry<DataLayer> entry = it.next();
                long pos = entry.getLongKey();
                if (!this.storingLightForSection(pos)) {
                    continue;
                }
                DataLayer dl = entry.getValue();
                if (this.updatingSectionData.getLayer(pos) != dl) {
                    this.updatingSectionData.setLayer(pos, dl);
                    this.changedSections.add(pos);
                }
                it.remove();
            }
            this.chunking$queuedSize = this.queuedSections.size();
        }
        this.updatingSectionData.clearCache();
        chunking$clearSectionCaches();
    }

    /**
     * @author Chunking
     * @reason Patch only changed sections onto visible maps instead of cloning.
     */
    @Overwrite
    protected void swapSectionMap() {
        chunking$clearSectionCaches();

        boolean hasChangedSections = !this.changedSections.isEmpty();
        LongOpenHashSet dirtyCols = this.chunking$dirtySkyCols;
        boolean hasDirtyCols = dirtyCols != null && !dirtyCols.isEmpty();

        if (hasChangedSections || hasDirtyCols) {
            long ws = this.chunking$visibleLock.writeLock();
            try {
                M upd = this.updatingSectionData;
                M vis = this.visibleSectionData;
                Long2ObjectOpenHashMap<DataLayer> updMap = ((DataLayerStorageMapAccessor) (Object) upd).chunking$getMap();
                Long2ObjectOpenHashMap<DataLayer> visMap = ((DataLayerStorageMapAccessor) (Object) vis).chunking$getMap();
                LightMaps.ObjTable visObj = this.chunking$visObjTable;

                boolean isSky = (Object) vis instanceof SkyDataLayerStorageMapAccessor;
                SkyDataLayerStorageMapAccessor visSky = isSky ? (SkyDataLayerStorageMapAccessor) (Object) vis : null;
                SkyDataLayerStorageMapAccessor updSky = isSky ? (SkyDataLayerStorageMapAccessor) (Object) upd : null;
                Long2IntOpenHashMap updTop = isSky ? updSky.chunking$getTopSections() : null;
                Long2IntOpenHashMap visTop = isSky ? visSky.chunking$getTopSections() : null;
                LightMaps.IntTable visTopTbl = isSky ? this.chunking$visTopTable : null;

                if (isSky) {
                    int lowestY = updSky.chunking$getCurrentLowestY();
                    visSky.chunking$setCurrentLowestY(lowestY);
                    visTop.defaultReturnValue(lowestY);
                    this.chunking$visLowestY = lowestY;
                    visTopTbl.setDefaultReturnValue(lowestY);
                }

                if (hasChangedSections) {
                    LongIterator it = this.changedSections.iterator();
                    while (it.hasNext()) {
                        long pos = it.nextLong();
                        DataLayer dl = updMap.get(pos);
                        if (dl != null) {
                            visMap.put(pos, dl);
                            visObj = visObj.put(pos, dl);
                        } else {
                            visMap.remove(pos);
                            visObj.remove(pos);
                        }
                    }
                    this.changedSections.clear();
                    vis.clearCache();
                }

                if (isSky && hasDirtyCols) {
                    LongIterator colIt = dirtyCols.iterator();
                    while (colIt.hasNext()) {
                        long col = colIt.nextLong();
                        if (updTop.containsKey(col)) {
                            int topVal = updTop.get(col);
                            visTop.put(col, topVal);
                            visTopTbl = visTopTbl.put(col, topVal);
                        } else {
                            visTop.remove(col);
                            visTopTbl.remove(col);
                        }
                    }
                    dirtyCols.clear();
                } else if (hasDirtyCols) {
                    dirtyCols.clear();
                }

                this.chunking$visObjTable = visObj;
                if (isSky) {
                    this.chunking$visTopTable = visTopTbl;
                }
            } finally {
                this.chunking$visibleLock.unlockWrite(ws);
            }
        }

        if (!this.sectionsAffectedByLightUpdates.isEmpty()) {
            LongIterator affectedIt = this.sectionsAffectedByLightUpdates.iterator();
            while (affectedIt.hasNext()) {
                long sectionPos = affectedIt.nextLong();
                this.chunkSource.onLightUpdate(this.layer, SectionPos.of(sectionPos));
            }
            this.sectionsAffectedByLightUpdates.clear();
        }
    }
}
