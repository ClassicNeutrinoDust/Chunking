package com.chunking.engine.chunk.mixin.net;

import com.chunking.engine.chunk.access.net.LocalChunkPacketAccess;
import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.chunk.net.LocalChunkTransfer;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collector;
import java.util.stream.Stream;

// single-pass write with ThreadLocal buffer
@Mixin(ClientboundLevelChunkPacketData.class)
public abstract class ClientboundLevelChunkPacketDataMixin implements LocalChunkPacketAccess {
    @Unique
    private static final Strategy<BlockState> CHUNKING$BLOCK_STATE_STRATEGY =
            Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);

    // no inline init on @Unique (Mixin/JEP 513 quirk)
    @Unique
    private volatile LevelChunkSection[] chunking$localSections;

    @Unique
    private volatile LocalChunkTransfer.LocalSectionSnapshot chunking$localSnapshot;

    @Unique
    private volatile boolean chunking$bufferMaterialized;

    @Unique
    private boolean chunking$localPacket;

    @Override
    public LevelChunkSection[] chunking$localSections() {
        return this.chunking$localSections;
    }

    @Override
    public LocalChunkTransfer.LocalSectionSnapshot chunking$localSnapshot() {
        return this.chunking$localSnapshot;
    }

    @Override
    public byte[] chunking$rawBuffer() {
        return this.buffer;
    }

    @Override
    public void chunking$clearLocalSections() {
        this.chunking$localSections = null;
        this.chunking$localSnapshot = null;
    }

    @Override
    public boolean chunking$isLocalPacket() {
        return this.chunking$localPacket;
    }

    @Override
    public void chunking$ensureBufferMaterialized() {
        if (!this.chunking$bufferMaterialized
                && (this.chunking$localSnapshot != null || this.chunking$localSections != null)) {
            this.chunking$materializeLocalBuffer();
        }
    }
    @Unique
    private static final int CHUNKING$SCRATCH_INITIAL_CAPACITY = 32_768;

    @Unique
    private static final int CHUNKING$SCRATCH_MAX_RETAIN = 131_072;

    @Unique
    private static final ThreadLocal<FriendlyByteBuf> CHUNKING$SCRATCH_BUF =
            ThreadLocal.withInitial(() -> new FriendlyByteBuf(Unpooled.buffer(CHUNKING$SCRATCH_INITIAL_CAPACITY)));

    @Unique
    private static final ThreadLocal<byte[]> CHUNKING$STASHED_BYTES = new ThreadLocal<>();

    @Shadow
    @Final
    @Mutable
    private byte[] buffer;

    @Shadow
    @Final
    @Mutable
    private List<?> blockEntitiesData;

    @WrapOperation(
            method = "<init>(Lnet/minecraft/world/level/chunk/LevelChunk;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/stream/Stream;collect(Ljava/util/stream/Collector;)Ljava/lang/Object;"
            )
    )
    private Object chunking$buildHeightmapsEnumMap(
            Stream<?> stream,
            Collector<?, ?, ?> collector,
            Operation<Object> original,
            @Local(argsOnly = true) LevelChunk chunk
    ) {
        if (!ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            return original.call(stream, collector);
        }
        Collection<Map.Entry<Heightmap.Types, Heightmap>> entries = chunk.getHeightmaps();
        EnumMap<Heightmap.Types, long[]> map = new EnumMap<>(Heightmap.Types.class);
        for (Map.Entry<Heightmap.Types, Heightmap> entry : entries) {
            Heightmap.Types type = entry.getKey();
            if (type.sendToClient()) {
                map.put(type, entry.getValue().getRawData().clone());
            }
        }
        return map;
    }

    @WrapOperation(
            method = "<init>(Lnet/minecraft/world/level/chunk/LevelChunk;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;calculateChunkSize(Lnet/minecraft/world/level/chunk/LevelChunk;)I"
            )
    )
    private int chunking$serializeSinglePass(LevelChunk chunk, Operation<Integer> original) {
        if (!ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            return original.call(chunk);
        }
        if (LocalChunkTransfer.isBuildingLocal()
                && !com.chunking.engine.version.McCompat.isPacketRecorderLoaded()) {
            return chunking$tryBuildLocalSnapshot(chunk);
        }
        this.chunking$bufferMaterialized = true;
        FriendlyByteBuf scratch = CHUNKING$SCRATCH_BUF.get();
        scratch.clear();
        try {
            LevelChunkSection[] sections = chunk.getSections();
            for (int i = 0; i < sections.length; i++) {
                sections[i].write(scratch);
            }
            int size = scratch.writerIndex();
            byte[] out = new byte[size];
            scratch.getBytes(0, out, 0, size);
            CHUNKING$STASHED_BYTES.set(out);
            return 0;
        } catch (Throwable t) {
            CHUNKING$STASHED_BYTES.remove();
            return original.call(chunk);
        } finally {
            if (scratch.capacity() > CHUNKING$SCRATCH_MAX_RETAIN) {
                CHUNKING$SCRATCH_BUF.remove();
                scratch.release();
            } else {
                scratch.clear();
            }
        }
    }

    @Unique
    private int chunking$tryBuildLocalSnapshot(LevelChunk chunk) {
        LevelChunkSection[] src = chunk.getSections();
        int n = src.length;
        @SuppressWarnings("unchecked")
        com.chunking.engine.chunk.access.PalettedDataAccess<BlockState>[] blockData =
                new com.chunking.engine.chunk.access.PalettedDataAccess[n];
        @SuppressWarnings("unchecked")
        com.chunking.engine.chunk.access.PalettedDataAccess<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>[] biomeData =
                new com.chunking.engine.chunk.access.PalettedDataAccess[n];
        short[] counts = new short[n * 4];
        net.minecraft.core.IdMap<BlockState> blockMap = null;
        net.minecraft.core.IdMap<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> biomeMap = null;
        boolean allSnap = true;
        for (int i = 0; i < n; i++) {
            LevelChunkSection sec = src[i];
            if (sec == null
                    || !((Object) sec.getStates() instanceof com.chunking.engine.chunk.access.PalettedContainerAccess<?> sAcc)
                    || !((Object) sec.getBiomes() instanceof com.chunking.engine.chunk.access.PalettedContainerAccess<?> bAcc)) {
                allSnap = false;
                break;
            }
            @SuppressWarnings("unchecked")
            var sPalAcc = (com.chunking.engine.chunk.access.PalettedContainerAccess<BlockState>) sAcc;
            @SuppressWarnings("unchecked")
            var bPalAcc = (com.chunking.engine.chunk.access.PalettedContainerAccess<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>) bAcc;
            if (blockMap == null && sPalAcc.chunking$strategy() != null) {
                blockMap = sPalAcc.chunking$strategy().globalMap();
            }
            if (biomeMap == null && bPalAcc.chunking$strategy() != null) {
                biomeMap = bPalAcc.chunking$strategy().globalMap();
            }
            com.chunking.engine.chunk.access.PalettedDataAccess<BlockState> sd = sPalAcc.chunking$dataAccess();
            com.chunking.engine.chunk.access.PalettedDataAccess<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> bd = bPalAcc.chunking$dataAccess();
            if (sd == null || bd == null) {
                allSnap = false;
                break;
            }
            sd.chunking$markCowShared();
            bd.chunking$markCowShared();
            blockData[i] = sd;
            biomeData[i] = bd;
            int base = i << 2;
            if (sec instanceof com.chunking.engine.chunk.access.LevelChunkSectionAccess secAcc) {
                counts[base] = secAcc.chunking$nonEmptyBlockCount();
                counts[base + 1] = secAcc.chunking$fluidCount();
                counts[base + 2] = secAcc.chunking$tickingBlockCount();
                counts[base + 3] = secAcc.chunking$tickingFluidCount();
            } else {
                allSnap = false;
                break;
            }
        }
        if (allSnap && blockMap != null && biomeMap != null) {
            LocalChunkTransfer.LocalSectionSnapshot snap =
                    new LocalChunkTransfer.LocalSectionSnapshot(blockData, biomeData, counts, blockMap, biomeMap);
            this.chunking$localSnapshot = snap;
            this.chunking$localSections = null;
            this.chunking$localPacket = true;
            this.chunking$bufferMaterialized = true;
            CHUNKING$STASHED_BYTES.set(LocalChunkTransfer.registerLocalSnapshot(snap));
            return 0;
        }
        LevelChunkSection[] copy = new LevelChunkSection[n];
        for (int i = 0; i < n; i++) {
            copy[i] = src[i].copy();
        }
        this.chunking$localSections = copy;
        this.chunking$localSnapshot = null;
        this.chunking$localPacket = true;
        this.chunking$bufferMaterialized = false;
        CHUNKING$STASHED_BYTES.set(LocalChunkTransfer.EMPTY_BUFFER);
        return 0;
    }

    @WrapOperation(
            method = "<init>(Lnet/minecraft/world/level/chunk/LevelChunk;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;extractChunkData(Lnet/minecraft/network/FriendlyByteBuf;Lnet/minecraft/world/level/chunk/LevelChunk;)V"
            )
    )
    private void chunking$applyStashedChunkData(
            FriendlyByteBuf buf,
            LevelChunk chunk,
            Operation<Void> original
    ) {
        if (!ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            original.call(buf, chunk);
            return;
        }
        byte[] stashed = CHUNKING$STASHED_BYTES.get();
        if (stashed != null) {
            CHUNKING$STASHED_BYTES.remove();
            this.buffer = stashed;
            return;
        }
        original.call(buf, chunk);
    }

    @WrapOperation(
            method = "<init>(Lnet/minecraft/world/level/chunk/LevelChunk;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/google/common/collect/Lists;newArrayList()Ljava/util/ArrayList;",
                    remap = false
            )
    )
    private ArrayList<?> chunking$sizeBlockEntityList(
            Operation<ArrayList<?>> original,
            @Local(argsOnly = true) LevelChunk chunk
    ) {
        if (!ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            return original.call();
        }
        return new ArrayList<>(Math.max(0, chunk.getBlockEntities().size()));
    }

    @Unique
    private synchronized void chunking$materializeLocalBuffer() {
        if (this.chunking$bufferMaterialized || this.buffer.length != 0) {
            return;
        }
        LocalChunkTransfer.LocalSectionSnapshot snap = this.chunking$localSnapshot;
        if (snap != null) {
            FriendlyByteBuf scratch = CHUNKING$SCRATCH_BUF.get();
            scratch.clear();
            try {
                short[] c = snap.counts;
                for (int i = 0; i < snap.length; i++) {
                    int base = i << 2;
                    scratch.writeShort(c[base]);
                    scratch.writeShort(c[base + 1]);
                    var blkS = snap.blockData[i].chunking$storage();
                    scratch.writeByte(blkS.getBits());
                    snap.blockData[i].chunking$palette().write(scratch, snap.blockMap);
                    scratch.writeFixedSizeLongArray(blkS.getRaw());
                    var bioS = snap.biomeData[i].chunking$storage();
                    scratch.writeByte(bioS.getBits());
                    snap.biomeData[i].chunking$palette().write(scratch, snap.biomeMap);
                    scratch.writeFixedSizeLongArray(bioS.getRaw());
                }
                int size = scratch.writerIndex();
                byte[] bytes = new byte[size];
                scratch.getBytes(0, bytes, 0, size);
                this.buffer = bytes;
                this.chunking$bufferMaterialized = true;
            } finally {
                if (scratch.capacity() > CHUNKING$SCRATCH_MAX_RETAIN) {
                    CHUNKING$SCRATCH_BUF.remove();
                    scratch.release();
                } else {
                    scratch.clear();
                }
            }
            return;
        }
        LevelChunkSection[] local = this.chunking$localSections;
        if (local != null) {
            FriendlyByteBuf scratch = CHUNKING$SCRATCH_BUF.get();
            scratch.clear();
            try {
                for (int i = 0; i < local.length; i++) {
                    local[i].write(scratch);
                }
                int size = scratch.writerIndex();
                byte[] bytes = new byte[size];
                scratch.getBytes(0, bytes, 0, size);
                this.buffer = bytes;
                this.chunking$bufferMaterialized = true;
            } finally {
                if (scratch.capacity() > CHUNKING$SCRATCH_MAX_RETAIN) {
                    CHUNKING$SCRATCH_BUF.remove();
                    scratch.release();
                } else {
                    scratch.clear();
                }
            }
        }
    }

    @Inject(
            method = "lambda$static$2(Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;)[B",
            at = @At("HEAD")
    )
    private static void chunking$materializeLocalBufferOnEncode(
            ClientboundLevelChunkPacketData data,
            CallbackInfoReturnable<byte[]> cir
    ) {
        if ((Object) data instanceof LocalChunkPacketAccess acc) {
            acc.chunking$ensureBufferMaterialized();
        }
    }

    @Inject(method = "getReadBuffer", at = @At("HEAD"))
    private void chunking$materializeLocalBufferOnRead(CallbackInfoReturnable<FriendlyByteBuf> cir) {
        if (LocalChunkTransfer.isSkipSectionRead() || LocalChunkTransfer.hasIncomingSections()) {
            return;
        }
        long token = LocalChunkTransfer.decodeToken(this.buffer);
        if (token != 0L) {
            LocalChunkTransfer.LocalSectionSnapshot snap = LocalChunkTransfer.peekLocalSnapshot(token);
            if (snap != null) {
                this.chunking$localSnapshot = snap;
                this.chunking$bufferMaterialized = false;
                this.buffer = LocalChunkTransfer.EMPTY_BUFFER;
                this.chunking$materializeLocalBuffer();
                return;
            }
        }
        if (!this.chunking$bufferMaterialized
                && this.buffer.length == 0
                && this.chunking$localSections != null) {
            this.chunking$materializeLocalBuffer();
        }
    }

    @Inject(method = "<init>(Lnet/minecraft/world/level/chunk/LevelChunk;)V", at = @At("TAIL"))
    private void chunking$useSharedEmptyBlockEntities(LevelChunk chunk, CallbackInfo ci) {
        CHUNKING$STASHED_BYTES.remove();
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS && this.blockEntitiesData != null && this.blockEntitiesData.isEmpty()) {
            this.blockEntitiesData = List.of();
        }
    }
}
