package com.chunking.engine.client.mixin.net;

import com.chunking.engine.chunk.access.net.LocalChunkPacketAccess;
import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.MixinPlugin;
import com.chunking.engine.chunk.net.LocalChunkTransfer;
import com.chunking.engine.scheduler.FrameGuard;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.function.Consumer;

// Feeds zero-copy singleplayer LevelChunkSection arrays into ClientChunkCache.replaceWithPacketData
// and skips vanilla's redundant 216-section setSectionRangeDirty sweep on brand-new chunks when
// Sodium's ChunkTracker already handles initial block+light readiness.
@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMixin {
    @Unique
    private static final FriendlyByteBuf CHUNKING$EMPTY_READ_BUF =
            new FriendlyByteBuf(io.netty.buffer.Unpooled.EMPTY_BUFFER);

    // Non-static @Unique fields must have no inline initializers (JEP 513 / Mixin 0.8.7).
    @Unique
    private LongOpenHashSet chunking$newlyLoadedChunks;

    @org.spongepowered.asm.mixin.Shadow
    private ClientLevel level;

    @WrapOperation(
            method = "updateLevelChunk(IILnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;getReadBuffer()Lnet/minecraft/network/FriendlyByteBuf;"
            )
    )
    private FriendlyByteBuf chunking$skipLocalReadBufferMaterialize(
            ClientboundLevelChunkPacketData packetData,
            Operation<FriendlyByteBuf> original
    ) {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS
                && (Object) packetData instanceof LocalChunkPacketAccess acc) {
            LevelChunkSection[] local = acc.chunking$localSections();
            if (local != null && this.level != null && local.length == this.level.getSectionsCount()) {
                return CHUNKING$EMPTY_READ_BUF;
            }
        }
        return original.call(packetData);
    }

    @WrapOperation(
            method = "updateLevelChunk(IILnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/multiplayer/ClientChunkCache;replaceWithPacketData(IILnet/minecraft/network/FriendlyByteBuf;Ljava/util/Map;Ljava/util/function/Consumer;)Lnet/minecraft/world/level/chunk/LevelChunk;"
            )
    )
    private LevelChunk chunking$handoffLocalChunkSections(
            ClientChunkCache instance,
            int x,
            int z,
            FriendlyByteBuf buf,
            Map<Heightmap.Types, long[]> heightmaps,
            Consumer<ClientboundLevelChunkPacketData.BlockEntityTagOutput> blockEntities,
            Operation<LevelChunk> original,
            @Local(argsOnly = true) ClientboundLevelChunkPacketData packetData
    ) {
        boolean trackNew = ModConfig.CLIENT_FPS_OPTIMIZATIONS
                && MixinPlugin.isSodiumLoaded()
                && instance.getChunk(x, z, false) == null;
        LevelChunk result;
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS
                && (Object) packetData instanceof LocalChunkPacketAccess acc) {
            LevelChunkSection[] local = acc.chunking$localSections();
            if (local != null && this.level != null && local.length == this.level.getSectionsCount()) {
                LocalChunkTransfer.setIncomingSections(local);
                try {
                    result = original.call(instance, x, z, buf, heightmaps, blockEntities);
                } finally {
                    LocalChunkTransfer.clearIncomingSections();
                    LocalChunkTransfer.setSkipSectionRead(false);
                }
            } else {
                result = original.call(instance, x, z, buf, heightmaps, blockEntities);
            }
        } else {
            result = original.call(instance, x, z, buf, heightmaps, blockEntities);
        }
        if (trackNew && result != null) {
            LongOpenHashSet set = this.chunking$newlyLoadedChunks;
            if (set == null) {
                set = new LongOpenHashSet(256);
                this.chunking$newlyLoadedChunks = set;
            } else if (set.size() > 16384) {
                set.clear();
            }
            set.add(ChunkPos.pack(x, z));
        }
        return result;
    }

    @Inject(method = "handleLevelChunkWithLight", at = @At("RETURN"))
    private void chunking$clearLocalSectionsAfterHandle(
            net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket packet,
            CallbackInfo ci
    ) {
        if (packet != null
                && (Object) packet.getChunkData() instanceof LocalChunkPacketAccess acc
                && acc.chunking$localSections() != null) {
            acc.chunking$clearLocalSections();
        }
    }

    @Inject(method = "handleForgetLevelChunk", at = @At("HEAD"))
    private void chunking$forgetNewlyLoadedChunk(ClientboundForgetLevelChunkPacket packet, CallbackInfo ci) {
        if (this.chunking$newlyLoadedChunks != null && packet != null) {
            this.chunking$newlyLoadedChunks.remove(packet.pos().pack());
        }
    }

    @WrapOperation(
            method = "enableChunkLight(Lnet/minecraft/world/level/chunk/LevelChunk;II)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/multiplayer/ClientLevel;setSectionRangeDirty(IIIIII)V"
            )
    )
    private void chunking$skipRedundantInitialDirtySweep(
            ClientLevel level,
            int minX,
            int minY,
            int minZ,
            int maxX,
            int maxY,
            int maxZ,
            Operation<Void> original,
            @Local(argsOnly = true, ordinal = 0) int cx,
            @Local(argsOnly = true, ordinal = 1) int cz
    ) {
        if (MixinPlugin.isSodiumLoaded()
                && !com.chunking.engine.client.ClientRuntime.isIrisShadersInUse()
                && !MixinPlugin.isLodModLoaded()
                && ModConfig.CLIENT_FPS_OPTIMIZATIONS
                && this.chunking$newlyLoadedChunks != null
                && this.chunking$newlyLoadedChunks.remove(ChunkPos.pack(cx, cz))) {
            return;
        }
        original.call(level, minX, minY, minZ, maxX, maxY, maxZ);
    }

    @Inject(method = {"handleLogin", "handleRespawn"}, at = @At("HEAD"))
    private void chunking$clearNewlyLoadedChunks(CallbackInfo ci) {
        if (this.chunking$newlyLoadedChunks != null) {
            this.chunking$newlyLoadedChunks.clear();
        }
        FrameGuard.get().notifyWorldLoadStart();
    }
}
