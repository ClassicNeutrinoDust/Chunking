package com.chunking.engine.chunk.mixin;

import com.chunking.engine.chunk.net.LocalChunkTransfer;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.function.Consumer;

// installs pre-copied sections on singleplayer
@Mixin(LevelChunk.class)
public abstract class LevelChunkPacketMixin {
    @Inject(
            method = "replaceWithPacketData",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/LevelChunk;clearAllBlockEntities()V",
                    shift = At.Shift.AFTER
            )
    )
    private void chunking$installLocalSections(CallbackInfo ci) {
        LocalChunkTransfer.LocalSectionSnapshot snap = LocalChunkTransfer.consumeIncomingSnapshot();
        if (snap != null) {
            LevelChunk self = (LevelChunk) (Object) this;
            LevelChunkSection[] dst = ((ChunkAccess) self).getSections();
            if (dst != null && dst.length == snap.length) {
                net.minecraft.core.Registry<net.minecraft.world.level.biome.Biome> clientBiomes = null;
                try {
                    clientBiomes = self.getLevel().registryAccess()
                            .lookupOrThrow(net.minecraft.core.registries.Registries.BIOME);
                } catch (Throwable ignored) {
                }
                short[] c = snap.counts;
                for (int i = 0; i < snap.length; i++) {
                    LevelChunkSection dstSec = dst[i];
                    if (dstSec instanceof com.chunking.engine.chunk.access.LevelChunkSectionAccess acc) {
                        int base = i << 2;
                        acc.chunking$installFromLocalSnapshot(
                                snap.blockData[i], snap.biomeData[i],
                                c[base], c[base + 1], c[base + 2], c[base + 3],
                                clientBiomes);
                    }
                }
                LocalChunkTransfer.setSkipSectionRead(true);
            }
            return;
        }
        LevelChunkSection[] incoming = LocalChunkTransfer.consumeIncomingSections();
        if (incoming != null) {
            LevelChunk self = (LevelChunk) (Object) this;
            LevelChunkSection[] dst = ((ChunkAccess) self).getSections();
            if (dst != null && dst.length == incoming.length) {
                net.minecraft.core.Registry<net.minecraft.world.level.biome.Biome> clientBiomes = null;
                try {
                    clientBiomes = self.getLevel().registryAccess()
                            .lookupOrThrow(net.minecraft.core.registries.Registries.BIOME);
                } catch (Throwable ignored) {
                }
                for (int i = 0; i < incoming.length; i++) {
                    LevelChunkSection dstSec = dst[i];
                    LevelChunkSection srcSec = incoming[i];
                    if (dstSec != null && srcSec != null
                            && dstSec instanceof com.chunking.engine.chunk.access.LevelChunkSectionAccess acc) {
                        acc.chunking$installFromLocal(srcSec, clientBiomes);
                    } else {
                        dst[i] = srcSec;
                    }
                }
                LocalChunkTransfer.setSkipSectionRead(true);
            }
        }
    }

    @WrapOperation(
            method = "replaceWithPacketData",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/LevelChunkSection;read(Lnet/minecraft/network/FriendlyByteBuf;)V"
            )
    )
    private void chunking$skipSectionReadIfLocal(
            LevelChunkSection section,
            FriendlyByteBuf buf,
            Operation<Void> original
    ) {
        if (LocalChunkTransfer.isSkipSectionRead()) {
            return;
        }
        original.call(section, buf);
    }

    private static final FriendlyByteBuf CHUNKING$EMPTY_READ_BUF =
            new FriendlyByteBuf(io.netty.buffer.Unpooled.EMPTY_BUFFER);

    @WrapOperation(
            method = "replaceWithPacketData",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;getReadBuffer()Lnet/minecraft/network/FriendlyByteBuf;"
            )
    )
    private FriendlyByteBuf chunking$skipLocalReadBufferMaterialize(
            ClientboundLevelChunkPacketData packetData,
            Operation<FriendlyByteBuf> original
    ) {
        if (LocalChunkTransfer.hasIncomingSections()) {
            return CHUNKING$EMPTY_READ_BUF;
        }
        return original.call(packetData);
    }

    @WrapMethod(method = "replaceWithPacketData")
    private void chunking$guardReplaceWithPacketData(
            int x,
            int z,
            ClientboundLevelChunkPacketData packetData,
            Operation<Void> original
    ) {
        try {
            original.call(x, z, packetData);
        } finally {
            LocalChunkTransfer.setSkipSectionRead(false);
        }
    }
}
