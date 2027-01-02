package com.chunking.engine.io.mixin;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.io.EncodedCache;
import com.chunking.engine.io.mixin.accessor.RegionFileAccessor;
import com.chunking.engine.io.access.RawFrameReadAccess;
import com.chunking.engine.io.access.RegionStorageAccess;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.StreamTagVisitor;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

// keeps sync-writes flag + raw frame read/write paths
@Mixin(RegionFileStorage.class)
public abstract class RegionFileStorageMixin implements RegionStorageAccess, RawFrameReadAccess {
    @Shadow
    @Final
    private Path folder;

    @Shadow
    @Final
    @Mutable
    private boolean sync;

    @Shadow
    public abstract void write(ChunkPos pos, CompoundTag nbt) throws IOException;

    @Shadow
    private RegionFile getRegionFile(ChunkPos pos, boolean existingOnly) throws IOException {
        throw new AssertionError();
    }

    @Shadow
    private RegionFile getOrCreateRegionFile(ChunkPos pos) throws IOException {
        throw new AssertionError();
    }

    @Unique
    private final ConcurrentHashMap<Long, Boolean> chunking$regionPreExisted = new ConcurrentHashMap<>(64);

    @Unique
    private final ConcurrentHashMap<Long, Boolean> chunking$regionOnDisk = new ConcurrentHashMap<>(64);

    @Unique
    private volatile boolean chunking$dirScanned;

    @Unique
    private volatile int chunking$maxRegionCacheSize;

    @Unique
    private static long chunking$parseRegionFileName(String name) {
        if (!name.startsWith("r.") || !name.endsWith(".mca")) {
            return Long.MIN_VALUE;
        }
        int dot1 = name.indexOf('.', 2);
        if (dot1 < 0) {
            return Long.MIN_VALUE;
        }
        int dot2 = name.indexOf('.', dot1 + 1);
        if (dot2 != name.length() - 4) {
            return Long.MIN_VALUE;
        }
        try {
            int rx = Integer.parseInt(name.substring(2, dot1));
            int rz = Integer.parseInt(name.substring(dot1 + 1, dot2));
            return ChunkPos.pack(rx, rz);
        } catch (NumberFormatException ignored) {
            return Long.MIN_VALUE;
        }
    }

    @Unique
    private void chunking$preScanFolderOnce() {
        Path dir = this.folder;
        if (dir == null || !Files.isDirectory(dir)) {
            this.chunking$dirScanned = true;
            if (dir != null) {
                EncodedCache.FOLDER_HAS_MCC.putIfAbsent(dir, Boolean.FALSE);
            }
            return;
        }
        boolean foundMcc = false;
        try (Stream<Path> stream = Files.list(dir)) {
            var it = stream.iterator();
            while (it.hasNext()) {
                Path p = it.next();
                Path fileName = p.getFileName();
                if (fileName == null) {
                    continue;
                }
                String name = fileName.toString();
                if (name.endsWith(".mca")) {
                    long key = chunking$parseRegionFileName(name);
                    if (key != Long.MIN_VALUE) {
                        Long boxed = Long.valueOf(key);
                        this.chunking$regionPreExisted.put(boxed, Boolean.TRUE);
                        this.chunking$regionOnDisk.put(boxed, Boolean.TRUE);
                    }
                } else if (!foundMcc && name.endsWith(".mcc")) {
                    foundMcc = true;
                }
            }
            EncodedCache.FOLDER_HAS_MCC.put(dir, Boolean.valueOf(foundMcc));
            this.chunking$dirScanned = true;
        } catch (Throwable ignored) {
            this.chunking$dirScanned = false;
        }
    }

    @Unique
    private boolean chunking$checkRegionPreExisted(int rx, int rz) {
        ConcurrentHashMap<Long, Boolean> map = this.chunking$regionPreExisted;
        Long key = Long.valueOf(ChunkPos.pack(rx, rz));
        Boolean cached = map.get(key);
        if (cached != null) {
            return cached.booleanValue();
        }
        if (this.chunking$dirScanned) {
            return false;
        }
        Path dir = this.folder;
        boolean exists = dir != null && Files.exists(dir.resolve("r." + rx + "." + rz + ".mca"));
        Boolean prev = map.putIfAbsent(key, Boolean.valueOf(exists));
        boolean finalExists = prev != null ? prev.booleanValue() : exists;
        this.chunking$regionOnDisk.putIfAbsent(key, Boolean.valueOf(finalExists));
        return finalExists;
    }

    @Unique
    private boolean chunking$isRegionOpenOrOnDisk(int rx, int rz) {
        Long key = Long.valueOf(ChunkPos.pack(rx, rz));
        Boolean cached = this.chunking$regionOnDisk.get(key);
        if (cached != null) {
            return cached.booleanValue();
        }
        if (this.chunking$dirScanned) {
            return false;
        }
        return chunking$checkRegionPreExisted(rx, rz);
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void chunking$disableSyncDiskWritesByDefault(CallbackInfo ci) {
        if (ModConfig.FAST_ASYNC_SAVING
                && !Boolean.getBoolean("chunking.sync_disk_writes")) {
            this.sync = false;
        }
        chunking$preScanFolderOnce();
    }

    @ModifyConstant(method = "cache", constant = @Constant(intValue = 256))
    private int chunking$capRegionCacheSize(int original) {
        int cap = this.chunking$maxRegionCacheSize;
        return cap > 0 ? cap : original;
    }

    @WrapOperation(
            method = "cache",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/storage/RegionFile;close()V"
            )
    )
    private void chunking$markLruEvictionClose(RegionFile rf, Operation<Void> original) {
        EncodedCache.LRU_EVICTING.set(Boolean.TRUE);
        try {
            original.call(rf);
        } finally {
            EncodedCache.LRU_EVICTING.remove();
        }
    }

    @Override
    public void chunking$setMaxRegionCacheSize(int maxSize) {
        this.chunking$maxRegionCacheSize = maxSize;
    }

    @Inject(method = "getRegionFile", at = @At("HEAD"))
    private void chunking$recordRegionExistenceBeforeOpen(ChunkPos pos, boolean existingOnly, CallbackInfoReturnable<RegionFile> cir) {
        chunking$checkRegionPreExisted(pos.getRegionX(), pos.getRegionZ());
    }

    @Inject(method = "read", at = @At("HEAD"), cancellable = true)
    private void chunking$skipReadIfNoRegionFile(ChunkPos pos, CallbackInfoReturnable<CompoundTag> cir) {
        if (!chunking$isRegionOpenOrOnDisk(pos.getRegionX(), pos.getRegionZ())) {
            cir.setReturnValue(null);
        }
    }

    @Inject(method = "scanChunk", at = @At("HEAD"), cancellable = true)
    private void chunking$skipScanIfNoRegionFile(ChunkPos pos, StreamTagVisitor visitor, CallbackInfo ci) {
        if (!chunking$isRegionOpenOrOnDisk(pos.getRegionX(), pos.getRegionZ())) {
            ci.cancel();
        }
    }

    @Inject(method = "write", at = @At("HEAD"), cancellable = true)
    private void chunking$fastWritePreEncoded(ChunkPos pos, CompoundTag nbt, CallbackInfo ci) throws IOException {
        if (nbt == null) {
            if (!chunking$isRegionOpenOrOnDisk(pos.getRegionX(), pos.getRegionZ())) {
                ci.cancel();
            }
            return;
        }
        if (SharedConstants.DEBUG_DONT_SAVE_WORLD) {
            return;
        }
        Long regionKey = Long.valueOf(ChunkPos.pack(pos.getRegionX(), pos.getRegionZ()));
        ConcurrentHashMap<Long, Boolean> onDisk = this.chunking$regionOnDisk;
        if (onDisk.get(regionKey) != Boolean.TRUE) {
            onDisk.put(regionKey, Boolean.TRUE);
        }
        RegionFile regionFile = this.getOrCreateRegionFile(pos);
        boolean isDeflate = ((RegionFileAccessor) regionFile).chunking$getVersion() == RegionFileVersion.VERSION_DEFLATE;
        if (isDeflate && nbt.size() == 1 && nbt.contains(EncodedCache.PRE_ENCODED_KEY)) {
            byte[] preEncoded = EncodedCache.extractPreEncodedFrame(nbt);
            if (preEncoded != null) {
                ((RegionFileAccessor) regionFile).chunking$invokeWrite(pos, ByteBuffer.wrap(preEncoded));
                ci.cancel();
                return;
            }
        }
        if (nbt.contains(EncodedCache.PRE_ENCODED_KEY)) {
            CompoundTag unwrapped = EncodedCache.unwrapIfPreEncoded(nbt);
            this.write(pos, unwrapped);
            ci.cancel();
            return;
        }
        if (isDeflate) {
            byte[] encoded = EncodedCache.extractOrEncodeFrame(nbt);
            if (encoded != null) {
                ((RegionFileAccessor) regionFile).chunking$invokeWrite(pos, ByteBuffer.wrap(encoded));
                ci.cancel();
            }
        }
    }

    @Override
    public byte[] chunking$readRawDeflateFrame(ChunkPos pos) throws IOException {
        if (!chunking$isRegionOpenOrOnDisk(pos.getRegionX(), pos.getRegionZ())) {
            return RawFrameReadAccess.EMPTY_ABSENT_FRAME;
        }
        RegionFile regionFile = this.getRegionFile(pos, true);
        if (regionFile == null) {
            return RawFrameReadAccess.EMPTY_ABSENT_FRAME;
        }
        if ((Object) regionFile instanceof RawFrameReadAccess access) {
            return access.chunking$readRawDeflateFrame(pos);
        }
        return null;
    }

    @Override
    public boolean chunking$hasPreExistingRegionFile(int regionX, int regionZ) {
        return chunking$checkRegionPreExisted(regionX, regionZ);
    }

    @Override
    public boolean chunking$hasRegionFileOnDisk(int regionX, int regionZ) {
        ConcurrentHashMap<Long, Boolean> map = this.chunking$regionOnDisk;
        Long key = Long.valueOf(ChunkPos.pack(regionX, regionZ));
        Boolean cached = map.get(key);
        if (cached != null) {
            return cached.booleanValue();
        }
        return chunking$checkRegionPreExisted(regionX, regionZ);
    }
}
