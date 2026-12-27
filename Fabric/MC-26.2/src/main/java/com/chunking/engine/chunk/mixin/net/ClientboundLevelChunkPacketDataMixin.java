package com.chunking.engine.chunk.mixin.net;

import com.chunking.engine.chunk.access.net.LocalChunkPacketAccess;
import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.chunk.net.LocalChunkTransfer;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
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

// Single-pass chunk packet serialization using a ThreadLocal scratch buffer, direct EnumMap heightmap
// extraction, and shared empty block-entity lists.
@Mixin(ClientboundLevelChunkPacketData.class)
public abstract class ClientboundLevelChunkPacketDataMixin implements LocalChunkPacketAccess {
    @Unique
    private static final Strategy<BlockState> CHUNKING$BLOCK_STATE_STRATEGY =
            Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);

    // Non-static @Unique fields must have no inline initializers (JEP 513 / Mixin 0.8.7).
    @Unique
    private volatile LevelChunkSection[] chunking$localSections;

    @Unique
    private volatile boolean chunking$bufferMaterialized;

    @Unique
    private boolean chunking$localPacket;

    @Override
    public LevelChunkSection[] chunking$localSections() {
        return this.chunking$localSections;
    }

    @Override
    public void chunking$clearLocalSections() {
        this.chunking$localSections = null;
    }

    @Override
    public boolean chunking$isLocalPacket() {
        return this.chunking$localPacket;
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
        if (LocalChunkTransfer.isBuildingLocal()) {
            LevelChunkSection[] src = chunk.getSections();
            LevelChunkSection[] copy = new LevelChunkSection[src.length];
            for (int i = 0; i < src.length; i++) {
                copy[i] = src[i].copy();
            }
            this.chunking$localSections = copy;
            this.chunking$localPacket = true;
            this.chunking$bufferMaterialized = false;
            CHUNKING$STASHED_BYTES.set(LocalChunkTransfer.EMPTY_BUFFER);
            return 0;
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

    @Inject(method = "write(Lnet/minecraft/network/RegistryFriendlyByteBuf;)V", at = @At("HEAD"))
    private void chunking$materializeLocalBufferOnWrite(RegistryFriendlyByteBuf outBuf, CallbackInfo ci) {
        if (!this.chunking$bufferMaterialized && this.chunking$localSections != null) {
            this.chunking$materializeLocalBuffer();
        }
    }

    @Inject(method = "getReadBuffer", at = @At("HEAD"))
    private void chunking$materializeLocalBufferOnRead(CallbackInfoReturnable<FriendlyByteBuf> cir) {
        if (!this.chunking$bufferMaterialized
                && this.buffer.length == 0
                && this.chunking$localSections != null
                && !LocalChunkTransfer.isSkipSectionRead()) {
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
